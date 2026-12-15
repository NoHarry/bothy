import '../protocol/interaction_models.dart';
import '../protocol/models.dart';
import 'approval_contradictions.dart';
import 'bothy_state.dart';

export 'approval_contradictions.dart' show revokeTrackedToolInEvidence;

/// Computes the next authoritative live anchor ID for a freshly confirmed live
/// row [liveRowId], preserving an already-established durable live anchor
/// (`id > 0`) against an older/ephemeral (`id <= 0`) row.
int nextLiveAnchorId(ApprovalEvidence? prev, int liveRowId) {
  final keepDurableLive = prev?.anchorIsLive == true &&
      prev?.anchorItemId != null &&
      prev!.anchorItemId! > 0 &&
      liveRowId <= 0;
  return keepDurableLive ? prev.anchorItemId! : liveRowId;
}

/// Normalizes an [ApprovalItem] to its single canonical status reconciled
/// monotonically against [ApprovalEvidence.terminalStatus] (never letting an
/// older conflicting historical terminal row or stale `PENDING` update override
/// an already-recorded concrete resolution status, and never fabricating status
/// when absent).
ApprovalItem applyTerminalStatusToApprovalItem(
  ApprovalItem item,
  Map<String, ApprovalEvidence> evidence,
) {
  if (item.pendingId.isEmpty) {
    return item;
  }
  final effectiveStatus =
      canonicalApprovalStatus(item.status, evidence[item.pendingId]);
  if (effectiveStatus == item.status) {
    return item;
  }
  return ApprovalItem(
    id: item.id,
    pendingId: item.pendingId,
    domain: item.domain,
    mode: item.mode,
    status: effectiveStatus,
    createdAt: item.createdAt,
    resolvedAt: item.resolvedAt,
    alwaysAsk: item.alwaysAsk,
    turnId: item.turnId,
    at: item.at,
  );
}

/// Applies known concrete [ApprovalEvidence.terminalStatus] values across all
/// [ApprovalItem] rows in [rows], returning [rows] unchanged if nothing updated.
List<ConversationItem> normalizeTerminalApprovalRows(
  List<ConversationItem> rows,
  Map<String, ApprovalEvidence> evidence,
) {
  var changed = false;
  final next = <ConversationItem>[];
  for (final item in rows) {
    if (item is ApprovalItem) {
      final updated = applyTerminalStatusToApprovalItem(item, evidence);
      if (!identical(updated, item)) changed = true;
      next.add(updated);
    } else {
      next.add(item);
    }
  }
  return changed ? next : rows;
}

/// Synchronizes connection-generation-scoped [BothyState.approvalEvidence] from
/// current transcript rows and resolved pending approvals without pruning
/// unfocused or off-window safety evidence, without letting historical rows
/// replace a live anchor, without mixing tool identity with prior arguments,
/// without unsuspending, and without ever reverting monotonic terminal evidence.
BothyState syncApprovalEvidenceForState(BothyState state) {
  final nextEvidence =
      Map<String, ApprovalEvidence>.from(state.approvalEvidence);

  void markTerminalRow(String threadId, ApprovalItem item) {
    if (item.pendingId.isEmpty) return;
    final prev = nextEvidence[item.pendingId];
    nextEvidence[item.pendingId] =
        (prev ?? ApprovalEvidence(pendingId: item.pendingId)).markTerminal(
      threadId: threadId,
      anchorItemId: item.id,
      status: item.status,
    );
  }

  for (final item in state.items) {
    if (item is ApprovalItem && item.status != ConfirmationStatus.pending) {
      markTerminalRow(state.activeThreadId, item);
    }
  }
  for (final entry in state.followedThreads.entries) {
    for (final item in entry.value) {
      if (item is ApprovalItem && item.status != ConfirmationStatus.pending) {
        markTerminalRow(entry.key, item);
      }
    }
  }

  for (final approval in state.pendingApprovals) {
    final id = approval.pendingId;
    if (id.isEmpty) continue;
    final prev = nextEvidence[id];
    if (prev != null && prev.terminal) continue;

    final effectiveThreadId = approval.threadId.isNotEmpty
        ? approval.threadId
        : (prev != null && prev.threadId.isNotEmpty
            ? prev.threadId
            : state.activeThreadId);
    final threadRows =
        (effectiveThreadId.isEmpty || effectiveThreadId == state.activeThreadId)
            ? state.items
            : state.followedThreads[effectiveThreadId];
    final histIds = state.historicalItemIdsForThread(effectiveThreadId);
    final visibleIdx = findApprovalAnchorIndex(
      threadRows,
      id,
      historicalItemIds: histIds,
      liveAnchorItemId: prev?.liveAnchorItemId,
      reverseItemId: prev?.reverseItemId,
    );

    final int? nextAnchorId;
    final bool nextAnchorIsLive;
    var isHistorical = false;
    if (threadRows != null && visibleIdx >= 0) {
      final visibleRow = threadRows[visibleIdx];
      isHistorical = histIds.contains(visibleRow.id);
      if (!isHistorical) {
        nextAnchorId = nextLiveAnchorId(prev, visibleRow.id);
        nextAnchorIsLive = true;
      } else {
        // Historical row NEVER replaces an existing live anchor or reverseItemId.
        nextAnchorId = prev?.liveAnchorItemId ??
            prev?.reverseItemId ??
            prev?.anchorItemId ??
            visibleRow.id;
        nextAnchorIsLive = prev?.anchorIsLive ?? false;
      }
    } else if (prev?.authoritativeAnchorItemId != null) {
      nextAnchorId = prev!.authoritativeAnchorItemId;
      nextAnchorIsLive = prev.anchorIsLive;
    } else {
      nextAnchorId = approval.itemId != 0 ? approval.itemId : null;
      nextAnchorIsLive = false;
    }

    final revReq = state.reverseApprovals[id];
    final nextReverseItemId = prev?.reverseItemId ??
        (revReq != null && revReq.itemId != 0 ? revReq.itemId : null);

    final canCorrelateVisible = threadRows != null &&
        visibleIdx >= 0 &&
        prev?.staleTranscriptBlocked != true;
    ToolCallCorrelation? corr;
    var toolIsHistorical = false;
    var outcome = ApprovalPrefixOutcome.notInWindow;
    if (canCorrelateVisible) {
      corr = correlatePrecedingToolCall(
        threadRows,
        approvalIndex: visibleIdx,
      );
      toolIsHistorical =
          corr.matched != null && histIds.contains(corr.matched!.id);
      outcome = classifyApprovalPrefixOutcome(
        hasVisibleAnchor: true,
        anchorIsHistorical: isHistorical,
        toolIsHistorical: toolIsHistorical,
        correlation: corr,
        hasOlder: state.threadHasOlder[effectiveThreadId] == true,
      );
    }
    final attributionIsHistorical = isHistorical || toolIsHistorical;
    final observedToolContradicted =
        (canCorrelateVisible || visibleIdx < 0) &&
            isObservedToolContradictedInTranscript(
              threadItems: threadRows,
              approvalIndex: canCorrelateVisible ? visibleIdx : -1,
              evidence: prev,
              historicalItemIds: histIds,
            );
    final basePrev = (observedToolContradicted && prev != null)
        ? prev.revokeObservedTool()
        : prev;

    var nextToolItemId = basePrev?.observedToolItemId;
    var nextToolCallId = basePrev?.observedToolCallId ?? '';
    var nextToolName = basePrev?.observedToolName ?? '';
    var nextArguments = basePrev?.observedArguments;
    var nextObservedFromLive = basePrev?.observedToolFromLive ?? false;
    var nextRevoked = basePrev?.toolObservationRevoked ?? false;
    var nextRevBoundItemId = basePrev?.reverseBoundToolItemId;
    var nextRevBoundCallId = basePrev?.reverseBoundToolCallId;
    var nextRevInvalidated = basePrev?.reverseContextInvalidated ?? false;
    final String nextDomain;

    if (outcome == ApprovalPrefixOutcome.completeNegative) {
      // Authoritative complete negative prefix proves NO valid preceding running
      // tool exists: explicitly revoke prior observedTool and invalidate any
      // bound reverse-RPC context.
      nextDomain = approval.domain.trim().isNotEmpty
          ? approval.domain
          : (basePrev?.observedDomain ?? '');
      if (basePrev?.hasReverseCallBinding == true) {
        nextRevInvalidated = true;
      }
      final hasIndependentCompleteReverse = approval.fromReverseRpc &&
          !nextRevInvalidated &&
          revReq != null &&
          revReq.toolName.trim().isNotEmpty &&
          hasValidApprovalArguments(revReq.argumentsJson);
      if (hasIndependentCompleteReverse) {
        nextToolItemId = null;
        nextToolCallId = '';
        nextToolName = revReq.toolName;
        nextArguments = revReq.argumentsJson;
        nextObservedFromLive = false;
        nextRevoked = false;
      } else {
        nextToolItemId = null;
        nextToolCallId = '';
        nextToolName = '';
        nextArguments = null;
        nextObservedFromLive = false;
        nextRevoked = true;
      }
    } else if (approval.contextAmbiguous) {
      nextDomain = (basePrev != null && basePrev.observedDomain.isNotEmpty)
          ? basePrev.observedDomain
          : approval.domain;
      if (corr?.matched != null &&
          !attributionIsHistorical &&
          basePrev?.hasReverseCallBinding == true &&
          !isToolCallCompatibleWithReverseBinding(corr!.matched!, basePrev)) {
        nextRevInvalidated = true;
      }
    } else {
      nextDomain = approval.domain.trim().isNotEmpty
          ? approval.domain
          : (basePrev?.observedDomain ?? '');
      final curHasArgs = hasValidApprovalArguments(approval.argumentsJson);

      if (corr?.matched != null && !attributionIsHistorical) {
        final matched = corr!.matched!;
        if (approval.fromReverseRpc && !nextRevInvalidated) {
          if (!isToolCallCompatibleWithReverseBinding(matched, basePrev)) {
            nextRevInvalidated = true;
          } else {
            if (!hasToolCallId(nextRevBoundCallId) &&
                hasToolCallId(matched.toolCallId)) {
              nextRevBoundCallId = matched.toolCallId;
            }
            nextRevBoundItemId ??= matched.id;
          }
        }

        final prevHadCallId = hasToolCallId(basePrev?.observedToolCallId);
        final curHasCallId = hasToolCallId(matched.toolCallId);
        final callIdChanged = prevHadCallId &&
            (!curHasCallId ||
                matched.toolCallId != basePrev!.observedToolCallId);
        final toolNameChanged =
            (basePrev?.observedToolName.trim().isNotEmpty ?? false) &&
                matched.toolName.trim().isNotEmpty &&
                matched.toolName.trim() != basePrev!.observedToolName.trim();
        final itemChangedWithoutSameCallId =
            basePrev?.observedToolItemId != null &&
                matched.id != basePrev!.observedToolItemId &&
                !(prevHadCallId &&
                    curHasCallId &&
                    matched.toolCallId == basePrev.observedToolCallId);
        final liveCallReplaced = callIdChanged ||
            toolNameChanged ||
            itemChangedWithoutSameCallId;
        final validCompatibleReverseProvidesArgs = approval.fromReverseRpc &&
            !nextRevInvalidated &&
            hasValidApprovalArguments(revReq?.argumentsJson);
        final authoritativeCompleteLive =
            outcome == ApprovalPrefixOutcome.completeMatched &&
                !validCompatibleReverseProvidesArgs;
        final sameCallAsPrev = isSameToolCallIdentity(
          incomingToolItemId: matched.id,
          incomingToolCallId: matched.toolCallId,
          incomingToolName: matched.toolName,
          evidence: basePrev,
        );

        nextRevoked = false;
        nextObservedFromLive = true;
        nextToolItemId = matched.id;
        if (liveCallReplaced ||
            authoritativeCompleteLive ||
            (!sameCallAsPrev && !validCompatibleReverseProvidesArgs)) {
          // Atomically replace the correlated tool unit using the replacement
          // row's raw original fields BEFORE any evidence merge (so omitted
          // arguments stay null when tool identity changes).
          nextToolCallId = matched.toolCallId;
          nextToolName = matched.toolName;
          nextArguments = hasValidApprovalArguments(matched.argumentsJson)
              ? matched.argumentsJson
              : null;
        } else if (hasToolCallId(approval.toolCallId) ||
            approval.toolName.trim().isNotEmpty ||
            curHasArgs) {
          if (hasToolCallId(approval.toolCallId)) {
            nextToolCallId = approval.toolCallId;
          }
          if (approval.toolName.trim().isNotEmpty) {
            nextToolName = approval.toolName;
          }
          if (curHasArgs) nextArguments = approval.argumentsJson;
        }
      } else if (attributionIsHistorical && nextObservedFromLive) {
        // Historical attribution (historical confirmation OR historical tool)
        // NEVER overwrites live observed tool evidence; only compatible
        // same-call missing fields may be filled when not revoked.
        if (!nextRevoked &&
            corr?.matched != null &&
            isSameToolCallIdentity(
              incomingToolItemId: corr!.matched!.id,
              incomingToolCallId: corr.matched!.toolCallId,
              incomingToolName: corr.matched!.toolName,
              evidence: basePrev,
            )) {
          if (!hasToolCallId(nextToolCallId) &&
              hasToolCallId(approval.toolCallId)) {
            nextToolCallId = approval.toolCallId;
          }
          if (nextToolName.trim().isEmpty &&
              approval.toolName.trim().isNotEmpty) {
            nextToolName = approval.toolName;
          }
          if (!hasValidApprovalArguments(nextArguments) && curHasArgs) {
            nextArguments = approval.argumentsJson;
          }
        }
      } else if (!nextRevoked) {
        final matched = corr?.matched;
        if (matched != null) {
          final prevHadCallId = hasToolCallId(basePrev?.observedToolCallId);
          final curHasCallId = hasToolCallId(matched.toolCallId);
          final prevTool = (basePrev?.observedToolName ?? '').trim();
          final curTool = matched.toolName.trim();
          final toolNameChanged =
              prevTool.isNotEmpty && curTool.isNotEmpty && curTool != prevTool;
          final toolCallIdChanged = prevHadCallId &&
              (!curHasCallId ||
                  matched.toolCallId != basePrev!.observedToolCallId);
          final itemChangedWithoutSameCallId =
              basePrev?.observedToolItemId != null &&
                  matched.id != basePrev!.observedToolItemId &&
                  !(prevHadCallId &&
                      curHasCallId &&
                      matched.toolCallId == basePrev.observedToolCallId);
          final validCompatibleReverseProvidesArgs = approval.fromReverseRpc &&
              !nextRevInvalidated &&
              hasValidApprovalArguments(revReq?.argumentsJson);
          final sameCallAsPrev = isSameToolCallIdentity(
            incomingToolItemId: matched.id,
            incomingToolCallId: matched.toolCallId,
            incomingToolName: matched.toolName,
            evidence: basePrev,
          );
          nextToolItemId = matched.id;
          if (toolNameChanged ||
              toolCallIdChanged ||
              itemChangedWithoutSameCallId ||
              (!sameCallAsPrev && !validCompatibleReverseProvidesArgs)) {
            nextToolCallId = matched.toolCallId;
            nextToolName = matched.toolName;
            nextArguments = hasValidApprovalArguments(matched.argumentsJson)
                ? matched.argumentsJson
                : null;
          } else if (hasToolCallId(approval.toolCallId) ||
              approval.toolName.trim().isNotEmpty ||
              curHasArgs) {
            if (hasToolCallId(approval.toolCallId)) {
              nextToolCallId = approval.toolCallId;
            }
            if (approval.toolName.trim().isNotEmpty) {
              nextToolName = approval.toolName;
            }
            if (curHasArgs) nextArguments = approval.argumentsJson;
          }
        } else {
          final prevHadCallId = hasToolCallId(basePrev?.observedToolCallId);
          final curHasCallId = hasToolCallId(approval.toolCallId);
          final prevTool = (basePrev?.observedToolName ?? '').trim();
          final curTool = approval.toolName.trim();
          final toolNameChanged =
              prevTool.isNotEmpty && curTool.isNotEmpty && curTool != prevTool;
          final toolCallIdChanged = prevHadCallId &&
              curHasCallId &&
              approval.toolCallId != basePrev!.observedToolCallId;
          if (toolNameChanged || toolCallIdChanged) {
            nextToolCallId = approval.toolCallId;
            nextToolName = approval.toolName;
            nextArguments = curHasArgs ? approval.argumentsJson : null;
          } else if (curHasCallId || curTool.isNotEmpty || curHasArgs) {
            if (curHasCallId) nextToolCallId = approval.toolCallId;
            if (curTool.isNotEmpty) nextToolName = approval.toolName;
            if (curHasArgs) nextArguments = approval.argumentsJson;
          }
        }
      }
    }

    nextEvidence[id] = (basePrev ?? ApprovalEvidence(pendingId: id)).copyWith(
      threadId: effectiveThreadId,
      anchorItemId: nextAnchorId,
      anchorIsLive: nextAnchorIsLive,
      reverseItemId: nextReverseItemId,
      clearObservedTool: true,
      observedToolItemId: nextToolItemId,
      observedToolCallId: nextToolCallId,
      observedToolName: nextToolName,
      observedArguments: nextArguments,
      observedToolFromLive: nextObservedFromLive,
      toolObservationRevoked: nextRevoked,
      reverseBoundToolItemId: nextRevBoundItemId,
      reverseBoundToolCallId: nextRevBoundCallId,
      reverseContextInvalidated: nextRevInvalidated,
      observedDomain: nextDomain,
      ambiguous: approval.contextAmbiguous,
    );
  }

  final nextRetained =
      Map<String, PendingApproval>.from(state.retainedPendingApprovals);
  final retainedChanged =
      sanitizeRevokedRetainedApprovals(nextRetained, nextEvidence);
  final evidenceEqual =
      _approvalEvidenceEqual(state.approvalEvidence, nextEvidence);
  if (evidenceEqual && !retainedChanged) {
    return state;
  }
  return state.copyWith(
    approvalEvidence: evidenceEqual ? state.approvalEvidence : nextEvidence,
    retainedPendingApprovals:
        retainedChanged ? nextRetained : state.retainedPendingApprovals,
  );
}

bool _approvalEvidenceEqual(
  Map<String, ApprovalEvidence> a,
  Map<String, ApprovalEvidence> b,
) {
  if (a.length != b.length) return false;
  for (final entry in a.entries) {
    if (b[entry.key] != entry.value) return false;
  }
  return true;
}

/// Applies an authoritative `thread/selected` or `thread/read` snapshot to [state].
///
/// Only raw [thread.items] (before merging any preserved older prefix) may
/// establish a live anchor or clear `suspended` when [isFresh] is true.
/// Preserved older-prefix rows are tracked in [BothyState.historicalItemIds].
/// Focus switches retire unfollowed threads' live actionability while retaining
/// connection-generation-scoped [BothyState.approvalEvidence].
BothyState applyThreadSelectedToState(
  BothyState state,
  ThreadSnapshot thread, {
  bool allowAbsenceInference = true,
  bool isFresh = true,
  Set<String>? knownPendingIdsAtStart,
  bool preserveLoadedOlderPrefix = false,
}) {
  final synced = state.withSyncedApprovalEvidence();
  final priorPending = synced.pendingApprovals;
  final nextEvidence =
      Map<String, ApprovalEvidence>.from(synced.approvalEvidence);
  final nextHistorical = <String, Set<int>>{
    for (final entry in synced.historicalItemIds.entries)
      entry.key: Set<int>.from(entry.value),
  };

  var nextItems = thread.items;
  var nextHasOlder = thread.hasOlder;
  var preservedOlderPrefix = const <ConversationItem>[];
  if (preserveLoadedOlderPrefix &&
      thread.threadId == synced.activeThreadId &&
      thread.hasOlder &&
      thread.items.isNotEmpty &&
      synced.items.isNotEmpty) {
    final boundaryIdx = synced.items.indexWhere(
      (ConversationItem i) => i.id == thread.items.first.id,
    );
    if (boundaryIdx > 0) {
      final snapshotIds =
          thread.items.map((ConversationItem i) => i.id).toSet();
      final olderPrefix = synced.items
          .sublist(0, boundaryIdx)
          .where((ConversationItem i) => !snapshotIds.contains(i.id))
          .toList();
      if (olderPrefix.isNotEmpty) {
        preservedOlderPrefix = olderPrefix;
        nextItems = <ConversationItem>[...olderPrefix, ...thread.items];
        nextHasOlder = synced.threadHasOlder[thread.threadId] ?? thread.hasOlder;
      }
    }
  }

  if (isFresh) {
    if (preservedOlderPrefix.isNotEmpty) {
      nextHistorical[thread.threadId] =
          preservedOlderPrefix.map((ConversationItem i) => i.id).toSet();
    } else {
      nextHistorical.remove(thread.threadId);
    }
  } else {
    // Stale snapshot rows are never freshly confirmed live.
    nextHistorical[thread.threadId] =
        nextItems.map((ConversationItem i) => i.id).toSet();
  }

  final rawPendingRows = pickPreferredPendingRows(thread.items);

  void markTerminalIn(List<ConversationItem> rows) {
    for (final item in rows) {
      if (item is ApprovalItem &&
          item.pendingId.isNotEmpty &&
          item.status != ConfirmationStatus.pending) {
        nextEvidence[item.pendingId] =
            (nextEvidence[item.pendingId] ??
                    ApprovalEvidence(pendingId: item.pendingId))
                .markTerminal(
          threadId: thread.threadId,
          anchorItemId: item.id,
          status: item.status,
        );
      }
    }
  }

  markTerminalIn(thread.items);
  markTerminalIn(nextItems);
  nextItems = normalizeTerminalApprovalRows(nextItems, nextEvidence);

  final nextFollowed =
      Map<String, List<ConversationItem>>.from(synced.followedThreads);
  if (nextFollowed.containsKey(thread.threadId)) {
    nextFollowed[thread.threadId] = nextItems;
  }

  if (isFresh) {
    for (final entry in nextEvidence.entries.toList()) {
      final ev = entry.value;
      if (!ev.terminal &&
          ev.staleTranscriptBlocked &&
          (ev.threadId.isEmpty || ev.threadId == thread.threadId)) {
        nextEvidence[entry.key] = ev.copyWith(staleTranscriptBlocked: false);
      }
    }
    for (final item in thread.items) {
      if (item is ToolCallItem) {
        revokeOffWindowToolContradictions(
          nextEvidence,
          threadId: thread.threadId,
          tool: item,
          visibleRows: thread.items,
          historicalItemIds: const <int>{},
        );
      }
    }
    for (final entry in rawPendingRows.entries) {
      final id = entry.key;
      final item = entry.value;
      final prev = nextEvidence[id];
      if (prev != null && prev.terminal) continue;
      nextEvidence[id] = (prev ?? ApprovalEvidence(pendingId: id)).copyWith(
        threadId: thread.threadId,
        anchorItemId: nextLiveAnchorId(prev, item.id),
        anchorIsLive: true,
        observedDomain: item.domain,
        suspended: false,
      );
    }
  }

  final nextHistForThread = nextHistorical[thread.threadId] ?? const <int>{};
  bool hasRepresentedAnchorInMerged(String id) =>
      findApprovalAnchorIndex(
        nextItems,
        id,
        historicalItemIds: nextHistForThread,
        liveAnchorItemId: nextEvidence[id]?.liveAnchorItemId,
        reverseItemId: nextEvidence[id]?.reverseItemId,
      ) >=
      0;

  bool isTerminalId(String id) => nextEvidence[id]?.terminal == true;
  bool isSuspendedId(String id) {
    final ev = nextEvidence[id];
    return ev != null && ev.suspended && !ev.terminal;
  }

  bool canInferAbsenceFor(String id) =>
      allowAbsenceInference &&
      !thread.hasOlder &&
      (knownPendingIdsAtStart == null || knownPendingIdsAtStart.contains(id));

  final nextReverse = <String, ApprovalRequest>{};
  final droppedIds = <String>{};
  for (final entry in synced.reverseApprovals.entries) {
    final id = entry.key;
    final req = entry.value;
    if (isTerminalId(id)) {
      droppedIds.add(id);
      continue;
    }
    if (req.threadId == thread.threadId) {
      if (!rawPendingRows.containsKey(id) && canInferAbsenceFor(id)) {
        nextEvidence[id] =
            (nextEvidence[id] ?? ApprovalEvidence(pendingId: id))
                .markTerminal(threadId: thread.threadId);
        droppedIds.add(id);
        continue;
      }
      nextReverse[id] = req;
    } else if (nextFollowed.containsKey(req.threadId)) {
      nextReverse[id] = req;
    } else {
      droppedIds.add(id);
    }
  }

  final nextRetained = <String, PendingApproval>{};
  for (final entry in synced.retainedPendingApprovals.entries) {
    final id = entry.key;
    final retained = entry.value;
    if (isTerminalId(id) ||
        isSuspendedId(id) ||
        hasRepresentedAnchorInMerged(id) ||
        nextReverse.containsKey(id)) {
      continue;
    }
    final belongsToSelected = retained.threadId == thread.threadId ||
        (retained.threadId.isEmpty && thread.threadId == synced.activeThreadId);
    if (belongsToSelected) {
      if (canInferAbsenceFor(id)) {
        nextEvidence[id] =
            (nextEvidence[id] ?? ApprovalEvidence(pendingId: id))
                .markTerminal(threadId: thread.threadId);
        droppedIds.add(id);
      } else {
        nextRetained[id] = retained;
      }
    } else if (nextFollowed.containsKey(retained.threadId)) {
      nextRetained[id] = retained;
    } else {
      droppedIds.add(id);
    }
  }
  final refreshingVisibleThread = thread.threadId == synced.activeThreadId ||
      synced.followedThreads.containsKey(thread.threadId);
  if (refreshingVisibleThread) {
    for (final approval in priorPending) {
      final belongsToSelected = approval.threadId == thread.threadId ||
          (approval.threadId.isEmpty && thread.threadId == synced.activeThreadId);
      if (!belongsToSelected ||
          approval.fromReverseRpc ||
          nextReverse.containsKey(approval.pendingId) ||
          isTerminalId(approval.pendingId) ||
          isSuspendedId(approval.pendingId) ||
          hasRepresentedAnchorInMerged(approval.pendingId)) {
        continue;
      }
      if (thread.hasOlder || !canInferAbsenceFor(approval.pendingId)) {
        nextRetained[approval.pendingId] = approval;
      } else {
        nextEvidence[approval.pendingId] =
            (nextEvidence[approval.pendingId] ??
                    ApprovalEvidence(pendingId: approval.pendingId))
                .markTerminal(threadId: thread.threadId);
        droppedIds.add(approval.pendingId);
      }
    }
  }

  nextRetained.removeWhere(
    (String id, _) => droppedIds.contains(id) || isTerminalId(id),
  );
  sanitizeRevokedRetainedApprovals(nextRetained, nextEvidence);
  final nextDismissed = Set<String>.from(synced.dismissedApprovalIds)
    ..removeWhere((String id) => droppedIds.contains(id) || isTerminalId(id));
  final nextResponding = Set<String>.from(synced.respondingApprovalIds)
    ..removeWhere((String id) => droppedIds.contains(id) || isTerminalId(id));
  return synced
      .copyWith(
        activeThreadId: thread.threadId,
        items: nextItems,
        followedThreads: nextFollowed,
        historicalItemIds: nextHistorical,
        threadHasOlder: <String, bool>{
          ...synced.threadHasOlder,
          thread.threadId: nextHasOlder,
        },
        folded: thread.threadId == synced.activeThreadId
            ? synced.folded
            : const <int, bool>{},
        approvalEvidence: nextEvidence,
        reverseApprovals: nextReverse,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withSyncedApprovalEvidence();
}

/// Reconciles approvals against a [ThreadSnapshot] strictly by freshness.
BothyState reconcileSnapshotApprovalsForState(
  BothyState state,
  ThreadSnapshot thread, {
  bool updateTranscript = false,
  bool allowAbsenceInference = true,
  bool isFresh = true,
  Set<String>? knownPendingIdsAtStart,
  String? targetPendingId,
  bool allowTargetContradictions = false,
}) {
  if (updateTranscript && thread.threadId == state.activeThreadId) {
    return applyThreadSelectedToState(
      state,
      thread,
      allowAbsenceInference: allowAbsenceInference,
      isFresh: isFresh,
      knownPendingIdsAtStart: knownPendingIdsAtStart,
      preserveLoadedOlderPrefix: true,
    );
  }
  final synced = state.withSyncedApprovalEvidence();
  final nextEvidence =
      Map<String, ApprovalEvidence>.from(synced.approvalEvidence);
  final nextHistorical = <String, Set<int>>{
    for (final entry in synced.historicalItemIds.entries)
      entry.key: Set<int>.from(entry.value),
  };
  final rawPendingRows = pickPreferredPendingRows(thread.items);
  final terminalStatuses = <String, ConfirmationStatus>{
    for (final item in thread.items)
      if (item is ApprovalItem && item.status != ConfirmationStatus.pending)
        item.pendingId: item.status,
  };
  for (final entry in terminalStatuses.entries) {
    if (entry.key.isEmpty) continue;
    nextEvidence[entry.key] =
        (nextEvidence[entry.key] ?? ApprovalEvidence(pendingId: entry.key))
            .markTerminal(
      threadId: thread.threadId,
      status: entry.value,
    );
  }
  final nextReverse =
      Map<String, ApprovalRequest>.from(synced.reverseApprovals);
  final nextRetained =
      Map<String, PendingApproval>.from(synced.retainedPendingApprovals);
  final cachedRows = thread.threadId == synced.activeThreadId
      ? synced.items
      : synced.followedThreads[thread.threadId];
  // A fresh recovery supersedes older reads for this thread. Check explicit
  // contradictions for every pending approval, but infer absence only for
  // the requested target. After unrelated changes only that target is safe.
  if ((isFresh || allowTargetContradictions) &&
      targetPendingId != null &&
      targetPendingId.isNotEmpty) {
    final targets = <String>{
      targetPendingId,
      if (isFresh) ...?knownPendingIdsAtStart,
    };
    for (final id in targets) {
      if (synced.isApprovalSuspended(id)) continue;
      reconcileTargetedRecoverySnapshot(
        state: synced,
        snapshot: thread,
        targetPendingId: id,
        allowMissingToolInference: isFresh && id == targetPendingId,
        nextEvidence: nextEvidence,
        nextHistorical: nextHistorical,
        nextRetained: nextRetained,
      );
    }
  }
  if (isFresh) {
    revokeTerminalToolsAndMarkCached(
      evidence: nextEvidence,
      historical: nextHistorical,
      threadId: thread.threadId,
      snapshotRows: thread.items,
      cachedRows: cachedRows,
    );
    sanitizeRevokedRetainedApprovals(nextRetained, nextEvidence);
  }
  bool isTerminalId(String id) => nextEvidence[id]?.terminal == true;
  bool canInferAbsenceFor(String id) =>
      isFresh &&
      allowAbsenceInference &&
      !thread.hasOlder &&
      (knownPendingIdsAtStart == null ||
          knownPendingIdsAtStart.contains(id)) &&
      (targetPendingId == null || targetPendingId == id);
  final droppedIds = <String>{};
  for (final entry in synced.reverseApprovals.entries) {
    final id = entry.key;
    if (isTerminalId(id)) {
      nextReverse.remove(id);
      droppedIds.add(id);
    } else if (entry.value.threadId == thread.threadId &&
        !rawPendingRows.containsKey(id) &&
        canInferAbsenceFor(id)) {
      nextEvidence[id] =
          (nextEvidence[id] ?? ApprovalEvidence(pendingId: id))
              .markTerminal(threadId: thread.threadId);
      nextReverse.remove(id);
      droppedIds.add(id);
    }
  }
  for (final entry in synced.retainedPendingApprovals.entries) {
    final id = entry.key;
    final retained = entry.value;
    final belongsToTarget = retained.threadId == thread.threadId ||
        (retained.threadId.isEmpty && thread.threadId == synced.activeThreadId);
    if (isTerminalId(id)) {
      nextRetained.remove(id);
      droppedIds.add(id);
    } else if (belongsToTarget &&
        !rawPendingRows.containsKey(id) &&
        canInferAbsenceFor(id)) {
      nextEvidence[id] =
          (nextEvidence[id] ?? ApprovalEvidence(pendingId: id))
              .markTerminal(threadId: thread.threadId);
      nextRetained.remove(id);
      droppedIds.add(id);
    }
  }
  var nextItems = synced.items;
  if (thread.threadId == synced.activeThreadId) {
    nextItems = normalizeTerminalApprovalRows(synced.items, nextEvidence);
    for (final item in nextItems) {
      if (item is ApprovalItem &&
          item.status == ConfirmationStatus.pending &&
          !rawPendingRows.containsKey(item.pendingId) &&
          canInferAbsenceFor(item.pendingId)) {
        nextEvidence[item.pendingId] =
            (nextEvidence[item.pendingId] ??
                    ApprovalEvidence(pendingId: item.pendingId))
                .markTerminal(threadId: thread.threadId);
        droppedIds.add(item.pendingId);
      }
    }
  }
  final nextFollowed =
      Map<String, List<ConversationItem>>.from(synced.followedThreads);
  final replacedFollowedTranscript = thread.threadId != synced.activeThreadId &&
      nextFollowed.containsKey(thread.threadId) &&
      isFresh &&
      allowAbsenceInference &&
      !thread.hasOlder &&
      targetPendingId == null;
  if (replacedFollowedTranscript) {
    nextFollowed[thread.threadId] =
        normalizeTerminalApprovalRows(thread.items, nextEvidence);
    nextHistorical.remove(thread.threadId);
    for (final entry in rawPendingRows.entries) {
      final prev = nextEvidence[entry.key];
      if (prev != null && prev.terminal) continue;
      nextEvidence[entry.key] =
          (prev ?? ApprovalEvidence(pendingId: entry.key)).copyWith(
        threadId: thread.threadId,
        anchorItemId: nextLiveAnchorId(prev, entry.value.id),
        anchorIsLive: true,
        observedDomain: entry.value.domain,
        suspended: false,
      );
    }
    nextRetained
        .removeWhere((String id, _) => rawPendingRows.containsKey(id));
  }
  nextRetained.removeWhere(
    (String id, _) => droppedIds.contains(id) || isTerminalId(id),
  );
  final nextDismissed = Set<String>.from(synced.dismissedApprovalIds)
    ..removeWhere((String id) => droppedIds.contains(id) || isTerminalId(id));
  final nextResponding = Set<String>.from(synced.respondingApprovalIds)
    ..removeWhere((String id) => droppedIds.contains(id) || isTerminalId(id));
  return synced
      .copyWith(
        items: nextItems,
        followedThreads: nextFollowed,
        historicalItemIds: nextHistorical,
        approvalEvidence: nextEvidence,
        reverseApprovals: nextReverse,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withSyncedApprovalEvidence();
}

/// Applies an authoritative `approval/resolved` event to [state].
BothyState applyApprovalResolvedToState(
  BothyState state,
  ApprovalResolved resolved,
) {
  final nextEvidence =
      Map<String, ApprovalEvidence>.from(state.approvalEvidence);
  nextEvidence[resolved.pendingId] =
      (nextEvidence[resolved.pendingId] ??
              ApprovalEvidence(pendingId: resolved.pendingId))
          .markTerminal(status: resolved.status);
  final nextReverse =
      Map<String, ApprovalRequest>.from(state.reverseApprovals)
        ..remove(resolved.pendingId);
  final nextRetained =
      Map<String, PendingApproval>.from(state.retainedPendingApprovals)
        ..remove(resolved.pendingId);
  final nextDismissed = Set<String>.from(state.dismissedApprovalIds)
    ..remove(resolved.pendingId);
  final nextResponding = Set<String>.from(state.respondingApprovalIds)
    ..remove(resolved.pendingId);
  final effectiveStatus = nextEvidence[resolved.pendingId]?.terminalStatus;
  List<ConversationItem> markResolved(List<ConversationItem> list) =>
      list.map((ConversationItem item) {
        if (item is ApprovalItem && item.pendingId == resolved.pendingId) {
          if (effectiveStatus == null ||
              effectiveStatus == ConfirmationStatus.pending) {
            return item;
          }
          return ApprovalItem(
            id: item.id,
            pendingId: item.pendingId,
            domain: item.domain,
            mode: item.mode,
            status: effectiveStatus,
            createdAt: item.createdAt,
            resolvedAt: item.resolvedAt,
            alwaysAsk: item.alwaysAsk,
            turnId: item.turnId,
            at: item.at,
          );
        }
        return item;
      }).toList();
  final updatedItems = markResolved(state.items);
  final updatedFollowed = <String, List<ConversationItem>>{
    for (final entry in state.followedThreads.entries)
      entry.key: markResolved(entry.value),
  };
  return state.copyWith(
    approvalEvidence: nextEvidence,
    reverseApprovals: nextReverse,
    retainedPendingApprovals: nextRetained,
    dismissedApprovalIds: nextDismissed,
    respondingApprovalIds: nextResponding,
    items: updatedItems,
    followedThreads: updatedFollowed,
  );
}
