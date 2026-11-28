package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.PlanAction
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.text
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Replays the unfinished effects of durable firings. A claim without a result has an unknown external outcome;
 * it is closed and never called again. Delivery's own keyed journal handles its enqueue/acceptance gap.
 */
internal class PlanEffects(
    private val ledger: PlanLedger,
    private val policy: AutomationPolicy,
    private val mode: ConfirmationMode,
    private val call: suspend (PlanAction) -> Finding?,
    private val deliver: suspend (LoggedFiring) -> Unit,
    private val notice: (LoggedFiring) -> Unit = {},
    private val active: () -> Boolean = { true },
    private val ran: (LoggedFiring, List<Finding>) -> Unit = { _, _ -> },
) {
    suspend fun recover() {
        val firings = ledger.state().firings.values.toList()
        firings.forEach { firing ->
            if (!active()) return
            val before = ledger.state()
            val pendingActions = firing.plan.actions.indices.any { firing.actionKey(it) !in before.outcomes }
            val pendingDelivery = firing.key !in before.queued && firing.key !in before.delivered &&
                (firing.plan.message.isNotBlank() || firing.plan.instruction != null)
            if (!pendingActions && !pendingDelivery) return@forEach
            if (firing.key !in before.queued && firing.key !in before.delivered &&
                (firing.plan.actions.indices.any { firing.actionKey(it) !in before.outcomes } ||
                    firing.plan.message.isNotBlank() || firing.plan.instruction != null)
            ) notice(firing)
            firing.plan.actions.forEachIndexed { index, action -> action(firing, index, action) }
            val current = ledger.state()
            if (!active()) return
            if (firing.plan.actions.isNotEmpty()) {
                val lines = firing.plan.actions.indices.mapNotNull { current.outcomes[firing.actionKey(it)] }
                if (lines.size == firing.plan.actions.size) ran(firing, lines)
            }
            if (firing.key !in current.queued && firing.key !in current.delivered &&
                (firing.plan.message.isNotBlank() || firing.plan.instruction != null)
            ) deliver(firing)
        }
    }

    private suspend fun action(firing: LoggedFiring, index: Int, action: PlanAction) {
        val key = firing.actionKey(index)
        if (!active()) return
        val before = ledger.state()
        if (key in before.outcomes) return
        val claimed = key in before.actions
        if (!claimed) {
            val bytes = action.arguments.toString().toByteArray(Charsets.UTF_8)
            val ref = if (bytes.size > ACTION_INLINE_BYTES) ledger.facts.putBlob(null, bytes, "application/json") else null
            ledger.facts.append(null, "action", buildJsonObject {
                put("planId", firing.plan.id); put("dueAt", firing.dueAt); put("index", index)
                put("server", action.server); put("tool", action.tool)
                if (ref == null) put("arguments", action.arguments) else put("argumentsRef", ref)
            }, key)
        }
        val code: String
        val note: Finding
        when {
            claimed -> {
                code = "OUTCOME_UNKNOWN"
                note = finding(FindingCode.PLANS_ACTION_FAILED, action.label, more = listOf(text(code)))
            }
            mode == ConfirmationMode.DENY_ALL || policy.denied(action.tool) != null -> {
                code = "DENIED"
                note = finding(FindingCode.PLANS_ACTION_DENIED, action.label)
            }
            else -> {
                var unknown = false
                val problem = try { call(action) } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    unknown = true
                    text("OUTCOME_UNKNOWN")
                }
                code = if (unknown) "OUTCOME_UNKNOWN" else if (problem == null) "OK" else "FAILED"
                note = problem?.let { finding(FindingCode.PLANS_ACTION_FAILED, action.label, more = listOf(it)) }
                    ?: finding(FindingCode.PLANS_ACTION_DONE, action.label)
            }
        }
        ledger.facts.append(null, "action.done", buildJsonObject {
            put("action", key); put("firing", firing.key); put("planId", firing.plan.id)
            put("dueAt", firing.dueAt); put("index", index); put("ok", code == "OK"); put("code", code)
            put("note", ProtocolJson.encodeToJsonElement(Finding.serializer(), note))
        }, "action-done:${firing.plan.id}:${firing.dueAt}:$index")
    }
}

private const val ACTION_INLINE_BYTES = 60 * 1024
