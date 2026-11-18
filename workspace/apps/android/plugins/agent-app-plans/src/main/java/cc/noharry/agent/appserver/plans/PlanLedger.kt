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
        var state = state()
        if (!state.imported) {
            val legacy = readLegacy()
            importBook(legacy.first, legacy.second)
            state = state()
        }
        cache(state)
        return state
    }

    private suspend fun importBook(plans: List<Plan>, history: List<cc.noharry.agent.appserver.protocol.PlanFiring>) {
        val bodies = plans.map { planBody(it) }
        val historyBody = Json.parseToJsonElement(encodePlanFile(emptyList(), history)) as JsonObject
        val book = JsonObject(historyBody + ("plans" to JsonArray(bodies)))
        val text = book.toString()
        if (text.toByteArray(Charsets.UTF_8).size <= IMPORT_INLINE_BYTES) {
            facts.append(null, "imported", Json.parseToJsonElement(text) as JsonObject, "import-0.5")
            return
        }
        // Large old books stay ordinary JSON, visible to redaction. Only the final marker publishes all parts.
        val parts = bodies.map { plan -> buildJsonObject { put("plans", JsonArray(listOf(plan))) } } +
            history.map { firing -> Json.parseToJsonElement(encodePlanFile(emptyList(), listOf(firing))) as JsonObject }
        parts.forEachIndexed { index, body ->
            facts.append(null, "imported.part", body, "import-0.5:${index.toString().padStart(4, '0')}")
        }
        facts.append(null, "imported", buildJsonObject { put("parts", parts.size) }, "import-0.5")
    }

    private fun readLegacy(): Pair<List<Plan>, List<cc.noharry.agent.appserver.protocol.PlanFiring>> {
        if (!file.isFile) return emptyList<Plan>() to emptyList()
        val text = file.readText()
        val json = Json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalArgumentException("Invalid legacy plan book.")
        // A derived cache can never become authority when its source log has gone away.
        if (json["seq"] != null) return emptyList<Plan>() to emptyList()
        val plans = json["plans"] as? JsonArray ?: throw IllegalArgumentException("Legacy plans are missing.")
        val history = json["history"] as? JsonArray ?: throw IllegalArgumentException("Legacy plan history is missing.")
        validateLegacyPlanBook(plans, history)
        return decodePlanFile(text).also { (decodedPlans, decodedHistory) ->
            require(decodedPlans.size == plans.size && decodedHistory.size == history.size) { "Invalid legacy plan entries." }
        }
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
            if (!state.imported) return
            archiveLegacy()
            val body = Json.parseToJsonElement(encodePlanFile(state.plans, state.history)) as JsonObject
            saveFileAtomically(file, JsonObject(body + ("seq" to kotlinx.serialization.json.JsonPrimitive(state.seq))).toString())
        } catch (error: Exception) {
            // A cache failure cannot roll back a committed plan, or tell a caller to create it a second time.
            Log.w(PLAN_LOG_TAG, "plan cache deferred: ${error.javaClass.simpleName}")
        }
    }

    private fun archiveLegacy() {
        if (!file.isFile) return
        val bytes = file.readBytes()
        val isCache = runCatching { (Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject)?.get("seq") != null }.getOrDefault(false)
        if (isCache) return
        val directory = File(file.parentFile, "legacy-0.5")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create plan archive" }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val preferred = File(directory, "plans.json")
        val archived = if (preferred.exists()) File(directory, "plans-$digest.json") else preferred
        if (archived.isFile && archived.readBytes().contentEquals(bytes)) {
            check(file.delete()) { "Cannot replace archived plan file" }
        } else check(file.renameTo(archived)) { "Cannot archive legacy plans" }
    }
}

private const val IMPORT_INLINE_BYTES = 60 * 1024
