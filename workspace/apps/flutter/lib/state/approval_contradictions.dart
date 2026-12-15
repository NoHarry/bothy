import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import 'bothy_state.dart';

/// Revokes observed tool attribution and invalidates bound reverse-RPC context
/// for every non-terminal [ApprovalEvidence] entry on [threadId] currently
/// tracking a tool matching [toolItemId] or exact non-blank [toolCallId].
bool revokeTrackedToolInEvidence(
  Map<String, ApprovalEvidence> evidence, {
  required String threadId,
  int? toolItemId,
  String? toolCallId,
}) {
  var changed = false;
  for (final entry in evidence.entries.toList()) {
    final ev = entry.value;
    if (ev.terminal) continue;
    if (ev.threadId.isNotEmpty &&
        threadId.isNotEmpty &&
        ev.threadId != threadId) {
      continue;
    }
    if (evidenceTracksToolItem(
      ev,
      toolItemId: toolItemId,
      toolCallId: toolCallId,
    )) {
      final updated = ev.revokeObservedTool();
      if (updated != ev) {
        evidence[entry.key] = updated;
        changed = true;
      }
    }
  }
  return changed;
}

/// Revokes observed tool attribution for every terminal [ToolCallItem] present
/// in [snapshotRows] on [threadId] and marks any matching cached transcript
/// tool rows in [historical] so an unchanged cached transcript cannot
/// immediately re-adopt them.
void revokeTerminalToolsAndMarkCached({
  required Map<String, ApprovalEvidence> evidence,
  required Map<String, Set<int>> historical,
  required String threadId,
  required List<ConversationItem> snapshotRows,
  required List<ConversationItem>? cachedRows,
}) {
  for (final item in snapshotRows) {
    if (item is! ToolCallItem || !isToolCallTerminal(item)) continue;
    for (final entry in evidence.entries.toList()) {
      final ev = entry.value;
      if (ev.terminal) continue;
      if (ev.threadId.isNotEmpty &&
          threadId.isNotEmpty &&
          ev.threadId != threadId) {
        continue;
      }
      if (evidenceTracksToolItem(
        ev,
        toolItemId: item.id,
        toolCallId: item.toolCallId,
      )) {
        evidence[entry.key] = ev.revokeObservedTool();
        markCachedToolsHistoricalForApproval(
          historical,
          threadId: threadId,
          cachedRows: cachedRows,
          pendingId: entry.key,
          evidence: ev,
        );
      }
    }
  }
}

/// Collects non-terminal approval IDs orphaned by removing [removedId] (both
/// visible [removedItems] and off-window anchors tracked in [evidence] or
/// [retained]) unless another non-historical live pending row exists in
/// [remainingRows].
Set<String> collectSuspendedApprovalIdsOnRemoval({
  required BothyState syncedState,
  required String threadId,
  required int? removedId,
  required List<ConversationItem> removedItems,
  required List<ConversationItem> remainingRows,
  required Set<int> historicalItemIds,
  required Map<String, ApprovalEvidence> evidence,
  required Map<String, PendingApproval> retained,
}) {
  final suspendIds = <String>{};
  bool hasOtherLivePendingRow(String pendingId) => remainingRows.any(
        (ConversationItem row) =>
            row is ApprovalItem &&
            row.pendingId == pendingId &&
            row.status == ConfirmationStatus.pending &&
            !historicalItemIds.contains(row.id),
      );

  for (final removed in removedItems) {
    if (removed is ApprovalItem &&
        removed.pendingId.isNotEmpty &&
        !syncedState.isApprovalTerminal(removed.pendingId)) {
      final ev = evidence[removed.pendingId];
      final authoritativeAnchor = ev?.authoritativeAnchorItemId;
      final replacedByNewerAnchor =
          authoritativeAnchor != null && authoritativeAnchor != removed.id;
      if (!replacedByNewerAnchor && !hasOtherLivePendingRow(removed.pendingId)) {
        suspendIds.add(removed.pendingId);
      }
    }
  }

  if (removedId != null) {
    for (final entry in evidence.entries) {
      final ev = entry.value;
      if (ev.terminal) continue;
      final matchesRemoved = ev.liveAnchorItemId != null
          ? ev.liveAnchorItemId == removedId
          : (ev.reverseItemId == removedId ||
              (ev.reverseItemId == null && ev.anchorItemId == removedId));
      if (matchesRemoved &&
          (ev.threadId.isEmpty || ev.threadId == threadId) &&
          !hasOtherLivePendingRow(entry.key)) {
        suspendIds.add(entry.key);
      }
    }
    for (final entry in retained.entries) {
      final item = entry.value;
      if (syncedState.isApprovalTerminal(entry.key)) continue;
      final ev = evidence[entry.key];
      final effectiveAnchor = ev?.authoritativeAnchorItemId ?? item.itemId;
      if (effectiveAnchor == removedId &&
          (item.threadId.isEmpty || item.threadId == threadId) &&
          !hasOtherLivePendingRow(entry.key)) {
        suspendIds.add(entry.key);
      }
    }
  }
  return suspendIds;
}

/// Returns the effective authoritative confirmation anchor ID for [evidence],
/// respecting superseded ephemeral anchor protection (`liveAnchorItemId` >
/// `reverseItemId` > `anchorItemId`, falling back to explicit nonzero
/// [reverse] / [retained] item IDs).
int? effectiveApprovalAnchorId(
  ApprovalEvidence? evidence, {
  PendingApproval? retained,
  ApprovalRequest? reverse,
}) {
  final auth = evidence?.authoritativeAnchorItemId;
  if (auth != null && auth != 0) return auth;
  if (reverse != null && reverse.itemId != 0) return reverse.itemId;
  if (retained != null && retained.itemId != 0) return retained.itemId;
  return null;
}

/// Clears stale cached tool attribution fields from any [retained] approval
/// whose [ApprovalEvidence] has revoked its tool observation, blocked its
/// cached transcript, or latched ambiguity so cached values can never
/// self-agree.
bool sanitizeRevokedRetainedApprovals(
  Map<String, PendingApproval> retained,
  Map<String, ApprovalEvidence> evidence,
) {
  var changed = false;
  for (final entry in retained.entries.toList()) {
    final ev = evidence[entry.key];
    if (ev == null || ev.terminal) continue;
    if (!ev.toolObservationRevoked &&
        !ev.staleTranscriptBlocked &&
        !ev.ambiguous) {
      continue;
    }
    final p = entry.value;
    final nextAmbiguous = p.contextAmbiguous || ev.ambiguous;
    final nextItemId = ev.authoritativeAnchorItemId ?? p.itemId;
    if (p.toolCallId.isNotEmpty ||
        p.toolName.isNotEmpty ||
        p.argumentsJson != null ||
        p.contextAmbiguous != nextAmbiguous ||
        p.itemId != nextItemId) {
      retained[entry.key] = PendingApproval(
        pendingId: p.pendingId,
        threadId: p.threadId,
        itemId: nextItemId,
        domain: p.domain,
        mode: p.mode,
        alwaysAsk: p.alwaysAsk,
        fromReverseRpc: p.fromReverseRpc,
        contextAmbiguous: nextAmbiguous,
      );
      changed = true;
    }
  }
  return changed;
}

/// Revokes observed tool attribution and invalidates bound reverse-RPC context
/// for every non-terminal [ApprovalEvidence] entry on [threadId] contradicted
/// by a live [tool] update:
/// - Terminal tools (`DONE` / `FAILED` / `CANCELLED`) always revoke regardless
///   of confirmation anchor visibility.
/// - Active tools whose identity (`toolCallId`), `toolName`, or lossless
///   `argumentsJson` contradict [ApprovalEvidence] revoke immediately whenever
///   the confirmation anchor is outside [visibleRows].
bool revokeOffWindowToolContradictions(
  Map<String, ApprovalEvidence> evidence, {
  required String threadId,
  required ToolCallItem tool,
  required List<ConversationItem> visibleRows,
  required Set<int> historicalItemIds,
}) {
  final terminal = isToolCallTerminal(tool);
  var changed = false;
  for (final entry in evidence.entries.toList()) {
    final ev = entry.value;
    if (ev.terminal) continue;
    if (ev.threadId.isNotEmpty &&
        threadId.isNotEmpty &&
        ev.threadId != threadId) {
      continue;
    }
    if (!doesToolCallContradictEvidence(tool, ev)) continue;
    if (!terminal) {
      final anchorVisible = findApprovalAnchorIndex(
            visibleRows,
            entry.key,
            historicalItemIds: historicalItemIds,
            liveAnchorItemId: ev.liveAnchorItemId,
            reverseItemId: ev.reverseItemId,
          ) >=
          0;
      if (anchorVisible) continue;
    }
    final updated = ev.revokeObservedTool();
    if (updated != ev) {
      evidence[entry.key] = updated;
      changed = true;
    }
  }
  return changed;
}

/// Evaluates direct ordering contradictions from `item/moved(movedItemId,
/// beforeItemId)` against [evidence] BEFORE mutating the visible row list,
/// working identically whether both rows are off-window, only one is visible,
/// or both are visible while respecting superseded ephemeral anchor protection.
bool revokeMoveOrderingContradictions(
  Map<String, ApprovalEvidence> evidence, {
  required String threadId,
  required int movedItemId,
  required int? beforeItemId,
  required List<ConversationItem> visibleRowsBeforeMove,
  Map<String, PendingApproval> retained = const <String, PendingApproval>{},
  Map<String, ApprovalRequest> reverse = const <String, ApprovalRequest>{},
}) {
  if (beforeItemId == movedItemId) return false;
  var changed = false;
  for (final entry in evidence.entries.toList()) {
    final id = entry.key;
    final ev = entry.value;
    if (ev.terminal) continue;
    if (ev.threadId.isNotEmpty &&
        threadId.isNotEmpty &&
        ev.threadId != threadId) {
      continue;
    }
    final anchorId = effectiveApprovalAnchorId(
      ev,
      retained: retained[id],
      reverse: reverse[id],
    );
    if (_doesMoveContradictApproval(
      ev: ev,
      anchorId: anchorId,
      movedItemId: movedItemId,
      beforeItemId: beforeItemId,
      visibleRowsBeforeMove: visibleRowsBeforeMove,
    )) {
      final updated = ev.revokeObservedTool();
      if (updated != ev) {
        evidence[id] = updated;
        changed = true;
      }
    }
  }
  return changed;
}

bool _doesMoveContradictApproval({
  required ApprovalEvidence ev,
  required int? anchorId,
  required int movedItemId,
  required int? beforeItemId,
  required List<ConversationItem> visibleRowsBeforeMove,
}) {
  if (anchorId == null) return false;
  // 1. Confirmation anchor directly moved before its tracked tool.
  if (anchorId == movedItemId &&
      beforeItemId != null &&
      evidenceTracksToolItem(ev, toolItemId: beforeItemId)) {
    return true;
  }
  // 2. Tracked tool directly moved to the end (after existing confirmation).
  if (beforeItemId == null &&
      evidenceTracksToolItem(ev, toolItemId: movedItemId)) {
    return true;
  }
  // 3. Confirmation moved before a visible row at or before the tracked tool.
  if (anchorId == movedItemId && beforeItemId != null) {
    final idxBefore = visibleRowsBeforeMove
        .indexWhere((ConversationItem r) => r.id == beforeItemId);
    final idxTool = visibleRowsBeforeMove.indexWhere(
      (ConversationItem r) =>
          r is ToolCallItem &&
          evidenceTracksToolItem(ev, toolItemId: r.id, toolCallId: r.toolCallId),
    );
    if (idxBefore >= 0 && idxTool >= 0 && idxBefore <= idxTool) {
      return true;
    }
  }
  // 4. Tracked tool moved before a visible row strictly after confirmation.
  if (beforeItemId != null &&
      evidenceTracksToolItem(ev, toolItemId: movedItemId)) {
    final idxAnchor = visibleRowsBeforeMove
        .indexWhere((ConversationItem r) => r.id == anchorId);
    final idxBefore = visibleRowsBeforeMove
        .indexWhere((ConversationItem r) => r.id == beforeItemId);
    if (idxAnchor >= 0 && idxBefore > idxAnchor) {
      return true;
    }
  }
  return false;
}

/// Marks cached transcript `ToolCallItem` rows correlated with [pendingId] as
/// historical in [historical] so an unchanged cached transcript cannot
/// re-adopt stale `RUNNING` rows after a fresh non-mutating recovery snapshot
/// revokes them.
void markCachedToolsHistoricalForApproval(
  Map<String, Set<int>> historical, {
  required String threadId,
  required List<ConversationItem>? cachedRows,
  required String pendingId,
  required ApprovalEvidence? evidence,
}) {
  if (cachedRows == null || threadId.isEmpty) return;
  final toMark = <int>{};
  if (evidence?.observedToolItemId != null) {
    toMark.add(evidence!.observedToolItemId!);
  }
  if (evidence?.reverseBoundToolItemId != null) {
    toMark.add(evidence!.reverseBoundToolItemId!);
  }
  final cachedAnchorIdx = findApprovalAnchorIndex(
    cachedRows,
    pendingId,
    historicalItemIds: historical[threadId] ?? const <int>{},
    liveAnchorItemId: evidence?.liveAnchorItemId,
    reverseItemId: evidence?.reverseItemId,
  );
  if (cachedAnchorIdx > 0) {
    final anchorTurnId = cachedRows[cachedAnchorIdx].turnId;
    for (var i = cachedAnchorIdx - 1; i >= 0; i--) {
      final item = cachedRows[i];
      if (item is UserMessageItem && item.isTurnStart) break;
      if (anchorTurnId != null &&
          anchorTurnId.isNotEmpty &&
          item.turnId != null &&
          item.turnId!.isNotEmpty &&
          item.turnId != anchorTurnId) {
        break;
      }
      if (item is ToolCallItem) {
        toMark.add(item.id);
      }
    }
  }
  final visibleIds = cachedRows.map((ConversationItem e) => e.id).toSet();
  toMark.retainWhere(visibleIds.contains);
  if (toMark.isEmpty) return;
  historical[threadId] = Set<int>.from(historical[threadId] ?? const <int>{})
    ..addAll(toMark);
}

/// Reconciles explicit contradictions for [targetPendingId] against unchanged
/// cached rows. Inferring a missing tool requires a globally fresh [snapshot].
void reconcileTargetedRecoverySnapshot({
  required BothyState state,
  required ThreadSnapshot snapshot,
  required String targetPendingId,
  bool allowMissingToolInference = true,
  required Map<String, ApprovalEvidence> nextEvidence,
  required Map<String, Set<int>> nextHistorical,
  required Map<String, PendingApproval> nextRetained,
}) {
  final ev = nextEvidence[targetPendingId];
  if (ev == null || ev.terminal) return;
  if (ev.threadId.isNotEmpty &&
      snapshot.threadId.isNotEmpty &&
      ev.threadId != snapshot.threadId) {
    return;
  }

  final revReq = state.reverseApprovals[targetPendingId];
  final cachedRows = snapshot.threadId == state.activeThreadId
      ? state.items
      : state.followedThreads[snapshot.threadId];
  final snapAnchorIdx = findApprovalAnchorIndex(
    snapshot.items,
    targetPendingId,
    historicalItemIds: const <int>{},
    liveAnchorItemId: ev.liveAnchorItemId,
    reverseItemId: ev.reverseItemId,
  );

  var contradicted = isObservedToolContradictedInTranscript(
    threadItems: snapshot.items,
    approvalIndex: snapAnchorIdx,
    evidence: ev,
  );
  var toolMovedAfterAnchor = false;
  var trackedToolStillPrecedes = false;
  if (snapAnchorIdx >= 0) {
    for (var i = 0; i < snapshot.items.length; i++) {
      final row = snapshot.items[i];
      if (row is! ToolCallItem) continue;
      if (!evidenceTracksToolItem(
        ev,
        toolItemId: row.id,
        toolCallId: row.toolCallId,
      )) {
        continue;
      }
      if (i > snapAnchorIdx) {
        toolMovedAfterAnchor = true;
      } else if (i < snapAnchorIdx) {
        trackedToolStillPrecedes = true;
      }
    }
  }

  var blockCachedOrder = toolMovedAfterAnchor;
  var latchAmbiguous = false;

  if (snapAnchorIdx >= 0) {
    final snapCorr = correlatePrecedingToolCall(
      snapshot.items,
      approvalIndex: snapAnchorIdx,
    );
    // Older rows cannot resolve ambiguity already visible before the anchor.
    if (snapCorr.ambiguous) {
      contradicted = true;
      blockCachedOrder = true;
      latchAmbiguous = true;
    } else if (allowMissingToolInference &&
        classifyApprovalPrefixOutcome(
          hasVisibleAnchor: true,
          anchorIsHistorical: false,
          correlation: snapCorr,
          hasOlder: snapshot.hasOlder,
        ) ==
        ApprovalPrefixOutcome.completeNegative) {
      final hasIndependentUnboundReverse = revReq != null &&
          !ev.reverseContextInvalidated &&
          !ev.hasReverseCallBinding &&
          revReq.toolName.trim().isNotEmpty &&
          hasValidApprovalArguments(revReq.argumentsJson);
      if (!hasIndependentUnboundReverse) {
        contradicted = true;
        // If the tracked tool is no longer preceding the anchor in the
        // recovery snapshot (e.g. removed or moved after), cached transcript
        // structure is stale until a fresh transcript replacement arrives.
        if (!trackedToolStillPrecedes) {
          blockCachedOrder = true;
        }
      }
    } else if (snapCorr.matched != null) {
      final matched = snapCorr.matched!;
      final hasKnownContext = ev.hasObservedToolIdentity ||
          ev.hasObservedContext ||
          ev.hasReverseCallBinding ||
          (revReq != null &&
              !ev.reverseContextInvalidated &&
              (revReq.toolName.trim().isNotEmpty ||
                  hasValidApprovalArguments(revReq.argumentsJson)));
      if (hasKnownContext) {
        final sameIdentity = !ev.hasObservedToolIdentity ||
            isSameToolCallIdentity(
              incomingToolItemId: matched.id,
              incomingToolCallId: matched.toolCallId,
              incomingToolName: matched.toolName,
              evidence: ev,
            );
        final reverseCompat = revReq == null ||
            ev.reverseContextInvalidated ||
            isToolCallCompatibleWithReverseBinding(matched, ev);
        final obsTool = ev.observedToolName.trim();
        final revTool = (revReq != null && !ev.reverseContextInvalidated)
            ? revReq.toolName.trim()
            : '';
        final expectedTool = obsTool.isNotEmpty ? obsTool : revTool;
        final matchedTool = matched.toolName.trim();
        final toolNameConflict = expectedTool.isNotEmpty &&
            matchedTool.isNotEmpty &&
            matchedTool != expectedTool;
        final expectedArgs = hasValidApprovalArguments(ev.observedArguments)
            ? ev.observedArguments
            : ((revReq != null &&
                    !ev.reverseContextInvalidated &&
                    hasValidApprovalArguments(revReq.argumentsJson))
                ? revReq.argumentsJson
                : null);
        final argsConflict = expectedArgs != null &&
            hasValidApprovalArguments(matched.argumentsJson) &&
            !approvalArgumentsEqual(matched.argumentsJson!, expectedArgs);

        if (!sameIdentity || !reverseCompat || toolNameConflict || argsConflict) {
          contradicted = true;
          if (ev.observedToolItemId != null &&
              matched.id != ev.observedToolItemId) {
            blockCachedOrder = true;
          }
        }
      }
    }
  }

  if (!contradicted) return;

  nextEvidence[targetPendingId] = ev
      .revokeObservedTool(
        staleTranscriptBlocked: blockCachedOrder ? true : null,
      )
      .copyWith(ambiguous: latchAmbiguous ? true : null);
  markCachedToolsHistoricalForApproval(
    nextHistorical,
    threadId: snapshot.threadId,
    cachedRows: cachedRows,
    pendingId: targetPendingId,
    evidence: ev,
  );
  sanitizeRevokedRetainedApprovals(nextRetained, nextEvidence);
}

/// Returns true when [notification] can affect approval validity, attribution,
/// or ordering in [state], so `BothyStore` advances `_approvalRevision` and
/// prevents delayed refreshes from restoring superseded context.
bool doesNotificationAffectApprovals(
  BothyState state,
  JsonRpcNotification notification,
) {
  final params = asJsonMap(notification.params);
  switch (notification.method) {
    case 'approval/resolved':
    case 'thread/selected':
    case 'thread/deleted':
      return true;
    case 'item/started':
    case 'item/updated':
      final rawItem = params['item'];
      if (rawItem is! Map<Object?, Object?>) return false;
      final itemMap = asJsonMap(rawItem);
      final itemType = itemMap['type']?.toString();
      if (itemType == 'approval') return true;
      if (itemType == 'toolCall') {
        final parsed = ToolCallItem.fromJson(itemMap);
        final threadId = params['threadId']?.toString() ?? '';
        return state.approvalEvidence.values.any(
          (ApprovalEvidence ev) =>
              !ev.terminal &&
              (ev.threadId.isEmpty || ev.threadId == threadId) &&
              doesToolCallContradictEvidence(parsed, ev),
        );
      }
      return false;
    case 'item/moved':
      final movedId = asInt(params['itemId']);
      final beforeItemId = asInt(params['beforeItemId']);
      final threadId = params['threadId']?.toString() ?? '';
      if (movedId == null || movedId == beforeItemId) return false;
      return state.approvalEvidence.entries.any(
            (MapEntry<String, ApprovalEvidence> entry) {
              final ev = entry.value;
              if (ev.terminal) return false;
              if (ev.threadId.isNotEmpty &&
                  threadId.isNotEmpty &&
                  ev.threadId != threadId) {
                return false;
              }
              final anchorId = effectiveApprovalAnchorId(
                ev,
                retained: state.retainedPendingApprovals[entry.key],
                reverse: state.reverseApprovals[entry.key],
              );
              return anchorId == movedId ||
                  evidenceTracksToolItem(ev, toolItemId: movedId) ||
                  (beforeItemId != null &&
                      evidenceTracksToolItem(ev, toolItemId: beforeItemId));
            },
          ) ||
          state.reverseApprovals.values.any(
            (ApprovalRequest req) =>
                !state.isApprovalTerminal(req.pendingId) &&
                req.itemId != 0 &&
                req.itemId == movedId &&
                (req.threadId.isEmpty || req.threadId == threadId),
          ) ||
          state.retainedPendingApprovals.values.any(
            (PendingApproval retained) =>
                !state.isApprovalTerminal(retained.pendingId) &&
                retained.itemId != 0 &&
                retained.itemId == movedId &&
                (retained.threadId.isEmpty || retained.threadId == threadId),
          );
    case 'item/removed':
      final removedId = asInt(params['itemId']);
      final threadId = params['threadId']?.toString() ?? '';
      if (removedId == null) return false;
      final rows = threadId == state.activeThreadId
          ? state.items
          : state.followedThreads[threadId];
      if (rows != null &&
          rows.any(
            (ConversationItem item) =>
                item.id == removedId && item is ApprovalItem,
          )) {
        return true;
      }
      return state.approvalEvidence.values.any(
            (ApprovalEvidence ev) =>
                !ev.terminal &&
                (ev.liveAnchorItemId == removedId ||
                    ev.reverseItemId == removedId ||
                    ev.anchorItemId == removedId ||
                    evidenceTracksToolItem(ev, toolItemId: removedId)) &&
                (ev.threadId.isEmpty || ev.threadId == threadId),
          ) ||
          state.reverseApprovals.values.any(
            (ApprovalRequest req) =>
                !state.isApprovalTerminal(req.pendingId) &&
                req.itemId != 0 &&
                req.itemId == removedId &&
                (req.threadId.isEmpty || req.threadId == threadId),
          ) ||
          state.retainedPendingApprovals.values.any(
            (PendingApproval retained) =>
                !state.isApprovalTerminal(retained.pendingId) &&
                retained.itemId == removedId &&
                (retained.threadId.isEmpty || retained.threadId == threadId),
          );
    default:
      return false;
  }
}
