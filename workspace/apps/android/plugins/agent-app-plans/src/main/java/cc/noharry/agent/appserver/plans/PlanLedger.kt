package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanEnd
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.finding
import java.io.File

internal data class LoggedFiring(
    val key: String,
    val plan: Plan,
    val dueAt: Long,
    val late: Boolean,
    val reading: String? = null,
) {
    fun actionKey(index: Int): String = "$key:action:$index"
}

internal data class PlanLogState(
    val plans: List<Plan> = emptyList(),
    val history: List<PlanFiring> = emptyList(),
    val firings: Map<String, LoggedFiring> = emptyMap(),
    val claimedActions: Set<String> = emptySet(),
    val outcomes: Map<String, Finding> = emptyMap(),
    val delivered: Set<String> = emptySet(),
)

/** Durable file-backed plan book and firing state serialized by [PlanRunner]'s mutex (zero SQLite). */
internal class PlanLedger(private val file: File) {
    private var state: PlanLogState = readInitial()

    fun state(): PlanLogState = state

    fun load(): PlanLogState {
        if (state.plans.isEmpty() && state.history.isEmpty() && file.isFile) {
            state = readInitial()
        }
        return state
    }

    fun <T> change(block: (PlanBook) -> T): T {
        val book = PlanBook(initialPlans = state.plans, initialHistory = state.history)
        val result = block(book)
        state = state.copy(plans = book.plans(), history = book.history())
        persist()
        return result
    }

    fun recordMissed(planId: String, dueAt: Long, paused: Boolean) {
        val nextPlans = state.plans.map { plan ->
            if (plan.id != planId) plan
            else {
                val ended = if (plan.trigger.repeats()) plan.end else PlanEnd.MISSED
                plan.copy(lastDueAtMillis = dueAt, end = ended, enabled = if (ended != null) false else plan.enabled)
            }
        }
        val title = state.plans.firstOrNull { it.id == planId }?.title.orEmpty()
        val note = if (paused) finding(FindingCode.PLANS_NOTE_PAUSED_DUE) else finding(FindingCode.PLANS_NOTE_MISSED)
        val nextHistory = (listOf(PlanFiring(planId, title, dueAt, note)) + state.history).take(MAX_PLAN_HISTORY)
        state = state.copy(plans = nextPlans, history = nextHistory)
        persist()
    }

    fun recordFired(plan: Plan, dueAt: Long, at: Long, late: Boolean, reading: String?) {
        val key = "fired:${plan.id}:$dueAt"
        if (key in state.firings) return
        val nextPlans = state.plans.map { cur ->
            if (cur.id != plan.id) cur
            else {
                val ended = if (cur.trigger.repeats()) cur.end else PlanEnd.DONE
                cur.copy(
                    lastDueAtMillis = dueAt, lastFiredAtMillis = at, firedCount = cur.firedCount + 1,
                    end = ended, enabled = if (ended != null) false else cur.enabled,
                )
            }
        }
        val firing = LoggedFiring(key, plan, dueAt, late, reading)
        val note = when {
            plan.instruction != null -> finding(FindingCode.PLANS_NOTE_HANDED)
            late -> finding(FindingCode.PLANS_NOTE_LATE)
            else -> finding(FindingCode.PLANS_NOTE_REMINDED)
        }
        val nextHistory = (listOf(PlanFiring(plan.id, plan.title, at, note)) + state.history).take(MAX_PLAN_HISTORY)
        state = state.copy(plans = nextPlans, history = nextHistory, firings = state.firings + (key to firing))
        persist()
    }

    fun recordRunaway(planId: String) {
        val nextPlans = state.plans.map { if (it.id == planId) it.copy(enabled = false) else it }
        state = state.copy(plans = nextPlans)
        persist()
    }

    fun claimAction(actionKey: String) {
        state = state.copy(claimedActions = state.claimedActions + actionKey)
    }

    fun completeAction(actionKey: String, note: Finding) {
        state = state.copy(outcomes = state.outcomes + (actionKey to note))
    }

    fun markDelivered(firingKey: String) {
        state = state.copy(delivered = state.delivered + firingKey)
    }

    private fun readInitial(): PlanLogState {
        if (!file.isFile) return PlanLogState()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return PlanLogState()
        val (plans, history) = runCatching { decodePlanFile(raw) }.getOrDefault(emptyList<Plan>() to emptyList())
        return PlanLogState(plans = plans, history = history)
    }

    private fun persist() {
        savePlanFileAtomically(file, encodePlanFile(state.plans, state.history))
    }
}

private const val MAX_PLAN_HISTORY = 40
