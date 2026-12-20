@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.runtime

import cc.noharry.agent.ApprovalState
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.MessagePhase
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.RespondResult
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionApprovalScope
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.reliability.RuntimeCompletionOutcome
import cc.noharry.agent.spi.reliability.RuntimeResult
import cc.noharry.agent.spi.reliability.RuntimeRunStatus
import cc.noharry.bothy.server.voice.tts.BLOCKED_ANSWER_CODE
import cc.noharry.bothy.server.voice.tts.PARTIAL_ANSWER_CODE
import kotlinx.serialization.json.JsonPrimitive

internal fun testTurnStarted(runId: String) = TurnEvent.TurnStarted(SessionId("session-1"), TurnId(runId))

internal fun testTurnCompleted(result: RuntimeResult): TurnEvent.TurnCompleted {
    val outcome = result.completion?.outcome
    val status = when {
        result.status == RuntimeRunStatus.WAITING_USER_INPUT -> TurnStatus.WAITING_FOR_ANSWER
        result.status == RuntimeRunStatus.CANCELLED -> TurnStatus.INTERRUPTED
        result.status != RuntimeRunStatus.COMPLETED -> TurnStatus.FAILED
        outcome == RuntimeCompletionOutcome.FAILED || outcome == RuntimeCompletionOutcome.UNKNOWN -> TurnStatus.FAILED
        else -> TurnStatus.COMPLETED
    }
    val errorCode = result.errorCode ?: when (outcome) {
        RuntimeCompletionOutcome.PARTIAL -> PARTIAL_ANSWER_CODE
        RuntimeCompletionOutcome.BLOCKED -> BLOCKED_ANSWER_CODE
        else -> null
    }
    return TurnEvent.TurnCompleted(
        TurnResult(
            turnId = TurnId(result.runId),
            status = status,
            finalResponse = result.response,
            items = emptyList(),
            error = errorCode?.let { TurnError(it, result.response) },
        ),
    )
}

internal fun testToolStarted(runId: String, toolName: String, arguments: String, toolCallId: String = toolName): TurnEvent.ItemStarted {
    val note = pendingNote.takeUnless { cc.noharry.bothy.server.voice.tts.closesReply(toolName) }
    val args = if (note == null) {
        arguments
    } else {
        pendingNote = null
        """{"say":${JsonPrimitive(note)},"call":${++notedCalls}}"""
    }
    return TurnEvent.ItemStarted(
        SessionItem.ToolCall(ItemId(toolCallId), TurnId(runId), toolName, ToolSource.BACKEND, arguments = args),
    )
}

internal fun testToolCompleted(
    runId: String,
    toolName: String,
    result: String,
    toolCallId: String = toolName,
    success: Boolean = true,
) = TurnEvent.ItemCompleted(
    SessionItem.ToolCall(
        ItemId(toolCallId),
        TurnId(runId),
        toolName,
        ToolSource.BACKEND,
        output = result,
        status = if (success) ItemStatus.COMPLETED else ItemStatus.FAILED,
    ),
)

internal fun testTurnFailed(runId: String, code: String, message: String, recoverable: Boolean = false) =
    TurnEvent.TurnFailed(TurnId(runId), TurnError(code, message, recoverable))

private var pendingNote: String? = null
private var notedCalls = 0

internal fun testSpokenNote(runId: String, text: String): TurnEvent {
    pendingNote = text
    return TurnEvent.ItemCompleted(
        SessionItem.AgentMessage(ItemId("$runId-message"), TurnId(runId), "", MessagePhase.COMMENTARY, ItemStatus.COMPLETED),
    )
}

internal fun testReasoningDelta(runId: String, text: String) = TurnEvent.ItemDelta(ItemId("$runId-thinking"), text)

internal fun testSearch(runId: String, provider: String, queryPreview: String = "", resultCount: Int? = null) =
    TurnEvent.ItemCompleted(SessionItem.WebSearch(ItemId("search"), TurnId(runId), provider, queryPreview, resultCount))

internal class TestApproval(override val state: ApprovalState = ApprovalState.PENDING) : SessionItem.Approval() {
    override val id = ItemId("confirm-1")
    override val turnId = TurnId("run-1")
    override val tool = "web_fetch"
    override val arguments = "{}"
    override val domain = "example.com"
    override val reason = "Approval required"
    override val expiresAtEpochMillis = Long.MAX_VALUE
    override val status = if (state == ApprovalState.PENDING) ItemStatus.IN_PROGRESS else ItemStatus.COMPLETED
    override suspend fun approve(scope: SessionApprovalScope) = RespondResult.ACCEPTED
    override suspend fun deny(reason: String?) = RespondResult.ACCEPTED
}

internal fun testRetry(runId: String, attempt: Int, delayMillis: Long) = TurnEvent.ItemCompleted(
    SessionItem.Notice(ItemId("$runId-retry-$attempt"), TurnId(runId), NoticeKind.RETRY, "Retry $attempt after $delayMillis ms"),
)
