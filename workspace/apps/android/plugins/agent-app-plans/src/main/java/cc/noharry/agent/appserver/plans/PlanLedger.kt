@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import android.util.Log
import cc.noharry.agent.appserver.console.saveFileAtomically
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.server.PluginFacts
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Serialized by the runner's coroutine mutex. The JSON file is only a checkpoint of a durable host-log seq. */
internal class PlanLedger(
    val facts: PluginFacts,
    private val file: File,
) {
    val view = facts.projection(PlanProjection(facts.namespace))
    private val decodedBlobs = java.util.concurrent.ConcurrentHashMap<String, Plan>()
    @Volatile private var lastCachedKey: Triple<Long, List<Plan>, List<cc.noharry.agent.appserver.protocol.PlanFiring>>? = null
    @Volatile private var lastCachedSize: Long = -1L

    /** Large plan values remain in the same log's blobs; the pure fold carries their durable reference. */
    suspend fun state(): PlanLogState {
        val folded = view.host()
        val plans = folded.plans.map { plan ->
            val sha = folded.planBlobs[plan.id] ?: return@map plan
            val full = readPlan(sha)
            full.copy(enabled = plan.enabled, end = plan.end, lastDueAtMillis = plan.lastDueAtMillis,
                lastFiredAtMillis = plan.lastFiredAtMillis, firedCount = plan.firedCount)
        }
        val firings = folded.firings.mapValues { (key, firing) ->
            folded.firingBlobs[key]?.let { firing.copy(plan = readPlan(it)) } ?: firing
        }
        return folded.copy(plans = plans, firings = firings)
    }

    private suspend fun readPlan(sha: String): Plan = decodedBlobs[sha] ?: run {
        val bytes = requireNotNull(facts.readBlob(null, sha)) { "Missing plan blob" }
        val json = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
        requireNotNull(decodePlan(json)) { "Invalid plan blob" }.also { decodedBlobs[sha] = it }
    }

    suspend fun planBody(plan: Plan): JsonObject {
        val body = encodePlan(plan)
        if (body.toString().toByteArray(Charsets.UTF_8).size <= IMPORT_INLINE_BYTES) return body
        val sha = facts.putBlob(null, body.toString().toByteArray(Charsets.UTF_8), "application/json")
        val trigger = (plan.trigger as? PlanTrigger.Watch)?.let {
            it.copy(watch = it.watch.copy(server = "blob", uri = "log:plan", tool = null, arguments = JsonObject(emptyMap()),
                field = "value", value = JsonPrimitive(0), text = "", where = emptyMap()))
        } ?: plan.trigger
        val actions = plan.actions.map { it.copy(server = "blob", tool = "blob", arguments = JsonObject(emptyMap()), label = "") }
        val metadata = encodePlan(plan.copy(actions = actions, trigger = trigger))
        return JsonObject(metadata + ("blob" to JsonPrimitive(sha)))
    }

    suspend fun load(): PlanLogState {
        val state = state()
        cache(state)
        return state
    }

    suspend fun <T> change(block: (PlanBook) -> T): T {
        val before = load()
        val candidate = PlanBook(initialPlans = before.plans, initialHistory = before.history)
        val result = block(candidate)
        val next = candidate.plans()
        val removed = before.plans.filter { old -> next.none { it.id == old.id } }
        val changed = next.filter { it !in before.plans }
        // add() may prune one ended plan. Keep that prune in the same durable fact as its replacement.
        val pruned = removed.singleOrNull()?.takeIf { changed.size == 1 && before.plans.none { old -> old.id == changed.single().id } }
        for (plan in changed) {
            val old = before.plans.firstOrNull { it.id == plan.id }
            val op = when {
                old == null -> "CREATE"
                old.end != plan.end && plan.end != null -> "END"
                old.enabled && !plan.enabled -> "PAUSE"
                !old.enabled && plan.enabled -> "RESUME"
                else -> "UPDATE"
            }
            val body = planBody(plan)
            facts.append(null, "book", buildJsonObject {
                put("op", op); put("plan", body); pruned?.let { put("pruned", it.id) }
            })
        }
        removed.filterNot { it == pruned }.forEach { plan ->
            val body = planBody(plan)
            facts.append(null, "book", buildJsonObject { put("op", "DELETE"); put("plan", body) })
        }
        cache(state())
        return result
    }

    fun cache(state: PlanLogState) {
        try {
            val key = Triple(state.seq, state.plans, state.history)
            if (lastCachedKey == key && file.isFile && file.length() == lastCachedSize) return
            val body = Json.parseToJsonElement(encodePlanFile(state.plans, state.history)) as JsonObject
            val encoded = JsonObject(body + ("seq" to kotlinx.serialization.json.JsonPrimitive(state.seq))).toString()
            saveFileAtomically(file, encoded)
            lastCachedKey = key
            lastCachedSize = file.length()
        } catch (error: Exception) {
            // A cache failure cannot roll back a committed plan, or tell a caller to create it a second time.
            Log.w(PLAN_LOG_TAG, "plan cache deferred: ${error.javaClass.simpleName}")
        }
    }
}

private const val IMPORT_INLINE_BYTES = 60 * 1024
