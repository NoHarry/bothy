package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus

private fun mergeTerminalStatus(
    current: ConfirmationStatus?,
    incoming: ConfirmationStatus?,
): ConfirmationStatus? {
    if (current != null && current != ConfirmationStatus.PENDING) return current
    if (incoming != null && incoming != ConfirmationStatus.PENDING) return incoming
    return null
}

/**
 * Canonical display and state status for an approval row, reconciled monotonically
 * against [ApprovalEvidence.terminalStatus].
 */
fun canonicalApprovalStatus(
    rowStatus: ConfirmationStatus,
    evidence: ApprovalEvidence?,
): ConfirmationStatus {
    val recorded = evidence?.terminalStatus
    return if (recorded != null && recorded != ConfirmationStatus.PENDING) recorded else rowStatus
}

/** Returns true when [toolCallId] is non-null and non-blank (non-blank IDs compare EXACTLY). */
fun hasToolCallId(toolCallId: String?): Boolean = !toolCallId.isNullOrBlank()

/** Returns true only when [argumentsJson] contains non-blank, non-null argument content (`"{}"` for zero-arg tools). */
fun hasValidApprovalArguments(argumentsJson: String?): Boolean {
    val trimmed = argumentsJson?.trim() ?: return false
    return trimmed.isNotEmpty() && trimmed != "null"
}

/**
 * Compares two non-empty argument payloads losslessly as JSON (preserving arbitrary-precision
 * decimal equality while ignoring whitespace and key order), falling back to trimmed equality.
 */
fun approvalArgumentsEqual(a: String, b: String): Boolean {
    val trimA = a.trim()
    val trimB = b.trim()
    if (trimA == trimB) return true
    val parsedA = tryParseLosslessJson(trimA) ?: return false
    val parsedB = tryParseLosslessJson(trimB) ?: return false
    return parsedA == parsedB
}

/** Returns true when [item] represents a terminal tool execution that can no longer await approval. */
fun isToolCallTerminal(item: ToolCallItem): Boolean {
    if (item.status == ToolCallStatus.DONE || item.status == ToolCallStatus.FAILED) return true
    if (item.status == ToolCallStatus.UNKNOWN) {
        val upper = item.rawStatus.trim().uppercase()
        return item.finishedAt != null || upper == "CANCELLED" || upper == "CANCELED"
    }
    return false
}

/** Returns true when [item] is an active (running or unfinished unknown) tool call. */
fun isActiveToolCall(item: ToolCallItem): Boolean =
    item.status == ToolCallStatus.RUNNING || (item.status == ToolCallStatus.UNKNOWN && !isToolCallTerminal(item))

/** Correlation outcome for an approval anchor's preceding transcript prefix. */
enum class ApprovalPrefixOutcome {
    NOT_IN_WINDOW,
    INCOMPLETE_PREFIX,
    COMPLETE_AMBIGUOUS,
    COMPLETE_MATCHED,
    COMPLETE_NEGATIVE,
}

/**
 * Classifies the transcript correlation outcome for an approval anchor, tracking confirmation
 * provenance ([anchorIsHistorical]) and correlated preceding tool provenance ([toolIsHistorical]) independently.
 */
fun classifyApprovalPrefixOutcome(
    hasVisibleAnchor: Boolean,
    anchorIsHistorical: Boolean,
    toolIsHistorical: Boolean = false,
    correlation: ToolCallCorrelation,
    hasOlder: Boolean,
): ApprovalPrefixOutcome {
    if (!hasVisibleAnchor) return ApprovalPrefixOutcome.NOT_IN_WINDOW
    val prefixComplete = !hasOlder || correlation.turnBoundaryReached
    if (anchorIsHistorical || !prefixComplete) return ApprovalPrefixOutcome.INCOMPLETE_PREFIX
    if (correlation.ambiguous) return ApprovalPrefixOutcome.COMPLETE_AMBIGUOUS
    if (correlation.matched != null) {
        return if (toolIsHistorical) ApprovalPrefixOutcome.INCOMPLETE_PREFIX else ApprovalPrefixOutcome.COMPLETE_MATCHED
    }
    return ApprovalPrefixOutcome.COMPLETE_NEGATIVE
}

/**
 * Immutable, connection-generation-scoped safety evidence for one approval identity (`pendingId`),
 * strictly separated from live actionability and reverse-RPC responder ownership.
 */
data class ApprovalEvidence(
    val pendingId: String,
    val threadId: String = "",
    val anchorItemId: Long? = null,
    val anchorIsLive: Boolean = false,
    val reverseItemId: Long? = null,
    val observedToolItemId: Long? = null,
    val observedToolCallId: String = "",
    val observedToolName: String = "",
    val observedArguments: String? = null,
    val observedToolFromLive: Boolean = false,
    val toolObservationRevoked: Boolean = false,
    val staleTranscriptBlocked: Boolean = false,
    val reverseBoundToolItemId: Long? = null,
    val reverseBoundToolCallId: String? = null,
    val reverseContextInvalidated: Boolean = false,
    val observedDescription: String? = null,
    val observedDomain: String = "",
    val observedRiskLevel: String? = null,
    val ambiguous: Boolean = false,
    val suspended: Boolean = false,
    val terminal: Boolean = false,
    val terminalStatus: ConfirmationStatus? = null,
) {
    /** Effective authoritative live anchor ID, or null if none is established in this generation. */
    val liveAnchorItemId: Long? get() = if (anchorIsLive) anchorItemId else null

    /** Authoritative anchor identity prioritizing live anchors over reverse item IDs over historical anchors. */
    val authoritativeAnchorItemId: Long? get() = liveAnchorItemId ?: reverseItemId ?: anchorItemId

    val hasObservedContext: Boolean
        get() = !toolObservationRevoked && (
            hasToolCallId(observedToolCallId) ||
                observedToolName.trim().isNotEmpty() ||
                hasValidApprovalArguments(observedArguments)
            )

    val hasObservedToolIdentity: Boolean
        get() = !toolObservationRevoked && (hasToolCallId(observedToolCallId) || observedToolItemId != null)

    val hasReverseCallBinding: Boolean
        get() = hasToolCallId(reverseBoundToolCallId) || reverseBoundToolItemId != null

    /**
     * Atomically replaces correlated tool identity and arguments as one coherent unit
     * so prior arguments can never leak across tool changes.
     */
    fun withObservedTool(
        toolItemId: Long? = null,
        toolCallId: String,
        toolName: String,
        argumentsJson: String?,
        fromLive: Boolean = false,
    ): ApprovalEvidence = copy(
        observedToolItemId = toolItemId,
        observedToolCallId = toolCallId,
        observedToolName = toolName,
        observedArguments = if (hasValidApprovalArguments(argumentsJson)) argumentsJson else null,
        observedToolFromLive = fromLive,
        toolObservationRevoked = false,
    )

    /** Revokes observed tool attribution and invalidates bound reverse-RPC tool context. */
    fun revokeObservedTool(staleTranscriptBlocked: Boolean? = null): ApprovalEvidence = copy(
        observedToolItemId = null,
        observedToolCallId = "",
        observedToolName = "",
        observedArguments = null,
        observedToolFromLive = false,
        toolObservationRevoked = true,
        reverseContextInvalidated = true,
        staleTranscriptBlocked = if (terminal) false else (staleTranscriptBlocked ?: this.staleTranscriptBlocked),
    )

    /** Monotonically transitions evidence into a terminal state. */
    fun markTerminal(
        threadId: String? = null,
        anchorItemId: Long? = null,
        status: ConfirmationStatus? = null,
    ): ApprovalEvidence {
        val nextStatus = mergeTerminalStatus(this.terminalStatus, status)
        return copy(
            threadId = threadId?.takeIf { it.isNotEmpty() } ?: this.threadId,
            anchorItemId = anchorItemId ?: this.anchorItemId,
            terminal = true,
            terminalStatus = nextStatus,
            suspended = false,
            ambiguous = false,
            staleTranscriptBlocked = false,
        )
    }
}

/**
 * Unified pending tool approval reconciled from reverse RPC `approval/request` and/or
 * pending transcript `ApprovalItem` rows.
 */
data class PendingApproval(
    val pendingId: String,
    val threadId: String,
    val itemId: Long,
    val mode: ConfirmationMode,
    val domain: String = "",
    val toolCallId: String = "",
    val toolName: String = "",
    val argumentsJson: String? = null,
    val alwaysAsk: Boolean = false,
    val fromReverseRpc: Boolean = false,
    val contextAmbiguous: Boolean = false,
) {
    /** True when unambiguous tool identity AND explicit arguments (e.g. `"{}"`) are known. */
    val hasEssentialContext: Boolean
        get() = !contextAmbiguous &&
            toolName.trim().isNotEmpty() &&
            hasValidApprovalArguments(argumentsJson)
}

/** Preceding [ToolCallItem] correlation result for an anchored transcript approval row. */
data class ToolCallCorrelation(
    val matched: ToolCallItem? = null,
    val ambiguous: Boolean = false,
    val turnBoundaryReached: Boolean = false,
)

/**
 * Returns true when [matched] is compatible with a reverse-RPC request's previously bound
 * tool call identity in [evidence].
 */
fun isToolCallCompatibleWithReverseBinding(
    matched: ToolCallItem,
    evidence: ApprovalEvidence?,
): Boolean {
    if (evidence == null) return true
    if (evidence.reverseContextInvalidated) return false
    if (hasToolCallId(evidence.reverseBoundToolCallId)) {
        return hasToolCallId(matched.toolCallId) && matched.toolCallId == evidence.reverseBoundToolCallId
    }
    if (evidence.reverseBoundToolItemId != null) return matched.id == evidence.reverseBoundToolItemId
    return true
}

/**
 * Returns true ONLY when same-call identity between an incoming transcript tool row and
 * retained [evidence] is positively established by exact non-blank `toolCallId` match OR
 * exact same `toolItemId` with no conflicting callId or toolName.
 */
fun isSameToolCallIdentity(
    incomingToolItemId: Long?,
    incomingToolCallId: String,
    incomingToolName: String,
    evidence: ApprovalEvidence?,
): Boolean {
    if (evidence == null || evidence.toolObservationRevoked) return false
    val incomingTool = incomingToolName.trim()
    val obsTool = evidence.observedToolName.trim()
    if (obsTool.isNotEmpty() && incomingTool.isNotEmpty() && incomingTool != obsTool) return false
    val hasIncomingCallId = hasToolCallId(incomingToolCallId)
    val hasObsCallId = hasToolCallId(evidence.observedToolCallId)
    if (hasIncomingCallId && hasObsCallId) return incomingToolCallId == evidence.observedToolCallId
    if (hasObsCallId && !hasIncomingCallId) return false
    return incomingToolItemId != null &&
        evidence.observedToolItemId != null &&
        incomingToolItemId == evidence.observedToolItemId
}

/** Returns true when [evidence] currently tracks a tool call matching [toolItemId] or exact [toolCallId]. */
fun evidenceTracksToolItem(
    evidence: ApprovalEvidence?,
    toolItemId: Long? = null,
    toolCallId: String? = null,
): Boolean {
    if (evidence == null || evidence.terminal) return false
    val matchesObserved = !evidence.toolObservationRevoked && (
        (toolItemId != null && evidence.observedToolItemId == toolItemId) ||
            (hasToolCallId(toolCallId) &&
                hasToolCallId(evidence.observedToolCallId) &&
                toolCallId == evidence.observedToolCallId)
        )
    if (matchesObserved) return true
    return !evidence.reverseContextInvalidated && (
        (toolItemId != null && evidence.reverseBoundToolItemId == toolItemId) ||
            (hasToolCallId(toolCallId) &&
                hasToolCallId(evidence.reverseBoundToolCallId) &&
                toolCallId == evidence.reverseBoundToolCallId)
        )
}

/** Returns true when [tool] matches a tracked tool in [evidence] AND contradicts [evidence]. */
fun doesToolCallContradictEvidence(tool: ToolCallItem, evidence: ApprovalEvidence?): Boolean {
    if (evidence == null || evidence.terminal) return false
    if (!evidenceTracksToolItem(evidence, toolItemId = tool.id, toolCallId = tool.toolCallId)) return false
    if (isToolCallTerminal(tool)) return true
    if (contradictsObservedTool(tool, evidence)) return true
    val revCallId = evidence.reverseBoundToolCallId
    if (!evidence.reverseContextInvalidated && hasToolCallId(revCallId)) {
        if (!hasToolCallId(tool.toolCallId) || tool.toolCallId != revCallId) return true
    }
    return false
}

private fun contradictsObservedTool(tool: ToolCallItem, evidence: ApprovalEvidence): Boolean {
    if (evidence.toolObservationRevoked) return false
    val obsHasCallId = hasToolCallId(evidence.observedToolCallId)
    if (obsHasCallId && (!hasToolCallId(tool.toolCallId) || tool.toolCallId != evidence.observedToolCallId)) {
        return true
    }
    val obsTool = evidence.observedToolName.trim()
    val incomingTool = tool.toolName.trim()
    if (obsTool.isNotEmpty() && incomingTool.isNotEmpty() && incomingTool != obsTool) return true
    val obsArgs = evidence.observedArguments
    val incomingArgs = tool.argumentsJson
    return hasValidApprovalArguments(obsArgs) &&
        hasValidApprovalArguments(incomingArgs) &&
        !approvalArgumentsEqual(incomingArgs!!, obsArgs!!)
}

/**
 * Returns true when the currently tracked observed/bound tool in [evidence] is explicitly
 * contradicted in [threadItems] independently of `hasOlder` or prefix completeness.
 */
fun isObservedToolContradictedInTranscript(
    threadItems: List<ConversationItem>?,
    approvalIndex: Int,
    evidence: ApprovalEvidence?,
    historicalItemIds: Set<Long> = emptySet(),
): Boolean {
    if (threadItems == null || evidence == null || evidence.terminal) return false
    for (i in threadItems.indices) {
        val row = threadItems[i] as? ToolCallItem ?: continue
        if (!evidenceTracksToolItem(evidence, toolItemId = row.id, toolCallId = row.toolCallId)) continue
        if (isToolCallTerminal(row)) return true
        if (approvalIndex >= 0 && i > approvalIndex) return true
        if (approvalIndex < 0 && row.id !in historicalItemIds && doesToolCallContradictEvidence(row, evidence)) {
            return true
        }
    }
    return false
}
