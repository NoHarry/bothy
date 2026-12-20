package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.PlanAction
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.text

/** Replays unfinished actions and deliveries of due firings without duplicate action invocations. */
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
            val pendingDelivery = firing.key !in before.delivered &&
                (firing.plan.message.isNotBlank() || firing.plan.instruction != null)
            if (!pendingActions && !pendingDelivery) return@forEach
            if (firing.key !in before.delivered) notice(firing)
            firing.plan.actions.forEachIndexed { index, action -> runAction(firing, index, action) }
            val current = ledger.state()
            if (!active()) return
            if (firing.plan.actions.isNotEmpty()) {
                val lines = firing.plan.actions.indices.mapNotNull { current.outcomes[firing.actionKey(it)] }
                if (lines.size == firing.plan.actions.size) ran(firing, lines)
            }
            if (firing.key !in current.delivered && (firing.plan.message.isNotBlank() || firing.plan.instruction != null)) {
                deliver(firing)
                ledger.markDelivered(firing.key)
            }
        }
    }

    private suspend fun runAction(firing: LoggedFiring, index: Int, action: PlanAction) {
        val key = firing.actionKey(index)
        if (!active()) return
        val before = ledger.state()
        if (key in before.outcomes) return
        val claimed = key in before.claimedActions
        if (!claimed) ledger.claimAction(key)
        val note: Finding = when {
            claimed -> finding(FindingCode.PLANS_ACTION_FAILED, action.label, more = listOf(text("OUTCOME_UNKNOWN")))
            mode == ConfirmationMode.DENY_ALL || policy.denied(action.tool) != null -> finding(FindingCode.PLANS_ACTION_DENIED, action.label)
            else -> {
                val problem = try {
                    call(action)
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    text("OUTCOME_UNKNOWN")
                }
                problem?.let { finding(FindingCode.PLANS_ACTION_FAILED, action.label, more = listOf(it)) }
                    ?: finding(FindingCode.PLANS_ACTION_DONE, action.label)
            }
        }
        ledger.completeAction(key, note)
    }
}
