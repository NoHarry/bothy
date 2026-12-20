@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.InteractionResponse
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.SteerOutcome
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.bothy.client.protocol.CardsReadResult
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.ReverseRpcResponder
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.protocol.isApprove
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private sealed interface ApprovalClaim {
    data class Claimed(
        val generation: Int,
        val approval: PendingApproval,
        val sessionKey: ApprovalSessionKey,
        val handleKey: ApprovalHandleKey,
        val handle: PendingReverseApprovalHandle?,
    ) : ApprovalClaim

    data object IncompleteContext : ApprovalClaim
    data object Rejected : ApprovalClaim
}

fun BothyStore.dismissApprovalModal(pendingId: String, sessionId: String? = null) {
    val effectiveSessionId = resolveExplicitSessionId(pendingId, sessionId)
    val key = ApprovalSessionKey(effectiveSessionId, pendingId)
    if (key in currentState.scopedDismissedApprovals) return
    updateStateImmediate { s ->
        val nextScoped = s.scopedDismissedApprovals + key
        s.copy(
            scopedDismissedApprovals = nextScoped,
            dismissedApprovalIds = nextScoped.mapTo(linkedSetOf()) { it.approvalId },
        )
    }
}

fun BothyStore.reopenApprovalModal(pendingId: String, sessionId: String? = null) {
    val effectiveSessionId = resolveExplicitSessionId(pendingId, sessionId)
    val key = ApprovalSessionKey(effectiveSessionId, pendingId)
    val hasFlatFallback = currentState.scopedDismissedApprovals.isEmpty() && pendingId in currentState.dismissedApprovalIds
    if (key !in currentState.scopedDismissedApprovals && !hasFlatFallback) return
    updateStateImmediate { s ->
        val nextScoped = s.scopedDismissedApprovals - key
        s.copy(
            scopedDismissedApprovals = nextScoped,
            dismissedApprovalIds = nextScoped.mapTo(linkedSetOf()) { it.approvalId },
        )
    }
}

/**
 * Launches approval settlement on [BothyStore.scope] so closing or recomposing an approval
 * modal sheet can never cancel an in-flight wire send.
 */
fun BothyStore.submitApprovalDecision(
    pendingId: String,
    decision: ApprovalDecision,
    expectedGeneration: Int? = null,
    sessionId: String? = null,
    onComplete: ((ScopedActionResult<Boolean>) -> Unit)? = null,
): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
    if (onComplete != null) {
        val result = runScopedAction {
            decideApprovalOnStoreScope(pendingId, decision, expectedGeneration, sessionId)
        }
        onComplete(result)
    } else {
        decideApprovalOnStoreScope(pendingId, decision, expectedGeneration, sessionId)
    }
}

/**
 * Atomically claims and settles [pendingId] using Protocol v3 (`APPROVE_ONCE` / `APPROVE_SESSION` / `DENY`).
 *
 * Wire settlement runs on [BothyStore.scope] so cancelling a caller/UI coroutine after dispatch
 * never aborts an in-flight approval response.
 */
suspend fun BothyStore.decideApproval(
    pendingId: String,
    decision: ApprovalDecision,
    expectedGeneration: Int? = null,
    sessionId: String? = null,
): Boolean {
    val sink = coroutineContext[ScopedActionErrorSink]
    val deferred = scope.async(context = sink ?: EmptyCoroutineContext, start = CoroutineStart.UNDISPATCHED) {
        decideApprovalOnStoreScope(pendingId, decision, expectedGeneration, sessionId)
    }
    return deferred.await()
}

private suspend fun BothyStore.decideApprovalOnStoreScope(
    pendingId: String,
    decision: ApprovalDecision,
    expectedGeneration: Int?,
    sessionId: String?,
): Boolean {
    val claim = claimApprovalDecision(pendingId, decision, expectedGeneration, sessionId)
    return when (claim) {
        ApprovalClaim.Rejected -> false
        ApprovalClaim.IncompleteContext -> {
            recordActionError("Approval context is incomplete; cannot approve.")
            false
        }
        is ApprovalClaim.Claimed -> settleClaimedApproval(claim, decision)
    }
}

internal suspend fun BothyStore.handleSteerOutcome(
    sessionId: String,
    optimisticId: String,
    res: TurnSteerResult,
): Boolean = when (res.outcome) {
    SteerOutcome.ACCEPTED -> {
        res.turnId?.let { bindOptimisticUserTurnId(sessionId, optimisticId, it) }
        true
    }
    SteerOutcome.DUPLICATE -> {
        removeOptimisticUserMessage(sessionId, optimisticId)
        true
    }
    SteerOutcome.NOT_RUNNING -> {
        removeOptimisticUserMessage(sessionId, optimisticId)
        recordActionError("No active turn is running to steer; send as a new message instead.")
        false
    }
    SteerOutcome.REJECTED -> {
        removeOptimisticUserMessage(sessionId, optimisticId)
        recordActionError("Steering message was rejected by server.")
        false
    }
}

suspend fun BothyStore.answerQuestion(question: UserQuestion, text: String): Boolean {
    val trimmed = text.trim()
    val sid = question.sessionId.ifBlank { currentState.focusedSessionId }
    if (trimmed.isEmpty() || sid.isEmpty()) return false
    var accepted = false
    val ok = guardAction {
        accepted = requireClient().answerQuestion(sessionId = sid, questionId = question.id, answerText = trimmed)
        if (disposed.load()) return@guardAction
        if (accepted) {
            updateStateImmediate { s ->
                s.copy(pendingQuestions = s.pendingQuestions.filterNot { it.questionId == question.id })
            }
        } else {
            recordActionError("Question answer was rejected by server.")
        }
    }
    return ok && accepted
}

fun BothyStore.dismissInteractionModal(interactionId: String) {
    if (interactionId in currentState.dismissedInteractionIds) return
    updateStateImmediate { it.copy(dismissedInteractionIds = it.dismissedInteractionIds + interactionId) }
}

fun BothyStore.reopenInteractionModal(interactionId: String) {
    if (interactionId !in currentState.dismissedInteractionIds) return
    updateStateImmediate { it.copy(dismissedInteractionIds = it.dismissedInteractionIds - interactionId) }
}

suspend fun BothyStore.respondInteraction(
    interactionId: String,
    response: InteractionResponse,
): Boolean = guardAction {
    requireClient().respondInteraction(interactionId, response)
    if (disposed.load()) return@guardAction
    updateStateImmediate { s ->
        s.copy(
            pendingInteractions = s.pendingInteractions.filterNot { it.interactionId == interactionId },
            dismissedInteractionIds = s.dismissedInteractionIds - interactionId,
        )
    }
}

internal fun BothyStore.onReverseApproval(
    generation: Int,
    request: ApprovalRequestParams,
    responder: ReverseRpcResponder,
) {
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        registerReverseApproval(generation, request, responder)
    }
}

internal suspend fun BothyStore.cancelPendingApprovalsWithoutApproving() {
    val pending = approvalMutex.withLock { approvalHandles.drain().values.toList() }
    for (handle in pending) {
        if (!handle.responder.isSettled) {
            runCatching {
                handle.responder.respondError(JsonRpcErrorCodes.REJECTED, "Connection closed.")
            }
        }
    }
}

private suspend fun BothyStore.registerReverseApproval(
    generation: Int,
    request: ApprovalRequestParams,
    responder: ReverseRpcResponder,
) {
    var rejectIncomingReason: String? = null
    var superseded: PendingReverseApprovalHandle? = null
    approvalMutex.withLock {
        if (isStaleGeneration(generation) || currentState.isApprovalTerminal(request.approvalId, request.sessionId)) {
            rejectIncomingReason = "Approval not active."
            return@withLock
        }
        val handleKey = ApprovalHandleKey(generation, request.sessionId, request.approvalId)
        val existing = approvalHandles[handleKey]
        if (existing != null && existing.settling) {
            rejectIncomingReason = "Approval settlement already in progress."
            return@withLock
        }
        superseded = existing
        approvalHandles[handleKey] = PendingReverseApprovalHandle(generation, request, responder)
        recordIncomingReverseApprovalState(request)
    }
    rejectIncomingReason?.let { reason ->
        runCatching { responder.respondError(JsonRpcErrorCodes.REJECTED, reason) }
        return
    }
    superseded?.takeIf { !it.responder.isSettled }?.let { prev ->
        runCatching { prev.responder.respondError(JsonRpcErrorCodes.REJECTED, "Superseded by newer approval.") }
    }
}

private fun BothyStore.recordIncomingReverseApprovalState(request: ApprovalRequestParams) {
    val sessionKey = ApprovalSessionKey(request.sessionId, request.approvalId)
    updateStateImmediate { s ->
        val nextScoped = s.scopedReverseApprovals + (sessionKey to request)
        val nextDismissed = s.scopedDismissedApprovals - sessionKey
        s.copy(
            scopedReverseApprovals = nextScoped,
            scopedDismissedApprovals = nextDismissed,
            reverseApprovals = projectFlatApprovals(nextScoped, s.focusedSessionId),
            dismissedApprovalIds = nextDismissed.mapTo(linkedSetOf()) { it.approvalId },
        )
    }
}

private suspend fun BothyStore.claimApprovalDecision(
    pendingId: String,
    decision: ApprovalDecision,
    expectedGeneration: Int?,
    sessionId: String?,
): ApprovalClaim = approvalMutex.withLock {
    val generation = connectGen.load()
    val snapshot = currentState
    if (disposed.load() || !snapshot.connected) return@withLock ApprovalClaim.Rejected
    if (expectedGeneration != null && expectedGeneration != generation) return@withLock ApprovalClaim.Rejected
    val approval = snapshot.pendingApprovalById(pendingId, sessionId) ?: return@withLock ApprovalClaim.Rejected
    val sessionKey = ApprovalSessionKey(approval.threadId, approval.pendingId)
    if (snapshot.isApprovalTerminal(approval.pendingId, approval.threadId)) return@withLock ApprovalClaim.Rejected
    if (sessionKey in snapshot.scopedRespondingApprovals) return@withLock ApprovalClaim.Rejected
    if (decision.isApprove && !approval.hasEssentialContext) return@withLock ApprovalClaim.IncompleteContext
    val handleKey = ApprovalHandleKey(generation, approval.threadId, approval.pendingId)
    val handle = approvalHandles[handleKey]
    if (handle != null && (handle.settling || handle.responder.isSettled)) return@withLock ApprovalClaim.Rejected
    handle?.settling = true
    markApprovalResponding(sessionKey)
    ApprovalClaim.Claimed(generation, approval, sessionKey, handleKey, handle)
}

private suspend fun BothyStore.settleClaimedApproval(
    claim: ApprovalClaim.Claimed,
    decision: ApprovalDecision,
): Boolean = try {
    val accepted = deliverApprovalDecision(claim, decision)
    if (accepted) {
        releaseClaimedHandle(claim, removeHandle = true)
        true
    } else {
        releaseClaimedHandle(claim, removeHandle = false)
        failApprovalDecision(claim.generation, claim.sessionKey, "Server rejected approval response.")
        false
    }
} catch (cancelled: CancellationException) {
    releaseClaimedHandle(claim, removeHandle = false)
    clearApprovalResponding(claim.generation, claim.sessionKey)
    throw cancelled
} catch (error: Throwable) {
    val shouldDrop = claim.handle != null && (
        claim.handle.responder.isSettled ||
            claim.handle.responder.isCompromised ||
            isStaleGeneration(claim.generation)
        )
    releaseClaimedHandle(claim, removeHandle = shouldDrop)
    failApprovalDecision(claim.generation, claim.sessionKey, describeError(error))
    false
}

private suspend fun BothyStore.releaseClaimedHandle(
    claim: ApprovalClaim.Claimed,
    removeHandle: Boolean,
) {
    val handle = claim.handle ?: return
    approvalMutex.withLock {
        handle.settling = false
        if (removeHandle && approvalHandles[claim.handleKey] === handle) {
            approvalHandles.remove(claim.handleKey)
        }
    }
}

private suspend fun BothyStore.deliverApprovalDecision(
    claim: ApprovalClaim.Claimed,
    decision: ApprovalDecision,
): Boolean {
    val handle = claim.handle
    if (handle != null && handle.generation == claim.generation && !handle.responder.isSettled) {
        handle.responder.respondResult(
            buildJsonObject {
                put("sessionId", handle.request.sessionId)
                put("approvalId", handle.request.approvalId)
                put("decision", decision.name)
            },
        )
        return true
    }
    return requireClient().respondApproval(
        sessionId = claim.approval.threadId.ifEmpty { currentState.focusedSessionId },
        approvalId = claim.approval.pendingId,
        decision = decision,
    )
}

private fun BothyStore.resolveExplicitSessionId(pendingId: String, sessionId: String?): String =
    sessionId?.takeIf { it.isNotEmpty() }
        ?: currentState.pendingApprovalById(pendingId, null)?.threadId.orEmpty()

private fun BothyStore.markApprovalResponding(sessionKey: ApprovalSessionKey) {
    updateStateImmediate { s ->
        val next = s.scopedRespondingApprovals + sessionKey
        s.copy(
            scopedRespondingApprovals = next,
            respondingApprovalIds = next.mapTo(linkedSetOf()) { it.approvalId },
        )
    }
}

private fun BothyStore.clearApprovalResponding(generation: Int, sessionKey: ApprovalSessionKey) {
    if (isStaleGeneration(generation)) return
    updateStateImmediate { s ->
        val next = s.scopedRespondingApprovals - sessionKey
        s.copy(
            scopedRespondingApprovals = next,
            respondingApprovalIds = next.mapTo(linkedSetOf()) { it.approvalId },
        )
    }
}

private suspend fun BothyStore.failApprovalDecision(
    generation: Int,
    sessionKey: ApprovalSessionKey,
    message: String,
) {
    if (isStaleGeneration(generation)) return
    recordActionError(message)
    clearApprovalResponding(generation, sessionKey)
}

internal fun mergeCardsResult(
    existing: Map<String, Offer>,
    sessionId: String?,
    result: CardsReadResult,
): Map<String, Offer> {
    if (result.offers.isEmpty() && result.offer == null) return existing
    val merged = LinkedHashMap(existing)
    merged.putAll(result.offers)
    if (!sessionId.isNullOrEmpty() && result.offer != null) {
        merged[sessionId] = result.offer
    }
    return merged
}

internal fun prependUniqueItems(
    older: List<ConversationItem>,
    existing: List<ConversationItem>,
): List<ConversationItem> {
    if (older.isEmpty()) return existing
    val seenRawIds = existing.mapNotNullTo(hashSetOf()) { it.rawItemId.takeIf(String::isNotEmpty) }
    val seenIds = existing.mapTo(hashSetOf()) { it.id }
    val seenSeqKeys = existing.mapNotNullTo(hashSetOf()) { itemSeqDedupKey(it) }
    val uniqueOlder = older.filter { item ->
        val rawDup = item.rawItemId.isNotEmpty() && item.rawItemId in seenRawIds
        val idDup = item.id in seenIds
        val seqDup = itemSeqDedupKey(item)?.let { it in seenSeqKeys } == true
        !rawDup && !idDup && !seqDup
    }
    return if (uniqueOlder.isEmpty()) existing else uniqueOlder + existing
}

private fun itemSeqDedupKey(item: ConversationItem): Pair<Long, Boolean>? {
    val seq = extractSeqFromItemId(item.rawItemId) ?: return null
    val isReasoning = item.rawItemId.endsWith(".r") ||
        (item is MessageItem && item.role == TranscriptRole.THINKING)
    return seq to isReasoning
}

internal fun supportsDeviceTools(state: BothyState): Boolean =
    ServerFeatures.DEVICE_MEDIA in state.features ||
        state.deviceStatus.isAndroid ||
        state.deviceStatus.deviceToolsSupported
