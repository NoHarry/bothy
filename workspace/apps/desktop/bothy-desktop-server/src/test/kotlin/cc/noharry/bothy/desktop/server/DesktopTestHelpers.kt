@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ItemNotification
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.TurnCompletedNotification
import cc.noharry.agent.appserver.protocol.TurnFailedNotification
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartedNotification
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout

internal data class TestTurnOutcome(
    val turnId: String,
    val status: String,
    val finalResponse: String,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val completedItems: List<SessionItemDto> = emptyList(),
) {
    val succeeded: Boolean get() = status == TurnStatus.COMPLETED.name
    val toolCalls: List<SessionItemDto> get() = completedItems.filter { it.kind == "tool_call" }
}

internal suspend fun AppClient.initTestClient(
    interactive: Boolean = true,
    approvalMode: ApprovalMode = ApprovalMode.APPROVE_ALL,
    allowShell: Boolean = true,
    allowFileEdit: Boolean = true,
) = initialize(
    InitializeParams(
        clientName = "desktop-test",
        clientVersion = "1.0.0",
        ceiling = ConnectionCeilingDto(
            interactive = interactive,
            maxApprovalMode = approvalMode,
            allowShell = allowShell,
            allowFileEdit = allowFileEdit,
        ),
    ),
)

internal fun autoApproveCallback(decision: ApprovalDecision = ApprovalDecision.APPROVE_ONCE):
    suspend (ApprovalRequestParams) -> ApprovalRespondParams = { req ->
    ApprovalRespondParams(req.sessionId, req.approvalId, decision)
}

internal suspend fun AppClient.runTurnAndAwait(
    sessionId: String,
    prompt: String,
    approvalMode: ApprovalMode? = null,
    interactive: Boolean = true,
    maxRounds: Int? = null,
    timeoutMs: Long = 15_000L,
    onTurnStarted: (suspend (String) -> Unit)? = null,
    onToolCompleted: (suspend (SessionItemDto) -> Unit)? = null,
): TestTurnOutcome = withTimeout(timeoutMs) {
    subscribe(sessionId, focus = true)
    val durable = openDurableChannel()
    val items = mutableListOf<SessionItemDto>()
    try {
        val started = startTurn(TurnStartParams(sessionId, prompt, approvalMode = approvalMode, maxRounds = maxRounds, interactive = interactive))
        for (notif in durable) {
            when (notif.method) {
                ServerNotifications.TURN_STARTED.name -> {
                    val ev = ProtocolJson.decodeFromJsonElement(TurnStartedNotification.serializer(), notif.params ?: continue)
                    if (ev.sessionId == sessionId && ev.turnId == started.turnId) onTurnStarted?.invoke(ev.turnId)
                }
                ServerNotifications.ITEM_COMPLETED.name -> {
                    val ev = ProtocolJson.decodeFromJsonElement(ItemNotification.serializer(), notif.params ?: continue)
                    if (ev.sessionId == sessionId && ev.turnId == started.turnId) {
                        items += ev.item
                        if (ev.item.kind == "tool_call") onToolCompleted?.invoke(ev.item)
                    }
                }
                ServerNotifications.TURN_COMPLETED.name -> {
                    val done = ProtocolJson.decodeFromJsonElement(TurnCompletedNotification.serializer(), notif.params ?: continue)
                    if (done.sessionId == sessionId && done.turnId == started.turnId) {
                        return@withTimeout TestTurnOutcome(started.turnId, done.status.name, done.finalResponse, completedItems = items)
                    }
                }
                ServerNotifications.TURN_FAILED.name -> {
                    val fail = ProtocolJson.decodeFromJsonElement(TurnFailedNotification.serializer(), notif.params ?: continue)
                    if (fail.sessionId == sessionId && fail.turnId == started.turnId) {
                        return@withTimeout TestTurnOutcome(started.turnId, "FAILED", "", fail.errorCode, fail.errorMessage, completedItems = items)
                    }
                }
            }
        }
        error("Durable channel closed before turn ${started.turnId} finished.")
    } finally {
        durable.cancel()
    }
}

internal fun DesktopProfileHost.openTestClient(
    scope: CoroutineScope,
    onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = autoApproveCallback(),
): AppClient = openInProcessClient(scope, onApprovalRequest)
