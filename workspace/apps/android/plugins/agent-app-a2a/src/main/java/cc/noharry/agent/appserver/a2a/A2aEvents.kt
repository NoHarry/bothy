package cc.noharry.agent.appserver.a2a

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.a2a.server.A2aOutput
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnResult

/** Maps canonical Ring-1 [TurnEvent]s to public A2A stream progress without leaking tool payloads or reasoning. */
internal fun a2aRuntimeOutput(event: TurnEvent): A2aOutput? = when (event) {
    is TurnEvent.TurnStarted -> A2aOutput.Status(modelText("运行已开始", "Run started"), "running")
    is TurnEvent.ItemStarted -> when (val item = event.item) {
        is SessionItem.Question -> questionOutput(item)
        else -> null
    }
    is TurnEvent.ItemCompleted -> when (val item = event.item) {
        is SessionItem.Question -> questionOutput(item)
        is SessionItem.Notice -> noticeOutput(item)
        else -> null
    }
    is TurnEvent.TurnCompleted -> A2aOutput.Result(event.result.finalResponse.trim(), a2aTerminalState(event.result))
    is TurnEvent.TurnFailed -> A2aOutput.Result(modelText("执行失败，请查看设备日志", "The run failed; see the device log"), A2aOutput.State.FAILED)
    else -> null
}

private fun noticeOutput(notice: SessionItem.Notice): A2aOutput.Status? = when (notice.kind) {
    NoticeKind.RETRY -> A2aOutput.Status(modelText("正在重试", "Retrying"), "retry")
    NoticeKind.COMPACTION -> A2aOutput.Status(modelText("上下文已压缩", "Context compacted"), "compaction")
    NoticeKind.BUDGET_LOW -> A2aOutput.Status(modelText("执行预算即将用完", "The run's budget is nearly spent"), "budget-warning")
    NoticeKind.WORKSPACE_CHANGED -> null
}

private fun questionOutput(question: SessionItem.Question): A2aOutput.Question = A2aOutput.Question(
    question.id.value,
    question.text,
    question.choices,
    when (question.status) {
        ItemStatus.IN_PROGRESS -> "pending"
        ItemStatus.COMPLETED -> if (question.async) "answered" else "pending"
        ItemStatus.DECLINED, ItemStatus.FAILED -> "expired"
    },
)

internal fun a2aTerminalState(result: TurnResult): A2aOutput.State = when (result.status) {
    TurnStatus.WAITING_FOR_ANSWER -> A2aOutput.State.INPUT_REQUIRED
    TurnStatus.COMPLETED -> if (result.error?.code == BLOCKED_ANSWER_CODE) A2aOutput.State.REJECTED else A2aOutput.State.COMPLETED
    TurnStatus.INTERRUPTED -> A2aOutput.State.CANCELED
    TurnStatus.FAILED -> A2aOutput.State.FAILED
}
