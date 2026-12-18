package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Launches per-turn Channel A & B notification collectors for [TuiClientSession.runTurn]. */
internal fun CoroutineScope.launchTurnCollectors(
    client: AppClient,
    state: TurnCollectState,
    listener: TuiTurnListener,
    advanceCursor: (Long) -> Unit,
): List<Job> = launchItemCollectors(client, state, listener, advanceCursor) +
    launchStatusCollectors(client, state, listener, advanceCursor) +
    launchTerminalCollectors(client, state, listener, advanceCursor)

private fun CoroutineScope.launchItemCollectors(
    client: AppClient,
    state: TurnCollectState,
    listener: TuiTurnListener,
    advanceCursor: (Long) -> Unit,
): List<Job> = listOf(
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.ITEM_DELTA).collect { n ->
            if (n.sessionId == state.sid) listener.onEvent(TuiTraceEvent.TextDelta(n.itemId, n.text, n.attemptId))
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.ITEM_STARTED).collect { n ->
            if (n.sessionId != state.sid) return@collect
            advanceCursor(n.cursorSeq)
            if (n.item.kind == "tool_call") state.seenToolIds += n.item.itemId
            emitSessionItemStarted(n.item, listener)
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.ITEM_COMPLETED).collect { n ->
            if (n.sessionId != state.sid) return@collect
            advanceCursor(n.cursorSeq)
            if (n.item.kind == "tool_call") state.seenToolIds += n.item.itemId
            emitSessionItemCompleted(n.item, listener)
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.ITEM_INVALIDATED).collect { n ->
            if (n.sessionId == state.sid) listener.onEvent(TuiTraceEvent.OutputInvalidated(n.turnId, n.attemptId, n.itemIds, n.reason))
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.USAGE_UPDATED).collect { n ->
            if (n.sessionId == state.sid) { state.lastUsage.set(n.usage); listener.onEvent(TuiTraceEvent.UsageSnapshot(n.usage)) }
        }
    },
)

private fun CoroutineScope.launchStatusCollectors(
    client: AppClient,
    state: TurnCollectState,
    listener: TuiTurnListener,
    advanceCursor: (Long) -> Unit,
): List<Job> = listOf(
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.TURN_STARTED).collect { n ->
            if (n.sessionId == state.sid) { advanceCursor(n.cursorSeq); listener.onEvent(TuiTraceEvent.TurnStarted(state.sid, n.turnId)) }
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.APPROVAL_RESOLVED).collect { n ->
            if (n.sessionId == state.sid) listener.onEvent(TuiTraceEvent.ApprovalResolved(n.approvalId, n.decision, n.decidedBy))
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.QUESTION_ASKED).collect { n ->
            if (n.sessionId == state.sid) { state.pendingQuestion.set(n.questionId); listener.onEvent(TuiTraceEvent.QuestionAsked(n.questionId, n.text, n.choices)) }
        }
    },
)

private fun CoroutineScope.launchTerminalCollectors(
    client: AppClient,
    state: TurnCollectState,
    listener: TuiTurnListener,
    advanceCursor: (Long) -> Unit,
): List<Job> = listOf(
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.TURN_FAILED).collect { n ->
            if (n.sessionId != state.sid) return@collect
            val ev = TuiTraceEvent.TurnFailed(n.turnId, n.errorCode, n.errorMessage, n.recoverable)
            val sum = state.buildSummary(n.turnId, TurnStatus.FAILED, "", null, n.errorCode to n.errorMessage)
            state.recordTerminal(n.turnId, n.cursorSeq, ev, sum, listener, advanceCursor)
        }
    },
    launch(start = CoroutineStart.UNDISPATCHED) {
        client.notificationsOf(ServerNotifications.TURN_COMPLETED).collect { n ->
            if (n.sessionId != state.sid) return@collect
            val ev = TuiTraceEvent.TurnFinished(n.status, n.finalResponse)
            val sum = state.buildSummary(n.turnId, n.status, n.finalResponse, n.usage, state.lastError.get())
            state.recordTerminal(n.turnId, n.cursorSeq, ev, sum, listener, advanceCursor)
        }
    },
)
