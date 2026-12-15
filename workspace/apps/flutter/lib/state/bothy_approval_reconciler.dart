import '../protocol/interaction_models.dart';
import '../protocol/models.dart';
import 'bothy_state.dart';

/// Synchronizes connection-generation-scoped [BothyState.approvalEvidence] from
/// current transcript rows and resolved pending approvals without pruning
/// unfocused or off-window safety evidence, without unsuspending, and without
/// ever reverting monotonic terminal evidence.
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
    final visibleIdx = findApprovalAnchorIndex(threadRows, id);
    final int? nextAnchorId;
    if (threadRows != null && visibleIdx >= 0) {
      nextAnchorId = threadRows[visibleIdx].id;
    } else if (prev?.anchorItemId != null) {
      nextAnchorId = prev!.anchorItemId;
    } else {
      nextAnchorId = approval.itemId != 0 ? approval.itemId : null;
    }

    final String nextToolName;
    final String? nextArguments;
    final String nextDomain;
    if (approval.contextAmbiguous) {
      nextToolName = prev?.observedToolName ?? '';
      nextArguments = prev?.observedArguments;
      nextDomain = (prev != null && prev.observedDomain.isNotEmpty)
          ? prev.observedDomain
          : approval.domain;
    } else {
      nextToolName = approval.toolName.trim().isNotEmpty
          ? approval.toolName
          : (prev?.observedToolName ?? '');
      nextArguments = hasValidApprovalArguments(approval.argumentsJson)
          ? approval.argumentsJson
          : prev?.observedArguments;
      nextDomain = approval.domain.trim().isNotEmpty
          ? approval.domain
          : (prev?.observedDomain ?? '');
    }

    nextEvidence[id] = (prev ?? ApprovalEvidence(pendingId: id)).copyWith(
      threadId: effectiveThreadId,
      anchorItemId: nextAnchorId,
      observedToolName: nextToolName,
      observedArguments: nextArguments,
      observedDomain: nextDomain,
      ambiguous: approval.contextAmbiguous,
    );
  }

  if (_approvalEvidenceEqual(state.approvalEvidence, nextEvidence)) {
    return state;
  }
  return state.copyWith(approvalEvidence: nextEvidence);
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
/// clear `suspended` when [isFresh] is true. Focus switches retire unfollowed
/// threads' live actionability while retaining connection-generation-scoped
/// [BothyState.approvalEvidence].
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

  var nextItems = thread.items;
  var nextHasOlder = thread.hasOlder;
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
        nextItems = <ConversationItem>[...olderPrefix, ...thread.items];
        nextHasOlder = synced.threadHasOlder[thread.threadId] ?? thread.hasOlder;
      }
    }
  }

  final nextFollowed =
      Map<String, List<ConversationItem>>.from(synced.followedThreads);
  if (nextFollowed.containsKey(thread.threadId)) {
    nextFollowed[thread.threadId] = nextItems;
  }

  final rawPendingRows = pickPreferredPendingRows(thread.items);
  final pendingInMergedItems = <String>{
    for (final item in nextItems)
      if (item is ApprovalItem && item.status == ConfirmationStatus.pending)
        item.pendingId,
  };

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
        );
      }
    }
  }

  markTerminalIn(thread.items);
  markTerminalIn(nextItems);

  if (isFresh) {
    for (final entry in rawPendingRows.entries) {
      final id = entry.key;
      final item = entry.value;
      final prev = nextEvidence[id];
      if (prev != null && prev.terminal) continue;
      nextEvidence[id] = (prev ?? ApprovalEvidence(pendingId: id)).copyWith(
        threadId: thread.threadId,
        anchorItemId: item.id,
        observedDomain: item.domain,
        suspended: false,
      );
    }
  }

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
      if (!pendingInMergedItems.contains(id) && canInferAbsenceFor(id)) {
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
        pendingInMergedItems.contains(id) ||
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
          pendingInMergedItems.contains(approval.pendingId)) {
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
  final nextDismissed = Set<String>.from(synced.dismissedApprovalIds)
    ..removeWhere((String id) => droppedIds.contains(id) || isTerminalId(id));
  final nextResponding = Set<String>.from(synced.respondingApprovalIds)
    ..removeWhere((String id) => droppedIds.contains(id) || isTerminalId(id));
  return synced
      .copyWith(
        activeThreadId: thread.threadId,
        items: nextItems,
        folded: thread.threadId == synced.activeThreadId
            ? synced.folded
            : const <int, bool>{},
        followedThreads: nextFollowed,
        threadHasOlder: <String, bool>{
          ...synced.threadHasOlder,
          thread.threadId: nextHasOlder,
        },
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
            .markTerminal(threadId: thread.threadId);
  }
  bool isTerminalId(String id) => nextEvidence[id]?.terminal == true;
  bool canInferAbsenceFor(String id) =>
      allowAbsenceInference &&
      !thread.hasOlder &&
      (knownPendingIdsAtStart == null ||
          knownPendingIdsAtStart.contains(id)) &&
      (targetPendingId == null || targetPendingId == id);

  final nextReverse =
      Map<String, ApprovalRequest>.from(synced.reverseApprovals);
  final nextRetained =
      Map<String, PendingApproval>.from(synced.retainedPendingApprovals);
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
    var changed = false;
    final updated = synced.items.map((ConversationItem item) {
      if (item is ApprovalItem && item.status == ConfirmationStatus.pending) {
        final terminalStatus = terminalStatuses[item.pendingId];
        if (terminalStatus != null) {
          changed = true;
          return ApprovalItem(
            id: item.id,
            pendingId: item.pendingId,
            domain: item.domain,
            mode: item.mode,
            status: terminalStatus,
            createdAt: item.createdAt,
            resolvedAt: item.resolvedAt,
            alwaysAsk: item.alwaysAsk,
            turnId: item.turnId,
            at: item.at,
          );
        }
        if (!rawPendingRows.containsKey(item.pendingId) &&
            canInferAbsenceFor(item.pendingId)) {
          nextEvidence[item.pendingId] =
              (nextEvidence[item.pendingId] ??
                      ApprovalEvidence(pendingId: item.pendingId))
                  .markTerminal(threadId: thread.threadId);
          droppedIds.add(item.pendingId);
        }
      }
      return item;
    }).toList();
    if (changed) nextItems = updated;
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
    nextFollowed[thread.threadId] = thread.items;
    for (final entry in rawPendingRows.entries) {
      final prev = nextEvidence[entry.key];
      if (prev != null && prev.terminal) continue;
      nextEvidence[entry.key] =
          (prev ?? ApprovalEvidence(pendingId: entry.key)).copyWith(
        threadId: thread.threadId,
        anchorItemId: entry.value.id,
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
          .markTerminal();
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
  List<ConversationItem> markResolved(List<ConversationItem> list) =>
      list.map((ConversationItem item) {
        if (item is ApprovalItem && item.pendingId == resolved.pendingId) {
          return ApprovalItem(
            id: item.id,
            pendingId: item.pendingId,
            domain: item.domain,
            mode: item.mode,
            status: resolved.status,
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
