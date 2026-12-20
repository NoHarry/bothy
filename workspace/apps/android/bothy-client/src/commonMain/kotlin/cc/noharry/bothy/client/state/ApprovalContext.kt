package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.bothy.client.protocol.ApprovalItem
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.UserMessageItem

/** Outcome of reconciling incoming tool identity/arguments with retained [ApprovalEvidence]. */
data class ApprovalReconciliationResult(
    val toolCallId: String,
    val toolName: String,
    val argumentsJson: String?,
    val domain: String,
    val conflict: Boolean,
)

/**
 * Chooses the authoritative anchor index for [pendingId] in [threadItems], prioritizing
 * live rows (and [liveAnchorItemId]) over historical rows and respecting [reverseItemId].
 */
fun findApprovalAnchorIndex(
    threadItems: List<ConversationItem>?,
    pendingId: String,
    historicalItemIds: Set<Long> = emptySet(),
    liveAnchorItemId: Long? = null,
    reverseItemId: Long? = null,
): Int {
    if (threadItems == null) return -1
    findLiveAnchorIndex(threadItems, pendingId, historicalItemIds, liveAnchorItemId)?.let { return it }
    if (liveAnchorItemId != null) return -1
    if (reverseItemId != null && reverseItemId != 0L) {
        return threadItems.indexOfLast { isPendingMatch(it, pendingId) && it.id == reverseItemId }
    }
    return findHistoricalAnchorIndex(threadItems, pendingId)
}

private fun findLiveAnchorIndex(
    items: List<ConversationItem>,
    pendingId: String,
    historicalIds: Set<Long>,
    liveAnchorItemId: Long?,
): Int? {
    if (liveAnchorItemId != null && liveAnchorItemId > 0L) {
        items.indexOfLast { isPendingMatch(it, pendingId) && it.id == liveAnchorItemId }.takeIf { it >= 0 }?.let { return it }
    }
    items.indexOfLast { isPendingMatch(it, pendingId) && it.id > 0L && it.id !in historicalIds }
        .takeIf { it >= 0 }?.let { return it }
    if (liveAnchorItemId != null) {
        items.indexOfLast { isPendingMatch(it, pendingId) && it.id == liveAnchorItemId }.takeIf { it >= 0 }?.let { return it }
    }
    return items.indexOfLast { isPendingMatch(it, pendingId) && it.id !in historicalIds }.takeIf { it >= 0 }
}

private fun findHistoricalAnchorIndex(items: List<ConversationItem>, pendingId: String): Int {
    items.indexOfLast { isPendingMatch(it, pendingId) && it.id > 0L }.takeIf { it >= 0 }?.let { return it }
    items.indexOfLast { isPendingMatch(it, pendingId) }.takeIf { it >= 0 }?.let { return it }
    return items.indexOfLast { it is ApprovalItem && it.pendingId == pendingId }
}

private fun isPendingMatch(item: ConversationItem, pendingId: String): Boolean =
    item is ApprovalItem && item.pendingId == pendingId && item.status == ConfirmationStatus.PENDING

/**
 * Reconciles an incoming approval's tool identity & arguments against retained [evidence],
 * merging missing fields ONLY when same-call identity is positively established and
 * tool name / lossless JSON arguments are mutually compatible.
 */
fun reconcileApprovalWithEvidence(
    toolItemId: Long? = null,
    toolCallId: String,
    toolName: String,
    argumentsJson: String?,
    domain: String,
    evidence: ApprovalEvidence?,
    fromToolCallRow: Boolean = false,
    incomingIsHistorical: Boolean = false,
): ApprovalReconciliationResult {
    if (evidence == null) {
        return ApprovalReconciliationResult(toolCallId, toolName, argumentsJson, domain, conflict = false)
    }
    val nextDomain = domain.ifBlank { evidence.observedDomain.ifBlank { domain } }
    if (evidence.toolObservationRevoked) {
        return ApprovalReconciliationResult(toolCallId, toolName, argumentsJson, nextDomain, conflict = false)
    }
    val conflict = detectEvidenceConflict(
        toolItemId = toolItemId,
        toolCallId = toolCallId,
        toolName = toolName,
        argumentsJson = argumentsJson,
        evidence = evidence,
        fromToolCallRow = fromToolCallRow,
        incomingIsHistorical = incomingIsHistorical,
    )
    val sameIdentity = isSameToolCallIdentity(toolItemId, toolCallId, toolName, evidence)
    val canInherit = !conflict && (!fromToolCallRow || sameIdentity)
    return ApprovalReconciliationResult(
        toolCallId = if (canInherit && !hasToolCallId(toolCallId) && hasToolCallId(evidence.observedToolCallId)) {
            evidence.observedToolCallId
        } else {
            toolCallId
        },
        toolName = if (canInherit && toolName.isBlank() && evidence.observedToolName.isNotBlank()) {
            evidence.observedToolName
        } else {
            toolName
        },
        argumentsJson = if (canInherit && !hasValidApprovalArguments(argumentsJson) && hasValidApprovalArguments(evidence.observedArguments)) {
            evidence.observedArguments
        } else {
            argumentsJson
        },
        domain = nextDomain,
        conflict = conflict,
    )
}

private fun detectEvidenceConflict(
    toolItemId: Long?,
    toolCallId: String,
    toolName: String,
    argumentsJson: String?,
    evidence: ApprovalEvidence,
    fromToolCallRow: Boolean,
    incomingIsHistorical: Boolean,
): Boolean {
    if (hasToolCallId(evidence.observedToolCallId) && hasToolCallId(toolCallId) && toolCallId != evidence.observedToolCallId) {
        return true
    }
    val revTool = toolName.trim()
    val obsTool = evidence.observedToolName.trim()
    if (obsTool.isNotEmpty() && revTool.isNotEmpty() && revTool != obsTool) return true
    if (hasValidApprovalArguments(evidence.observedArguments) &&
        hasValidApprovalArguments(argumentsJson) &&
        !approvalArgumentsEqual(argumentsJson!!, evidence.observedArguments!!)
    ) {
        return true
    }
    val sameIdentity = isSameToolCallIdentity(toolItemId, toolCallId, toolName, evidence)
    return fromToolCallRow && incomingIsHistorical && evidence.observedToolFromLive &&
        evidence.hasObservedToolIdentity && !sameIdentity
}

/**
 * Pure, single-source approval context resolver shared by [BothyState], [BothyStore], and approval UI.
 */
fun resolveApprovalContext(
    pendingId: String,
    threadId: String,
    itemId: Long,
    domain: String,
    mode: ConfirmationMode,
    alwaysAsk: Boolean,
    fromReverseRpc: Boolean,
    reverseToolName: String = "",
    reverseArgumentsJson: String? = null,
    threadItems: List<ConversationItem>? = null,
    historicalItemIds: Set<Long> = emptySet(),
    explicitApprovalIndex: Int? = null,
    priorContextAmbiguous: Boolean = false,
    priorEvidence: ApprovalEvidence? = null,
    hasOlder: Boolean = false,
): PendingApproval {
    val params = buildResolveParams(
        pendingId = pendingId,
        threadId = threadId,
        itemId = itemId,
        domain = domain,
        mode = mode,
        alwaysAsk = alwaysAsk,
        reverseToolName = reverseToolName,
        reverseArgumentsJson = reverseArgumentsJson,
        threadItems = threadItems,
        historicalItemIds = historicalItemIds,
        explicitApprovalIndex = explicitApprovalIndex,
        priorContextAmbiguous = priorContextAmbiguous,
        priorEvidence = priorEvidence,
        hasOlder = hasOlder,
    )
    return if (!fromReverseRpc) resolveTranscriptApproval(params) else resolveReverseRpcApproval(params)
}

private fun buildResolveParams(
    pendingId: String,
    threadId: String,
    itemId: Long,
    domain: String,
    mode: ConfirmationMode,
    alwaysAsk: Boolean,
    reverseToolName: String,
    reverseArgumentsJson: String?,
    threadItems: List<ConversationItem>?,
    historicalItemIds: Set<Long>,
    explicitApprovalIndex: Int?,
    priorContextAmbiguous: Boolean,
    priorEvidence: ApprovalEvidence?,
    hasOlder: Boolean,
): ResolveParams {
    val approvalIndex = explicitApprovalIndex ?: findApprovalAnchorIndex(
        threadItems, pendingId, historicalItemIds, priorEvidence?.liveAnchorItemId, priorEvidence?.reverseItemId,
    )
    val hasVisibleAnchor = threadItems != null && approvalIndex in threadItems.indices
    val contradicted = isObservedToolContradictedInTranscript(
        threadItems, if (hasVisibleAnchor) approvalIndex else -1, priorEvidence, historicalItemIds,
    )
    val effectiveEvidence = if (contradicted && priorEvidence != null) priorEvidence.revokeObservedTool() else priorEvidence
    return ResolveParams(
        pendingId = pendingId,
        threadId = threadId,
        effectiveItemId = if (hasVisibleAnchor) threadItems[approvalIndex].id else (priorEvidence?.authoritativeAnchorItemId ?: itemId),
        domain = domain,
        mode = mode,
        alwaysAsk = alwaysAsk,
        reverseToolName = reverseToolName,
        reverseArgumentsJson = reverseArgumentsJson,
        threadItems = threadItems,
        historicalItemIds = historicalItemIds,
        approvalIndex = approvalIndex,
        anchorIsHistorical = hasVisibleAnchor && threadItems[approvalIndex].id in historicalItemIds,
        canCorrelate = hasVisibleAnchor && effectiveEvidence?.staleTranscriptBlocked != true,
        priorAmbiguous = priorContextAmbiguous || (priorEvidence?.ambiguous == true),
        effectiveEvidence = effectiveEvidence,
        hasOlder = hasOlder,
    )
}

private data class ResolveParams(
    val pendingId: String,
    val threadId: String,
    val effectiveItemId: Long,
    val domain: String,
    val mode: ConfirmationMode,
    val alwaysAsk: Boolean,
    val reverseToolName: String,
    val reverseArgumentsJson: String?,
    val threadItems: List<ConversationItem>?,
    val historicalItemIds: Set<Long>,
    val approvalIndex: Int,
    val anchorIsHistorical: Boolean,
    val canCorrelate: Boolean,
    val priorAmbiguous: Boolean,
    val effectiveEvidence: ApprovalEvidence?,
    val hasOlder: Boolean,
)

private data class MutableApprovalDraft(
    var toolCallId: String = "",
    var toolName: String = "",
    var argumentsJson: String? = null,
    var domain: String = "",
    var computedAmbiguous: Boolean = false,
    var canClearPrior: Boolean = false,
)

private fun resolveTranscriptApproval(p: ResolveParams): PendingApproval {
    val correlation = if (p.canCorrelate) {
        correlatePrecedingToolCall(p.threadItems!!, p.approvalIndex)
    } else {
        ToolCallCorrelation()
    }
    val toolIsHistorical = correlation.matched != null && correlation.matched.id in p.historicalItemIds
    val attributionHistorical = p.anchorIsHistorical || toolIsHistorical
    val outcome = classifyApprovalPrefixOutcome(p.canCorrelate, p.anchorIsHistorical, toolIsHistorical, correlation, p.hasOlder)
    val draft = MutableApprovalDraft(
        toolCallId = correlation.matched?.toolCallId.orEmpty(),
        toolName = correlation.matched?.toolName.orEmpty(),
        argumentsJson = correlation.matched?.argumentsJson,
        domain = p.domain,
        computedAmbiguous = correlation.ambiguous,
    )
    reconcileTranscriptDraft(p, correlation, outcome, attributionHistorical, draft)
    val canClearPrior = outcome == ApprovalPrefixOutcome.COMPLETE_MATCHED && !draft.computedAmbiguous
    val ambiguous = draft.computedAmbiguous || (p.priorAmbiguous && !canClearPrior)
    return PendingApproval(
        pendingId = p.pendingId,
        threadId = p.threadId,
        itemId = p.effectiveItemId,
        domain = draft.domain,
        mode = p.mode,
        toolCallId = if (ambiguous) "" else draft.toolCallId,
        toolName = if (ambiguous) "" else draft.toolName,
        argumentsJson = if (ambiguous) null else draft.argumentsJson,
        alwaysAsk = p.alwaysAsk,
        fromReverseRpc = false,
        contextAmbiguous = ambiguous,
    )
}

private fun reconcileTranscriptDraft(
    p: ResolveParams,
    correlation: ToolCallCorrelation,
    outcome: ApprovalPrefixOutcome,
    attributionHistorical: Boolean,
    draft: MutableApprovalDraft,
) {
    val ev = p.effectiveEvidence
    if (attributionHistorical && ev?.toolObservationRevoked == true) {
        draft.toolCallId = ""
        draft.toolName = ""
        draft.argumentsJson = null
        return
    }
    val prefixComplete = !p.hasOlder || correlation.turnBoundaryReached
    val shouldReconcile = ev != null &&
        outcome != ApprovalPrefixOutcome.COMPLETE_NEGATIVE &&
        (!prefixComplete || (attributionHistorical && ev.observedToolFromLive))
    if (draft.computedAmbiguous || !shouldReconcile) return
    val matched = correlation.matched
    if (matched != null) {
        val merged = reconcileApprovalWithEvidence(
            toolItemId = matched.id,
            toolCallId = draft.toolCallId,
            toolName = draft.toolName,
            argumentsJson = draft.argumentsJson,
            domain = draft.domain,
            evidence = ev,
            fromToolCallRow = true,
            incomingIsHistorical = attributionHistorical,
        )
        draft.computedAmbiguous = merged.conflict
        draft.toolCallId = merged.toolCallId
        draft.toolName = merged.toolName
        draft.argumentsJson = merged.argumentsJson
        draft.domain = merged.domain
    } else if (!p.priorAmbiguous && ev.hasObservedContext) {
        adoptObservedEvidence(ev, draft)
    }
}

private fun resolveReverseRpcApproval(p: ResolveParams): PendingApproval {
    val invalidated = p.effectiveEvidence?.reverseContextInvalidated == true
    val draft = MutableApprovalDraft(
        toolCallId = "",
        toolName = if (invalidated) "" else p.reverseToolName,
        argumentsJson = if (invalidated) null else p.reverseArgumentsJson,
        domain = p.domain,
    )
    if (p.canCorrelate) {
        resolveReverseWithVisibleAnchor(p, invalidated, draft)
    } else if (invalidated) {
        adoptRetainedOrClear(p, draft)
    } else {
        mergeWithEvidence(p.effectiveEvidence, draft, fromToolCallRow = false)
    }
    val contextAmbiguous = draft.computedAmbiguous || (p.priorAmbiguous && !draft.canClearPrior)
    return PendingApproval(
        pendingId = p.pendingId,
        threadId = p.threadId,
        itemId = p.effectiveItemId,
        domain = draft.domain,
        mode = p.mode,
        toolCallId = draft.toolCallId,
        toolName = draft.toolName,
        argumentsJson = draft.argumentsJson,
        alwaysAsk = p.alwaysAsk,
        fromReverseRpc = true,
        contextAmbiguous = contextAmbiguous,
    )
}

private fun resolveReverseWithVisibleAnchor(
    p: ResolveParams,
    invalidated: Boolean,
    draft: MutableApprovalDraft,
) {
    val correlation = correlatePrecedingToolCall(p.threadItems!!, p.approvalIndex)
    val toolHistorical = correlation.matched != null && correlation.matched.id in p.historicalItemIds
    val attributionHistorical = p.anchorIsHistorical || toolHistorical
    val outcome = classifyApprovalPrefixOutcome(true, p.anchorIsHistorical, toolHistorical, correlation, p.hasOlder)
    val prefixComplete = !p.hasOlder || correlation.turnBoundaryReached
    when {
        correlation.ambiguous -> draft.computedAmbiguous = true
        correlation.matched != null -> resolveReverseMatchedTool(
            p, correlation.matched, outcome, prefixComplete, attributionHistorical, invalidated, draft,
        )
        outcome == ApprovalPrefixOutcome.COMPLETE_NEGATIVE -> {
            if (invalidated || p.effectiveEvidence?.hasReverseCallBinding == true) {
                draft.toolCallId = ""
                draft.toolName = ""
                draft.argumentsJson = null
            }
        }
        invalidated -> adoptRetainedOrClear(p, draft)
        else -> mergeWithEvidence(p.effectiveEvidence, draft, fromToolCallRow = false)
    }
}

private fun resolveReverseMatchedTool(
    p: ResolveParams,
    matched: ToolCallItem,
    outcome: ApprovalPrefixOutcome,
    prefixComplete: Boolean,
    attributionHistorical: Boolean,
    invalidated: Boolean,
    draft: MutableApprovalDraft,
) {
    val ev = p.effectiveEvidence
    val reverseCompatible = !invalidated && isToolCallCompatibleWithReverseBinding(matched, ev)
    val shouldReconcile = ev != null && (!prefixComplete || (attributionHistorical && ev.observedToolFromLive))
    if (attributionHistorical && ev?.toolObservationRevoked == true) {
        if (invalidated) {
            draft.toolCallId = ""
            draft.toolName = ""
            draft.argumentsJson = null
        }
        return
    }
    if (!reverseCompatible) {
        resolveIncompatibleReverseTool(ev, matched, outcome, shouldReconcile, attributionHistorical, invalidated, draft)
    } else {
        resolveCompatibleReverseTool(ev, matched, outcome, shouldReconcile, attributionHistorical, draft)
    }
}

private fun resolveIncompatibleReverseTool(
    ev: ApprovalEvidence?,
    matched: ToolCallItem,
    outcome: ApprovalPrefixOutcome,
    shouldReconcile: Boolean,
    attributionHistorical: Boolean,
    invalidated: Boolean,
    draft: MutableApprovalDraft,
) {
    draft.toolCallId = matched.toolCallId
    draft.toolName = matched.toolName
    draft.argumentsJson = matched.argumentsJson
    if (attributionHistorical) {
        if (ev != null && ev.observedToolFromLive) {
            mergeWithEvidence(ev, draft, matched.id, fromToolCallRow = true, incomingIsHistorical = true, clearArgsOnConflict = true)
        } else if (!invalidated) {
            draft.computedAmbiguous = true
            draft.argumentsJson = null
        }
    } else if (shouldReconcile) {
        mergeWithEvidence(ev, draft, matched.id, fromToolCallRow = true, incomingIsHistorical = false, clearArgsOnConflict = true)
    }
    if (!draft.computedAmbiguous &&
        outcome == ApprovalPrefixOutcome.COMPLETE_MATCHED &&
        draft.toolName.isNotBlank() &&
        hasValidApprovalArguments(draft.argumentsJson)
    ) {
        draft.canClearPrior = true
    }
}

private fun resolveCompatibleReverseTool(
    ev: ApprovalEvidence?,
    matched: ToolCallItem,
    outcome: ApprovalPrefixOutcome,
    shouldReconcile: Boolean,
    attributionHistorical: Boolean,
    draft: MutableApprovalDraft,
) {
    draft.toolCallId = matched.toolCallId
    val revTool = draft.toolName.trim()
    val matchedTool = matched.toolName.trim()
    val revHasArgs = hasValidApprovalArguments(draft.argumentsJson)
    val matchedHasArgs = hasValidApprovalArguments(matched.argumentsJson)
    when {
        revTool.isEmpty() -> {
            draft.toolName = matched.toolName
            if (!revHasArgs) {
                draft.argumentsJson = matched.argumentsJson
            } else if (matchedHasArgs && !approvalArgumentsEqual(draft.argumentsJson!!, matched.argumentsJson!!)) {
                draft.computedAmbiguous = true
            }
        }
        matchedTool.isNotEmpty() && matchedTool != revTool -> draft.computedAmbiguous = true
        !revHasArgs -> draft.argumentsJson = matched.argumentsJson
        matchedHasArgs && !approvalArgumentsEqual(draft.argumentsJson!!, matched.argumentsJson!!) ->
            draft.computedAmbiguous = true
    }
    if (!draft.computedAmbiguous && shouldReconcile) {
        mergeWithEvidence(ev, draft, matched.id, fromToolCallRow = true, incomingIsHistorical = attributionHistorical, clearArgsOnConflict = attributionHistorical)
    }
    if (!draft.computedAmbiguous && outcome == ApprovalPrefixOutcome.COMPLETE_MATCHED) {
        draft.canClearPrior = true
    }
}

private fun adoptRetainedOrClear(p: ResolveParams, draft: MutableApprovalDraft) {
    val ev = p.effectiveEvidence
    if (ev != null && !p.priorAmbiguous && ev.hasObservedContext) {
        adoptObservedEvidence(ev, draft)
    } else {
        draft.toolCallId = ""
        draft.toolName = ""
        draft.argumentsJson = null
    }
}

private fun adoptObservedEvidence(ev: ApprovalEvidence, draft: MutableApprovalDraft) {
    draft.toolCallId = ev.observedToolCallId
    draft.toolName = ev.observedToolName
    draft.argumentsJson = ev.observedArguments
    if (draft.domain.isBlank() && ev.observedDomain.isNotBlank()) draft.domain = ev.observedDomain
}

private fun mergeWithEvidence(
    ev: ApprovalEvidence?,
    draft: MutableApprovalDraft,
    toolItemId: Long? = null,
    fromToolCallRow: Boolean,
    incomingIsHistorical: Boolean = false,
    clearArgsOnConflict: Boolean = false,
) {
    if (ev == null) return
    val merged = reconcileApprovalWithEvidence(
        toolItemId = toolItemId,
        toolCallId = draft.toolCallId,
        toolName = draft.toolName,
        argumentsJson = draft.argumentsJson,
        domain = draft.domain,
        evidence = ev,
        fromToolCallRow = fromToolCallRow,
        incomingIsHistorical = incomingIsHistorical,
    )
    if (merged.conflict) {
        draft.computedAmbiguous = true
        if (clearArgsOnConflict) draft.argumentsJson = null
    } else {
        draft.toolCallId = merged.toolCallId
        draft.toolName = merged.toolName
        draft.argumentsJson = merged.argumentsJson
        draft.domain = merged.domain
    }
}

/**
 * Correlates an approval strictly against the latest preceding [ToolCallItem] within the
 * same turn, anchored at [approvalIndex]. Never searches after [approvalIndex], and marks
 * attribution ambiguous when multiple active tool calls precede the approval.
 */
fun correlatePrecedingToolCall(
    threadItems: List<ConversationItem>,
    approvalIndex: Int,
): ToolCallCorrelation {
    if (approvalIndex <= 0 || approvalIndex >= threadItems.size) return ToolCallCorrelation()
    val approvalTurnId = threadItems[approvalIndex].turnId
    val preceding = mutableListOf<ToolCallItem>()
    var turnBoundaryReached = false
    for (i in (approvalIndex - 1) downTo 0) {
        val item = threadItems[i]
        if (item is UserMessageItem && item.isTurnStart) {
            turnBoundaryReached = true
            break
        }
        if (!approvalTurnId.isNullOrEmpty()) {
            if (!item.turnId.isNullOrEmpty() && item.turnId != approvalTurnId) {
                turnBoundaryReached = true
                break
            }
            if (item is ToolCallItem && item.turnId == approvalTurnId) preceding += item
        } else if (item is ToolCallItem) {
            preceding += item
        }
    }
    if (preceding.isEmpty()) return ToolCallCorrelation(turnBoundaryReached = turnBoundaryReached)
    val latest = preceding.first()
    val activeCalls = preceding.filter(::isActiveToolCall)
    if (activeCalls.size > 1) return ToolCallCorrelation(ambiguous = true, turnBoundaryReached = turnBoundaryReached)
    if (!isActiveToolCall(latest)) {
        return ToolCallCorrelation(ambiguous = activeCalls.isNotEmpty(), turnBoundaryReached = turnBoundaryReached)
    }
    return ToolCallCorrelation(matched = latest, turnBoundaryReached = turnBoundaryReached)
}
