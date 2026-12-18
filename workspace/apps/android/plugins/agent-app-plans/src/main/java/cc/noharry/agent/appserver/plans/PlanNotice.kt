package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanKind
import cc.noharry.agent.appserver.protocol.PlanNoticeEntry

internal fun planNoticeEntry(plan: Plan, reply: String?): PlanNoticeEntry = PlanNoticeEntry(
    planId = plan.id,
    kind = when {
        plan.actions.isNotEmpty() -> PlanKind.AUTO
        plan.instruction != null -> PlanKind.TASK
        else -> PlanKind.REMINDER
    },
    title = plan.title,
    handed = plan.instruction,
    said = reply?.takeIf { plan.instruction == null && it.isNotBlank() },
    actions = plan.actions.map { it.label },
)
