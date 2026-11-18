@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanEnd
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.listing
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** A firing keeps the plan as approved at that instant, even if it is edited or deleted afterwards. */
internal data class LoggedFiring(val plan: Plan, val dueAt: Long, val at: Long, val late: Boolean, val reading: String?) {
    val key: String get() = "plans:${plan.id}:$dueAt"
    fun actionKey(index: Int): String = "action:${plan.id}:$dueAt:$index"
}

internal data class PlanLogState(
    val seq: Long = 0,
    val imported: Boolean = false,
    val plans: List<Plan> = emptyList(),
    val history: List<PlanFiring> = emptyList(),
    val firings: Map<String, LoggedFiring> = emptyMap(),
    val actions: Set<String> = emptySet(),
    val outcomes: Map<String, Finding> = emptyMap(),
    val queued: Set<String> = emptySet(),
    val delivered: Set<String> = emptySet(),
    val importParts: Map<String, JsonObject> = emptyMap(),
    val planBlobs: Map<String, String> = emptyMap(),
    val firingBlobs: Map<String, String> = emptyMap(),
)

/** The host log is authoritative; clocks, caches and callbacks never participate in this fold. */
internal class PlanProjection(private val namespace: String) : LogProjection<PlanLogState> {
    override val id: String = "plans-book"
    override val version: Int = 1
    override fun initial(): PlanLogState = PlanLogState()

    override fun apply(state: PlanLogState, event: SessionEvent): PlanLogState {
        val next = when (val payload = event.payload) {
            is SessionEventPayload.Fact -> {
                if (payload.ns != namespace) return state
                val body = payload.body.planJson() as? JsonObject ?: return state
                fact(state, payload.kind, payload.key, body, event.recordedAtEpochMillis)
            }
            is SessionEventPayload.DeliveryQueued -> if (payload.key.startsWith("plans:")) {
                state.copy(queued = state.queued + payload.key)
            } else return state
            is SessionEventPayload.DeliveryDone -> delivered(state, payload.key, payload.outcome, event.recordedAtEpochMillis)
            else -> return state
        }
        return next.copy(seq = event.seq)
    }

    private fun fact(state: PlanLogState, kind: String, key: String?, body: JsonObject, at: Long): PlanLogState {
        return when (kind) {
        "imported.part" -> state.copy(importParts = state.importParts + (requireNotNull(key) to body))
        "imported" -> {
            val parts = if (body["plans"] != null) listOf(body) else state.importParts.toSortedMap().values.take(body.number("parts")?.toInt() ?: 0)
            val books = parts.map { decodePlanFile(it.toString()) }
            val blobs = parts.flatMap { (it["plans"] as? JsonArray).orEmpty() }.mapNotNull {
                val plan = it as? JsonObject ?: return@mapNotNull null
                plan.word("blob")?.let { sha -> requireNotNull(plan.word("id")) to sha }
            }.toMap()
            state.copy(imported = true, plans = books.flatMap { it.first }, history = books.flatMap { it.second }.take(MAX_HISTORY),
                importParts = emptyMap(), planBlobs = blobs)
        }
        "book" -> {
            val plan = (body["plan"] as? JsonObject)?.let(::decodePlan) ?: return state
            val kept = state.plans.filterNot { it.id == body.word("pruned") }
            val removed = setOfNotNull(plan.id, body.word("pruned"))
            val blobs = state.planBlobs.filterKeys { it !in removed }
            state.copy(planBlobs = if (body.word("op") == "DELETE") blobs else
                ((body["plan"] as JsonObject).word("blob")?.let { blobs + (plan.id to it) } ?: blobs), plans = when {
                body.word("op") == "DELETE" -> kept.filterNot { it.id == plan.id }
                kept.any { it.id == plan.id } -> kept.map { if (it.id == plan.id) plan else it }
                else -> kept + plan
            })
        }
        "fired" -> fired(state, body, at)
        "missed" -> {
            val id = body.word("planId") ?: return state
            val due = body.number("dueAt") ?: return state
            val plan = state.plans.firstOrNull { it.id == id } ?: return state
            val updated = plan.copy(lastDueAtMillis = due, end = if (plan.trigger is PlanTrigger.Once) PlanEnd.MISSED else plan.end)
            val code = if (body.flag("paused")) FindingCode.PLANS_NOTE_PAUSED_DUE else FindingCode.PLANS_NOTE_MISSED
            state.withPlan(updated).withHistory(PlanFiring(id, plan.title, due, finding(code)))
        }
        "runaway" -> {
            val plan = state.plans.firstOrNull { it.id == body.word("planId") } ?: return state
            state.withPlan(plan.copy(enabled = false)).withHistory(PlanFiring(plan.id, plan.title, at, finding(FindingCode.PLANS_NOTE_RUNAWAY)))
        }
        "action" -> state.copy(actions = state.actions + requireNotNull(key))
        "action.done" -> actionDone(state, body, at)
        else -> state
        }
    }

    private fun fired(state: PlanLogState, body: JsonObject, at: Long): PlanLogState {
        val plan = (body["plan"] as? JsonObject)?.let(::decodePlan) ?: return state
        val due = body.number("dueAt") ?: return state
        val firing = LoggedFiring(plan, due, body.number("at") ?: at, body.flag("late"), body.word("reading"))
        val ends = plan.trigger is PlanTrigger.Once || (plan.trigger is PlanTrigger.Watch && !plan.trigger.repeats())
        val updated = plan.copy(lastDueAtMillis = due, lastFiredAtMillis = firing.at, firedCount = plan.firedCount + 1, end = if (ends) PlanEnd.DONE else plan.end)
        val blob = (body["plan"] as JsonObject).word("blob")
        return state.withPlan(updated).copy(firings = state.firings + (firing.key to firing),
            firingBlobs = blob?.let { state.firingBlobs + (firing.key to it) } ?: state.firingBlobs)
    }

    private fun actionDone(state: PlanLogState, body: JsonObject, at: Long): PlanLogState {
        val action = body.word("action") ?: return state
        val note = body["note"]?.let { ProtocolJson.decodeFromJsonElement(Finding.serializer(), it) } ?: return state
        val next = state.copy(outcomes = state.outcomes + (action to note))
        val firing = state.firings[body.word("firing")] ?: return next
        val lines = firing.plan.actions.indices.map { next.outcomes[firing.actionKey(it)] ?: return next }
        return next.withHistory(PlanFiring(firing.plan.id, firing.plan.title, at, listing(lines)))
    }

    private fun delivered(state: PlanLogState, key: String, outcome: String, at: Long): PlanLogState {
        val firing = state.firings[key] ?: return state
        if (key in state.delivered) return state
        if (outcome == "DROPPED") return state.copy(delivered = state.delivered + key)
        val minutes = ((at - firing.dueAt) / MILLIS_PER_MINUTE).toInt()
        val note = when {
            firing.plan.instruction != null -> finding(FindingCode.PLANS_NOTE_HANDED)
            firing.late || at - firing.dueAt > LATE_AFTER_MS -> Finding(FindingCode.PLANS_NOTE_LATE, listOf(minutes.toString()), count = minutes)
            else -> finding(FindingCode.PLANS_NOTE_REMINDED)
        }
        return state.copy(delivered = state.delivered + key).withHistory(PlanFiring(firing.plan.id, firing.plan.title, at, note))
    }
}

private fun PlanLogState.withPlan(plan: Plan): PlanLogState = copy(plans = plans.map { if (it.id == plan.id) plan else it })
private fun PlanLogState.withHistory(firing: PlanFiring): PlanLogState = copy(history = (listOf(firing) + history).take(MAX_HISTORY))
internal fun JsonObject.word(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true

private fun SessionJson.planJson(): JsonElement = when (this) {
    SessionJson.Null -> JsonNull
    is SessionJson.Bool -> JsonPrimitive(value)
    is SessionJson.Number -> Json.parseToJsonElement(literal)
    is SessionJson.Text -> JsonPrimitive(value)
    is SessionJson.Array -> JsonArray(values.map { it.planJson() })
    is SessionJson.Object -> JsonObject(values.mapValues { it.value.planJson() })
}

private const val MILLIS_PER_MINUTE = 60_000L
