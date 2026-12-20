package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.ApprovalResolvedNotification
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ContextUsage
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.InteractionResolvedNotification
import cc.noharry.agent.appserver.protocol.PluginNotifications
import cc.noharry.agent.appserver.protocol.QuestionAskedNotification
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionExtensionEventNotification
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SwarmRosterChangedNotification
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.protocol.longOrNull
import cc.noharry.bothy.client.protocol.parseApprovalMode
import cc.noharry.bothy.client.protocol.parseSandboxMode
import cc.noharry.bothy.client.protocol.stableItemId
import cc.noharry.bothy.client.protocol.stringOrEmpty
import cc.noharry.bothy.client.protocol.stringOrNull
import kotlin.time.Clock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Pure Protocol v3 reducer applying one server notification without mutating [state]. */
fun applyNotificationToState(
    state: BothyState,
    notification: JsonRpcNotification,
    nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
): BothyState {
    val params = notification.params as? JsonObject ?: JsonObject(emptyMap())
    return when (notification.method) {
        PluginNotifications.FEATURES.name -> applyServerFeatures(state, params)
        ServerNotifications.CONFIG_CHANGED.name -> applyConfigChanged(state, params)
        ServerNotifications.SESSION_SUMMARY_UPDATED.name -> applySessionSummaryUpdated(state, params)
        ServerNotifications.TURN_STARTED.name -> applyTurnStarted(state, params, nowMillis)
        ServerNotifications.TURN_COMPLETED.name -> applyTurnCompleted(state, params)
        ServerNotifications.TURN_FAILED.name -> applyTurnFailed(state, params)
        ServerNotifications.ITEM_STARTED.name,
        ServerNotifications.ITEM_UPDATED.name,
        ServerNotifications.ITEM_COMPLETED.name,
        -> applyItemUpsert(state, params)
        ServerNotifications.ITEM_DELTA.name -> applyItemDelta(state, params)
        ServerNotifications.ITEM_INVALIDATED.name -> applyItemInvalidated(state, params)
        ServerNotifications.USAGE_UPDATED.name -> applyUsageUpdated(state, params)
        ServerNotifications.APPROVAL_RESOLVED.name -> applyApprovalResolved(state, params)
        ServerNotifications.QUESTION_ASKED.name -> applyQuestionAsked(state, params)
        "interaction/requested" -> applyInteractionRequested(state, params)
        "interaction/resolved" -> applyInteractionResolved(state, params)
        ServerNotifications.SESSION_EXTENSION_EVENT.name -> applyExtensionEvent(state, params)
        ServerNotifications.BOARD_UPDATED.name -> applyBoardUpdated(state, params)
        ServerNotifications.SWARM_ROSTER_CHANGED.name -> applySwarmRosterChanged(state, params)
        else -> state
    }
}

/** Extracts non-blank `sessionId` carried by [notification], or null if not session-scoped. */
fun sessionIdOfNotification(notification: JsonRpcNotification): String? =
    (notification.params as? JsonObject)?.stringOrNull("sessionId")?.takeIf { it.isNotEmpty() }

private fun applyServerFeatures(state: BothyState, params: JsonObject): BothyState {
    val feats = (params["features"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?.toSet()
        ?: return state
    return state.copy(features = feats, serverInfo = state.serverInfo.copy(features = feats))
}

private fun applyConfigChanged(state: BothyState, params: JsonObject): BothyState {
    val raw = params["snapshot"] as? JsonObject ?: return state
    val decoded = runCatching { ProtocolJson.decodeFromJsonElement(ConfigSnapshotDto.serializer(), raw) }
        .getOrElse { decodeTolerantConfig(raw) }
    val nextPlanMode = (raw["planMode"] as? JsonPrimitive)?.booleanOrNull ?: decoded.planMode
    return state.copy(config = decoded, planMode = nextPlanMode)
}

private fun decodeTolerantConfig(obj: JsonObject): ConfigSnapshotDto = ConfigSnapshotDto(
    revision = obj.longOrNull("revision") ?: 0L,
    providerId = obj.stringOrEmpty("providerId"),
    model = obj.stringOrEmpty("model"),
    baseUrl = obj.stringOrEmpty("baseUrl"),
    wire = obj.stringOrEmpty("wire"),
    canonicalEndpoint = obj.stringOrNull("canonicalEndpoint"),
    approvalMode = parseApprovalMode(obj.stringOrNull("approvalMode")),
    sandboxMode = parseSandboxMode(obj.stringOrNull("sandboxMode")),
    shellEnabled = (obj["shellEnabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
    fileEditEnabled = (obj["fileEditEnabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
    hasApiKey = (obj["hasApiKey"] as? JsonPrimitive)?.booleanOrNull ?: false,
    headerKeys = (obj["headerKeys"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
    cliPinned = (obj["cliPinned"] as? JsonPrimitive)?.booleanOrNull ?: false,
    reasoningEffort = obj.stringOrNull("reasoningEffort"),
    planMode = (obj["planMode"] as? JsonPrimitive)?.booleanOrNull ?: false,
)

private fun applySessionSummaryUpdated(state: BothyState, params: JsonObject): BothyState {
    val raw = params["summary"] as? JsonObject ?: return state
    val updated = runCatching { ProtocolJson.decodeFromJsonElement(SessionSummaryDto.serializer(), raw) }
        .getOrNull() ?: return state
    val exists = state.sessions.any { it.sessionId == updated.sessionId }
    val nextSessions = if (exists) {
        state.sessions.map { if (it.sessionId == updated.sessionId) updated else it }
    } else {
        listOf(updated) + state.sessions
    }
    val seq = params.longOrNull("cursorSeq")
    val nextCursors = if (seq != null) state.sessionCursorSeqs + (updated.sessionId to seq) else state.sessionCursorSeqs
    return state.copy(sessions = nextSessions, sessionCursorSeqs = nextCursors)
}

private fun applyTurnStarted(state: BothyState, params: JsonObject, nowMillis: () -> Long): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId.isEmpty()) return state
    val turnId = params.stringOrEmpty("turnId")
    val isFocused = sessionId == state.focusedSessionId
    return state.copy(
        runningThreads = state.runningThreads + (sessionId to turnId),
        isRunning = if (isFocused) true else state.isRunning,
        activity = if (isFocused) RunActivity.THINKING else state.activity,
        runStartedAtEpochMillis = if (isFocused) nowMillis() else state.runStartedAtEpochMillis,
    )
}

private fun applyTurnCompleted(state: BothyState, params: JsonObject): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId.isEmpty()) return state
    val isFocused = sessionId == state.focusedSessionId
    if (!isFocused) return state.copy(runningThreads = state.runningThreads - sessionId)
    val usageObj = params["usage"] as? JsonObject
    val (nextUsage, nextContext) = applyCompletedTurnUsage(state, usageObj)
    return state.copy(
        runningThreads = state.runningThreads - sessionId,
        isRunning = false,
        activity = RunActivity.IDLE,
        activityTool = "",
        runStartedAtEpochMillis = null,
        tokenUsage = nextUsage,
        contextUsage = nextContext,
    )
}

private fun applyCompletedTurnUsage(
    state: BothyState,
    usageObj: JsonObject?,
): Pair<TokenUsageState, ContextUsage> {
    val nextCount = state.tokenUsage.requestCount + 1
    if (usageObj == null || state.tokenUsage.totalTokens > 0) {
        return state.tokenUsage.copy(requestCount = nextCount) to state.contextUsage
    }
    val parsed = parseRoundUsage(usageObj, requestCount = nextCount)
    val nextContext = if (state.contextUsage.inputTokens == null && parsed.inputTokens > 0) {
        state.contextUsage.copy(inputTokens = parsed.inputTokens.toLong())
    } else {
        state.contextUsage
    }
    return parsed to nextContext
}

private fun applyTurnFailed(state: BothyState, params: JsonObject): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId.isEmpty()) return state
    val message = params.stringOrNull("errorMessage") ?: "Turn failed."
    val turnId = params.stringOrNull("turnId")
    val isFocused = sessionId == state.focusedSessionId
    val nextItems = if (isFocused) {
        state.items + MessageItem(
            id = stableItemId("err:$turnId:${state.items.size}"),
            role = TranscriptRole.ERROR,
            content = message,
            isFinal = true,
            turnId = turnId,
        )
    } else {
        state.items
    }
    return state.copy(
        runningThreads = state.runningThreads - sessionId,
        items = nextItems,
        isRunning = if (isFocused) false else state.isRunning,
        activity = if (isFocused) RunActivity.IDLE else state.activity,
        runStartedAtEpochMillis = if (isFocused) null else state.runStartedAtEpochMillis,
    )
}

private fun applyItemUpsert(state: BothyState, params: JsonObject): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId != state.focusedSessionId) return state
    val rawItem = params["item"] as? JsonObject ?: return state
    val item = ConversationItem.fromJson(rawItem)
    val nextItems = state.items.toMutableList()
    val idx = nextItems.indexOfFirst { existing ->
        (item.rawItemId.isNotEmpty() && existing.rawItemId == item.rawItemId) ||
            existing.id == item.id ||
            matchesOptimisticUserMessage(existing, item)
    }
    if (idx >= 0) nextItems[idx] = item else nextItems += item
    val seq = params.longOrNull("cursorSeq")
    val nextCursors = if (seq != null) state.sessionCursorSeqs + (sessionId to seq) else state.sessionCursorSeqs
    val runningTool = item is ToolCallItem && item.status == ToolCallStatus.RUNNING
    val nextTodos = if (item is ToolCallItem && isUpdateTodoTool(item.toolName)) {
        resolveLiveTodos(nextItems, state.swarmStatus, state.focusedSessionId)
    } else {
        state.todos
    }
    return state.copy(
        items = nextItems,
        todos = nextTodos,
        sessionCursorSeqs = nextCursors,
        activity = if (runningTool) RunActivity.RUNNING_TOOL else state.activity,
        activityTool = if (runningTool) item.toolName else state.activityTool,
    )
}

private fun matchesOptimisticUserMessage(existing: ConversationItem, incoming: ConversationItem): Boolean {
    if (existing !is UserMessageItem || incoming !is UserMessageItem) return false
    if (!existing.rawItemId.startsWith("local-user:")) return false
    val sameTurn = !incoming.turnId.isNullOrBlank() && existing.turnId == incoming.turnId
    return sameTurn || existing.fullText.trim() == incoming.fullText.trim()
}

private fun applyItemDelta(state: BothyState, params: JsonObject): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId != state.focusedSessionId) return state
    val rawItemId = params.stringOrEmpty("itemId")
    val delta = params.stringOrEmpty("text")
    if (rawItemId.isEmpty() || delta.isEmpty()) return state
    if (".toolprep." in rawItemId) {
        val tool = rawItemId.substringAfter(".toolprep.").ifBlank { "tool" }
        return state.copy(activity = RunActivity.RUNNING_TOOL, activityTool = tool)
    }
    val intId = stableItemId(rawItemId)
    val nextItems = state.items.toMutableList()
    val idx = nextItems.indexOfFirst { it.rawItemId == rawItemId || it.id == intId }
    if (idx >= 0 && nextItems[idx] is MessageItem) {
        nextItems[idx] = (nextItems[idx] as MessageItem).appendDelta(delta)
    } else if (idx < 0) {
        nextItems += MessageItem(
            id = intId,
            rawItemId = rawItemId,
            role = TranscriptRole.ASSISTANT,
            content = delta,
            turnId = params.stringOrNull("turnId"),
        )
    }
    return state.copy(items = nextItems, activity = RunActivity.WORKING)
}

private fun applyItemInvalidated(state: BothyState, params: JsonObject): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId != state.focusedSessionId) return state
    val invalidIds = (params["itemIds"] as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        ?.toSet()
        ?: return state
    if (invalidIds.isEmpty()) return state
    val nextItems = state.items.filterNot { it.rawItemId in invalidIds }
    return state.copy(
        items = nextItems,
        todos = resolveLiveTodos(nextItems, state.swarmStatus, state.focusedSessionId),
    )
}

private fun applyUsageUpdated(state: BothyState, params: JsonObject): BothyState {
    val sessionId = params.stringOrEmpty("sessionId")
    if (sessionId != state.focusedSessionId) return state
    val usage = params["usage"] as? JsonObject ?: JsonObject(emptyMap())
    val nextUsage = parseRoundUsage(usage, requestCount = state.tokenUsage.requestCount)
    val nextContext = if (nextUsage.inputTokens > 0) {
        state.contextUsage.copy(inputTokens = nextUsage.inputTokens.toLong())
    } else {
        state.contextUsage
    }
    return state.copy(
        tokenUsage = nextUsage,
        contextUsage = nextContext,
        usageRevision = state.usageRevision + 1L,
    )
}

private fun parseRoundUsage(usage: JsonObject, requestCount: Int): TokenUsageState {
    val input = (usage.longOrNull("inputTokens") ?: 0L).toInt()
    val output = (usage.longOrNull("outputTokens") ?: 0L).toInt()
    val reasoning = (usage.longOrNull("reasoningTokens") ?: 0L).toInt()
    val cacheRead = (usage.longOrNull("cacheReadTokens") ?: 0L).toInt()
    val cacheWrite = (usage.longOrNull("cacheWriteTokens") ?: 0L).toInt()
    val effectiveOutput = maxOf(output, reasoning)
    return TokenUsageState(
        requestCount = requestCount,
        inputTokens = input,
        outputTokens = output,
        reasoningTokens = reasoning,
        totalTokens = input + effectiveOutput,
        cachedInputTokens = cacheRead,
        cacheWriteTokens = cacheWrite,
    )
}

private fun applyApprovalResolved(state: BothyState, params: JsonObject): BothyState {
    val approvalId = params.stringOrEmpty("approvalId")
    val sessionId = params.stringOrEmpty("sessionId")
    val status = runCatching {
        ProtocolJson.decodeFromJsonElement(ApprovalResolvedNotification.serializer(), params).decision.name
    }.getOrNull().let { ConfirmationStatus.fromWire(it ?: params.stringOrNull("decision")) }
    val key = ApprovalSessionKey(sessionId, approvalId)
    val baseScopedReverse = state.scopedReverseApprovals.ifEmpty {
        state.reverseApprovals.values.associateBy { ApprovalSessionKey(it.sessionId, it.approvalId) }
    }
    val nextScopedReverse = baseScopedReverse - key
    val nextScopedDismissed = state.scopedDismissedApprovals - key
    val nextScopedResponding = state.scopedRespondingApprovals - key
    val baseScopedEvidence = state.scopedApprovalEvidence.ifEmpty {
        state.approvalEvidence.values.associateBy { ApprovalSessionKey(it.threadId, it.pendingId) }
    }
    val existingEvidence = state.approvalEvidenceFor(sessionId, approvalId) ?: ApprovalEvidence(pendingId = approvalId)
    val updatedEvidence = existingEvidence.markTerminal(threadId = sessionId, status = status)
    val nextScopedEvidence = baseScopedEvidence + (key to updatedEvidence)
    return state.copy(
        scopedReverseApprovals = nextScopedReverse,
        scopedDismissedApprovals = nextScopedDismissed,
        scopedRespondingApprovals = nextScopedResponding,
        scopedApprovalEvidence = nextScopedEvidence,
        reverseApprovals = projectFlatApprovals(nextScopedReverse, state.focusedSessionId),
        dismissedApprovalIds = nextScopedDismissed.mapTo(linkedSetOf()) { it.approvalId },
        respondingApprovalIds = nextScopedResponding.mapTo(linkedSetOf()) { it.approvalId },
        approvalEvidence = projectFlatEvidence(nextScopedEvidence, state.focusedSessionId),
    )
}

private fun applyQuestionAsked(state: BothyState, params: JsonObject): BothyState {
    val question = runCatching {
        ProtocolJson.decodeFromJsonElement(QuestionAskedNotification.serializer(), params)
    }.getOrElse {
        QuestionAskedNotification(
            sessionId = params.stringOrEmpty("sessionId"),
            turnId = params.stringOrEmpty("turnId"),
            questionId = params.stringOrEmpty("questionId"),
            text = params.stringOrEmpty("text"),
            choices = (params["choices"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?: emptyList(),
            async = (params["async"] as? JsonPrimitive)?.booleanOrNull ?: false,
            expiresAtEpochMillis = params.longOrNull("expiresAtEpochMillis"),
        )
    }
    val next = state.pendingQuestions.filterNot { it.questionId == question.questionId } + question
    return state.copy(pendingQuestions = next)
}

private fun applyInteractionRequested(state: BothyState, params: JsonObject): BothyState {
    val rawReq = params["request"] as? JsonObject ?: return state
    val request = runCatching {
        ProtocolJson.decodeFromJsonElement(InteractionRequest.serializer(), rawReq)
    }.getOrNull() ?: return state
    val next = state.pendingInteractions.filterNot { it.interactionId == request.interactionId } + request
    return state.copy(
        pendingInteractions = next,
        dismissedInteractionIds = state.dismissedInteractionIds - request.interactionId,
    )
}

private fun applyInteractionResolved(state: BothyState, params: JsonObject): BothyState {
    val interactionId = runCatching {
        ProtocolJson.decodeFromJsonElement(InteractionResolvedNotification.serializer(), params).interactionId
    }.getOrElse { params.stringOrEmpty("interactionId") }
    if (interactionId.isEmpty()) return state
    return state.copy(
        pendingInteractions = state.pendingInteractions.filterNot { it.interactionId == interactionId },
        dismissedInteractionIds = state.dismissedInteractionIds - interactionId,
    )
}

private fun applyExtensionEvent(state: BothyState, params: JsonObject): BothyState {
    val event = runCatching {
        ProtocolJson.decodeFromJsonElement(SessionExtensionEventNotification.serializer(), params)
    }.getOrElse {
        SessionExtensionEventNotification(
            sessionId = params.stringOrEmpty("sessionId"),
            cursorSeq = params.longOrNull("cursorSeq") ?: 0L,
            recordedAtEpochMillis = params.longOrNull("recordedAtEpochMillis") ?: 0L,
            namespace = params.stringOrEmpty("namespace"),
            eventType = params.stringOrEmpty("eventType"),
            payloadJson = params.stringOrEmpty("payloadJson"),
        )
    }
    if (event.namespace == "cards" && (event.eventType == "offer_updated" || event.eventType == "offer")) {
        val offer = runCatching { ProtocolJson.decodeFromString(Offer.serializer(), event.payloadJson) }.getOrNull()
            ?: return state
        return state.copy(offers = state.offers + (event.sessionId to offer))
    }
    return state
}

private fun applyBoardUpdated(state: BothyState, params: JsonObject): BothyState {
    val update = runCatching { ProtocolJson.decodeFromJsonElement(BoardUpdatedNotification.serializer(), params) }
        .getOrNull() ?: return state
    val current = state.swarmStatus
    val matchesSwarm = current != null && update.sessionId == current.sessionId
    val matchesFocused = update.sessionId == state.focusedSessionId
    if (!matchesSwarm && !matchesFocused) return state
    val nextStatus = if (current != null && update.sessionId == current.sessionId) {
        val nextTasks = update.task?.let { incoming ->
            current.tasks.filterNot { it.taskId == incoming.taskId } + incoming
        } ?: current.tasks
        current.copy(boardHeadSeq = update.headSeq, tasks = nextTasks)
    } else {
        current
    }
    val nextMessages = update.message?.let { incoming ->
        (state.swarmBoardMessages.filterNot { it.seq == incoming.seq } + incoming).sortedBy { it.seq }
    } ?: state.swarmBoardMessages
    return state.copy(
        swarmStatus = nextStatus,
        swarmBoardMessages = nextMessages,
        todos = resolveLiveTodos(state.items, nextStatus, state.focusedSessionId),
    )
}

private fun applySwarmRosterChanged(state: BothyState, params: JsonObject): BothyState {
    val current = state.swarmStatus ?: return state
    val changed = runCatching { ProtocolJson.decodeFromJsonElement(SwarmRosterChangedNotification.serializer(), params) }
        .getOrNull() ?: return state
    if (changed.sessionId != current.sessionId) return state
    val nextMembers = current.members.filterNot { it.memberId == changed.member.memberId } + changed.member
    return state.copy(swarmStatus = current.copy(boardHeadSeq = changed.headSeq, members = nextMembers))
}
