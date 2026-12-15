import '../protocol/models.dart';
import 'approval_evidence.dart';

export 'approval_evidence.dart';
export 'approval_json.dart' show formatLosslessJson, tryParseLosslessJson;

/// Chooses the authoritative anchor index for [pendingId] in [threadItems].
///
/// Prioritizes live rows (non-historical, and matching [liveAnchorItemId] first)
/// over historical rows. When [liveAnchorItemId] is known and off-window, never
/// falls back to a historical duplicate row (returns `-1`). When no live anchor
/// exists and an explicit nonzero [reverseItemId] is recorded, historical rows
/// with `item.id != reverseItemId` are never adopted.
int findApprovalAnchorIndex(
  List<ConversationItem>? threadItems,
  String pendingId, {
  Set<int> historicalItemIds = const <int>{},
  int? liveAnchorItemId,
  int? reverseItemId,
}) {
  if (threadItems == null) return -1;

  bool isLiveRow(ConversationItem i) => !historicalItemIds.contains(i.id);

  // 1. Authoritative durable live anchor ID FIRST.
  if (liveAnchorItemId != null && liveAnchorItemId > 0) {
    final durableLiveById = threadItems.lastIndexWhere(
      (ConversationItem i) =>
          i is ApprovalItem &&
          i.pendingId == pendingId &&
          i.status == ConfirmationStatus.pending &&
          i.id == liveAnchorItemId,
    );
    if (durableLiveById >= 0) return durableLiveById;
  }

  // 2. Non-historical durable pending row (id > 0).
  final liveDurablePending = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending &&
        i.id > 0 &&
        isLiveRow(i),
  );
  if (liveDurablePending >= 0) return liveDurablePending;

  // 3. Authoritative live anchor ID (ephemeral or preserved live anchor).
  if (liveAnchorItemId != null) {
    final liveById = threadItems.lastIndexWhere(
      (ConversationItem i) =>
          i is ApprovalItem &&
          i.pendingId == pendingId &&
          i.status == ConfirmationStatus.pending &&
          i.id == liveAnchorItemId,
    );
    if (liveById >= 0) return liveById;
  }

  // 4. Non-historical ephemeral pending row (id <= 0).
  final livePending = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending &&
        isLiveRow(i),
  );
  if (livePending >= 0) return livePending;

  // 5. Known live anchor exists (currently off-window): never adopt a historical duplicate.
  if (liveAnchorItemId != null) return -1;

  // 5.5. Explicit nonzero reverseItemId constrains historical correlation:
  //      only a matching itemId may correlate; different historical rows never match.
  if (reverseItemId != null && reverseItemId != 0) {
    final revPending = threadItems.lastIndexWhere(
      (ConversationItem i) =>
          i is ApprovalItem &&
          i.pendingId == pendingId &&
          i.status == ConfirmationStatus.pending &&
          i.id == reverseItemId,
    );
    if (revPending >= 0) return revPending;
    return -1;
  }

  // 6. Fallback when no live anchor or explicit reverseItemId exists: historical rows.
  final durablePendingIndex = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending &&
        i.id > 0,
  );
  if (durablePendingIndex >= 0) return durablePendingIndex;
  final pendingIndex = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending,
  );
  if (pendingIndex >= 0) return pendingIndex;
  return threadItems.lastIndexWhere(
    (ConversationItem i) => i is ApprovalItem && i.pendingId == pendingId,
  );
}

/// Reconciles an incoming approval's tool identity & arguments against retained
/// [evidence], merging missing fields ONLY when same-call identity is positively
/// established and tool name / lossless JSON arguments are mutually compatible.
///
/// When [fromToolCallRow] is true (incoming data comes from a transcript
/// `ToolCallItem` row rather than a wire reverse-RPC request without a call-ID
/// field), argument inheritance from prior evidence is permitted ONLY when
/// [isSameToolCallIdentity] holds (exact non-blank `toolCallId` match OR exact
/// same `toolItemId` with no conflicting callId or toolName).
///
/// When [incomingIsHistorical] is true against retained live evidence
/// (`evidence.observedToolFromLive == true`), any tool identity disagreement
/// (including a different tool item without an exact matching call ID) latches
/// `conflict = true` so historical rows can never populate a different live
/// tool's missing arguments or overwrite live attribution.
({
  String toolCallId,
  String toolName,
  String? argumentsJson,
  String domain,
  bool conflict,
}) reconcileApprovalWithEvidence({
  int? toolItemId,
  required String toolCallId,
  required String toolName,
  required String? argumentsJson,
  required String domain,
  required ApprovalEvidence? evidence,
  bool fromToolCallRow = false,
  bool incomingIsHistorical = false,
}) {
  if (evidence == null) {
    return (
      toolCallId: toolCallId,
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: domain,
      conflict: false,
    );
  }
  var nextCallId = toolCallId;
  var nextTool = toolName;
  var nextArgs = argumentsJson;
  final nextDomain = domain.trim().isNotEmpty
      ? domain
      : (evidence.observedDomain.trim().isNotEmpty
          ? evidence.observedDomain
          : domain);
  if (evidence.toolObservationRevoked) {
    return (
      toolCallId: nextCallId,
      toolName: nextTool,
      argumentsJson: nextArgs,
      domain: nextDomain,
      conflict: false,
    );
  }
  var conflict = false;

  final hasIncomingCallId = hasToolCallId(nextCallId);
  final hasObsCallId = hasToolCallId(evidence.observedToolCallId);
  final revTool = nextTool.trim();
  final obsTool = evidence.observedToolName.trim();
  final revHasArgs = hasValidApprovalArguments(nextArgs);
  final obsHasArgs = hasValidApprovalArguments(evidence.observedArguments);

  // Compare non-blank toolCallIds EXACTLY (no `.trim()` aliasing).
  if (hasObsCallId &&
      hasIncomingCallId &&
      nextCallId != evidence.observedToolCallId) {
    conflict = true;
  }
  if (obsTool.isNotEmpty && revTool.isNotEmpty && revTool != obsTool) {
    conflict = true;
  }
  if (obsHasArgs &&
      revHasArgs &&
      !approvalArgumentsEqual(nextArgs!, evidence.observedArguments!)) {
    conflict = true;
  }

  final sameCallIdentity = isSameToolCallIdentity(
    incomingToolItemId: toolItemId,
    incomingToolCallId: nextCallId,
    incomingToolName: nextTool,
    evidence: evidence,
  );

  // A historical transcript tool row cannot populate a different live tool's
  // missing arguments or silently replace retained live identity.
  if (fromToolCallRow &&
      incomingIsHistorical &&
      evidence.observedToolFromLive &&
      evidence.hasObservedToolIdentity &&
      !sameCallIdentity) {
    conflict = true;
  }

  // Permit inheriting missing fields from prior evidence onto a transcript
  // tool row ONLY when same-call identity is positively established.
  final canInherit = !fromToolCallRow || sameCallIdentity;

  if (!conflict && canInherit) {
    if (!hasIncomingCallId && hasObsCallId) {
      nextCallId = evidence.observedToolCallId;
    }
    if (revTool.isEmpty && obsTool.isNotEmpty) {
      nextTool = evidence.observedToolName;
    }
    if (!revHasArgs && obsHasArgs) {
      nextArgs = evidence.observedArguments;
    }
  }
  return (
    toolCallId: nextCallId,
    toolName: nextTool,
    argumentsJson: nextArgs,
    domain: nextDomain,
    conflict: conflict,
  );
}

/// Pure, single-source approval context resolver shared by `BothyState`,
/// `BothyStore.decideApproval()`, and `ApprovalSheet`.
///
/// Enforces:
/// - Authoritative live anchor precedence over historical duplicates and
///   explicit `reverseItemId` isolation.
/// - Positive same-call identity (`toolCallId` or exact `toolItemId`) before
///   any transcript tool row may inherit prior evidence arguments.
/// - Independent contradiction revocation (terminal status or `toolIndex >
///   approvalIndex`) regardless of `hasOlder` / prefix completeness.
/// - Independent confirmation provenance AND preceding tool provenance
///   (`anchorIsHistorical || toolIsHistorical`).
/// - Recovery of invalidated reverse ambiguity ONLY on a complete,
///   unambiguous, genuinely live refresh supplying its own valid arguments.
PendingApproval resolveApprovalContext({
  required String pendingId,
  required String threadId,
  required int itemId,
  required String domain,
  required ConfirmationMode mode,
  required bool alwaysAsk,
  required bool fromReverseRpc,
  String reverseToolName = '',
  String? reverseArgumentsJson,
  List<ConversationItem>? threadItems,
  Set<int> historicalItemIds = const <int>{},
  int? explicitApprovalIndex,
  bool priorContextAmbiguous = false,
  ApprovalEvidence? priorEvidence,
  bool hasOlder = false,
}) {
  final priorAmbiguous =
      priorContextAmbiguous || (priorEvidence?.ambiguous ?? false);
  final approvalIndex = explicitApprovalIndex ??
      findApprovalAnchorIndex(
        threadItems,
        pendingId,
        historicalItemIds: historicalItemIds,
        liveAnchorItemId: priorEvidence?.liveAnchorItemId,
        reverseItemId: priorEvidence?.reverseItemId,
      );
  final hasVisibleAnchor = threadItems != null &&
      approvalIndex >= 0 &&
      approvalIndex < threadItems.length;
  final anchorIsHistorical = hasVisibleAnchor &&
      historicalItemIds.contains(threadItems[approvalIndex].id);
  final effectiveItemId = hasVisibleAnchor
      ? threadItems[approvalIndex].id
      : (priorEvidence?.authoritativeAnchorItemId ?? itemId);

  final observedToolContradicted = isObservedToolContradictedInTranscript(
    threadItems: threadItems,
    approvalIndex: hasVisibleAnchor ? approvalIndex : -1,
    evidence: priorEvidence,
    historicalItemIds: historicalItemIds,
  );
  final effectiveEvidence = (observedToolContradicted && priorEvidence != null)
      ? priorEvidence.revokeObservedTool()
      : priorEvidence;
  final canCorrelateVisibleAnchor =
      hasVisibleAnchor && effectiveEvidence?.staleTranscriptBlocked != true;

  if (!fromReverseRpc) {
    final correlation = canCorrelateVisibleAnchor
        ? correlatePrecedingToolCall(threadItems, approvalIndex: approvalIndex)
        : const ToolCallCorrelation();
    final toolIsHistorical = correlation.matched != null &&
        historicalItemIds.contains(correlation.matched!.id);
    final attributionIsHistorical = anchorIsHistorical || toolIsHistorical;
    final outcome = classifyApprovalPrefixOutcome(
      hasVisibleAnchor: canCorrelateVisibleAnchor,
      anchorIsHistorical: anchorIsHistorical,
      toolIsHistorical: toolIsHistorical,
      correlation: correlation,
      hasOlder: hasOlder,
    );
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    var toolCallId = correlation.matched?.toolCallId ?? '';
    var toolName = correlation.matched?.toolName ?? '';
    var argumentsJson = correlation.matched?.argumentsJson;
    var effectiveDomain = domain;
    var computedAmbiguous = correlation.ambiguous;

    if (attributionIsHistorical &&
        effectiveEvidence?.toolObservationRevoked == true) {
      // Historical attribution cannot resurrect revoked tool context.
      toolCallId = '';
      toolName = '';
      argumentsJson = null;
    } else {
      final shouldReconcileWithEvidence = effectiveEvidence != null &&
          outcome != ApprovalPrefixOutcome.completeNegative &&
          (!prefixComplete ||
              (attributionIsHistorical &&
                  effectiveEvidence.observedToolFromLive));
      if (!computedAmbiguous && shouldReconcileWithEvidence) {
        if (correlation.matched != null) {
          final merged = reconcileApprovalWithEvidence(
            toolItemId: correlation.matched!.id,
            toolCallId: toolCallId,
            toolName: toolName,
            argumentsJson: argumentsJson,
            domain: effectiveDomain,
            evidence: effectiveEvidence,
            fromToolCallRow: true,
            incomingIsHistorical: attributionIsHistorical,
          );
          computedAmbiguous = merged.conflict;
          toolCallId = merged.toolCallId;
          toolName = merged.toolName;
          argumentsJson = merged.argumentsJson;
          effectiveDomain = merged.domain;
        } else if (!priorAmbiguous && effectiveEvidence.hasObservedContext) {
          toolCallId = effectiveEvidence.observedToolCallId;
          toolName = effectiveEvidence.observedToolName;
          argumentsJson = effectiveEvidence.observedArguments;
          if (effectiveDomain.trim().isEmpty &&
              effectiveEvidence.observedDomain.trim().isNotEmpty) {
            effectiveDomain = effectiveEvidence.observedDomain;
          }
        }
      }
    }

    final canClearPrior = outcome == ApprovalPrefixOutcome.completeMatched &&
        !computedAmbiguous;
    final contextAmbiguous =
        computedAmbiguous || (priorAmbiguous && !canClearPrior);
    return PendingApproval(
      pendingId: pendingId,
      threadId: threadId,
      itemId: effectiveItemId,
      domain: effectiveDomain,
      mode: mode,
      toolCallId: contextAmbiguous ? '' : toolCallId,
      toolName: contextAmbiguous ? '' : toolName,
      argumentsJson: contextAmbiguous ? null : argumentsJson,
      alwaysAsk: alwaysAsk,
      fromReverseRpc: false,
      contextAmbiguous: contextAmbiguous,
    );
  }

  final reverseAlreadyInvalidated =
      effectiveEvidence?.reverseContextInvalidated == true;
  var toolCallId = '';
  var toolName = reverseAlreadyInvalidated ? '' : reverseToolName;
  var argumentsJson = reverseAlreadyInvalidated ? null : reverseArgumentsJson;
  var effectiveDomain = domain;
  var computedAmbiguous = false;
  var canClearPrior = false;

  void adoptRetainedEvidenceOnly() {
    if (effectiveEvidence != null &&
        !priorAmbiguous &&
        effectiveEvidence.hasObservedContext) {
      toolCallId = effectiveEvidence.observedToolCallId;
      toolName = effectiveEvidence.observedToolName;
      argumentsJson = effectiveEvidence.observedArguments;
      if (effectiveDomain.trim().isEmpty &&
          effectiveEvidence.observedDomain.trim().isNotEmpty) {
        effectiveDomain = effectiveEvidence.observedDomain;
      }
    } else {
      toolCallId = '';
      toolName = '';
      argumentsJson = null;
    }
  }

  void applyEvidenceMerge({
    int? toolItemId,
    required bool fromToolCallRow,
    bool incomingIsHistorical = false,
    bool clearArgsOnConflict = false,
  }) {
    if (effectiveEvidence == null) return;
    final merged = reconcileApprovalWithEvidence(
      toolItemId: toolItemId,
      toolCallId: toolCallId,
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: effectiveDomain,
      evidence: effectiveEvidence,
      fromToolCallRow: fromToolCallRow,
      incomingIsHistorical: incomingIsHistorical,
    );
    if (merged.conflict) {
      computedAmbiguous = true;
      if (clearArgsOnConflict) argumentsJson = null;
    } else {
      toolCallId = merged.toolCallId;
      toolName = merged.toolName;
      argumentsJson = merged.argumentsJson;
      effectiveDomain = merged.domain;
    }
  }

  if (canCorrelateVisibleAnchor) {
    final correlation = correlatePrecedingToolCall(
      threadItems,
      approvalIndex: approvalIndex,
    );
    final toolIsHistorical = correlation.matched != null &&
        historicalItemIds.contains(correlation.matched!.id);
    final attributionIsHistorical = anchorIsHistorical || toolIsHistorical;
    final outcome = classifyApprovalPrefixOutcome(
      hasVisibleAnchor: true,
      anchorIsHistorical: anchorIsHistorical,
      toolIsHistorical: toolIsHistorical,
      correlation: correlation,
      hasOlder: hasOlder,
    );
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    if (correlation.ambiguous) {
      computedAmbiguous = true;
    } else if (correlation.matched != null) {
      final matched = correlation.matched!;
      final reverseCompatibleWithMatched = !reverseAlreadyInvalidated &&
          isToolCallCompatibleWithReverseBinding(matched, effectiveEvidence);
      final shouldReconcileWithEvidence = effectiveEvidence != null &&
          (!prefixComplete ||
              (attributionIsHistorical &&
                  effectiveEvidence.observedToolFromLive));

      if (attributionIsHistorical &&
          effectiveEvidence?.toolObservationRevoked == true) {
        if (reverseAlreadyInvalidated) {
          toolCallId = '';
          toolName = '';
          argumentsJson = null;
        }
      } else if (!reverseCompatibleWithMatched) {
        // Earlier reverse request was bound to a different call (or invalidated):
        // NEVER mix stale reverse arguments with the correlated tool call.
        toolCallId = matched.toolCallId;
        toolName = matched.toolName;
        argumentsJson = matched.argumentsJson;
        if (attributionIsHistorical) {
          if (effectiveEvidence != null &&
              effectiveEvidence.observedToolFromLive) {
            applyEvidenceMerge(
              toolItemId: matched.id,
              fromToolCallRow: true,
              incomingIsHistorical: true,
              clearArgsOnConflict: true,
            );
          } else if (!reverseAlreadyInvalidated) {
            computedAmbiguous = true;
            argumentsJson = null;
          }
        } else if (shouldReconcileWithEvidence) {
          applyEvidenceMerge(
            toolItemId: matched.id,
            fromToolCallRow: true,
            incomingIsHistorical: false,
            clearArgsOnConflict: true,
          );
        }
        // Complete, unambiguous, genuinely live refresh supplying its own valid
        // arguments may clear prior ambiguity while keeping invalidated reverse
        // arguments permanently excluded.
        if (!computedAmbiguous &&
            outcome == ApprovalPrefixOutcome.completeMatched &&
            toolName.trim().isNotEmpty &&
            hasValidApprovalArguments(argumentsJson)) {
          canClearPrior = true;
        }
      } else {
        toolCallId = matched.toolCallId;
        final revTool = toolName.trim();
        final matchedTool = matched.toolName.trim();
        final revHasArgs = hasValidApprovalArguments(argumentsJson);
        final matchedHasArgs = hasValidApprovalArguments(matched.argumentsJson);

        if (revTool.isEmpty) {
          toolName = matched.toolName;
          if (!revHasArgs) {
            argumentsJson = matched.argumentsJson;
          } else if (matchedHasArgs &&
              !approvalArgumentsEqual(argumentsJson!, matched.argumentsJson!)) {
            computedAmbiguous = true;
          }
        } else if (matchedTool.isNotEmpty && matchedTool != revTool) {
          computedAmbiguous = true;
        } else if (!revHasArgs) {
          argumentsJson = matched.argumentsJson;
        } else if (matchedHasArgs &&
            !approvalArgumentsEqual(argumentsJson!, matched.argumentsJson!)) {
          computedAmbiguous = true;
        }
        if (!computedAmbiguous && shouldReconcileWithEvidence) {
          applyEvidenceMerge(
            toolItemId: matched.id,
            fromToolCallRow: true,
            incomingIsHistorical: attributionIsHistorical,
            clearArgsOnConflict: attributionIsHistorical,
          );
        }
        if (!computedAmbiguous &&
            outcome == ApprovalPrefixOutcome.completeMatched) {
          canClearPrior = true;
        }
      }
    } else if (outcome == ApprovalPrefixOutcome.completeNegative) {
      // Authoritative live prefix proves no valid preceding running tool exists:
      // NEVER restore invalidated prior observedTool; discard bound reverse args.
      if (reverseAlreadyInvalidated ||
          effectiveEvidence?.hasReverseCallBinding == true) {
        toolCallId = '';
        toolName = '';
        argumentsJson = null;
      }
    } else if (reverseAlreadyInvalidated) {
      adoptRetainedEvidenceOnly();
    } else {
      applyEvidenceMerge(fromToolCallRow: false);
    }
  } else if (reverseAlreadyInvalidated) {
    adoptRetainedEvidenceOnly();
  } else {
    applyEvidenceMerge(fromToolCallRow: false);
  }

  final contextAmbiguous =
      computedAmbiguous || (priorAmbiguous && !canClearPrior);

  return PendingApproval(
    pendingId: pendingId,
    threadId: threadId,
    itemId: effectiveItemId,
    domain: effectiveDomain,
    mode: mode,
    toolCallId: toolCallId,
    toolName: toolName,
    argumentsJson: argumentsJson,
    alwaysAsk: alwaysAsk,
    fromReverseRpc: true,
    contextAmbiguous: contextAmbiguous,
  );
}

/// Correlates an approval strictly against the latest preceding [ToolCallItem]
/// within the same turn, anchored at [approvalIndex] (matching SDK `StatePublisher.toolCallFor`).
///
/// Never searches after [approvalIndex], never searches without an approval row anchor,
/// and marks attribution ambiguous when multiple active tool calls precede the approval.
ToolCallCorrelation correlatePrecedingToolCall(
  List<ConversationItem> threadItems, {
  required int approvalIndex,
}) {
  if (approvalIndex <= 0 || approvalIndex >= threadItems.length) {
    return const ToolCallCorrelation();
  }
  final anchor = threadItems[approvalIndex];
  final approvalTurnId = anchor.turnId;
  final preceding = <ToolCallItem>[];
  var turnBoundaryReached = false;

  for (var i = approvalIndex - 1; i >= 0; i--) {
    final item = threadItems[i];
    if (item is UserMessageItem && item.isTurnStart) {
      turnBoundaryReached = true;
      break;
    }
    if (approvalTurnId != null && approvalTurnId.isNotEmpty) {
      if (item.turnId != null &&
          item.turnId!.isNotEmpty &&
          item.turnId != approvalTurnId) {
        turnBoundaryReached = true;
        break;
      }
      if (item is ToolCallItem && item.turnId == approvalTurnId) {
        preceding.add(item);
      }
    } else if (item is ToolCallItem) {
      preceding.add(item);
    }
  }
  if (preceding.isEmpty) {
    return ToolCallCorrelation(turnBoundaryReached: turnBoundaryReached);
  }

  final latest = preceding.first;
  final activeCalls = preceding.where(isActiveToolCall).toList();
  if (activeCalls.length > 1) {
    return ToolCallCorrelation(
      ambiguous: true,
      turnBoundaryReached: turnBoundaryReached,
    );
  }
  if (!isActiveToolCall(latest)) {
    return ToolCallCorrelation(
      ambiguous: activeCalls.isNotEmpty,
      turnBoundaryReached: turnBoundaryReached,
    );
  }
  return ToolCallCorrelation(
    matched: latest,
    turnBoundaryReached: turnBoundaryReached,
  );
}
