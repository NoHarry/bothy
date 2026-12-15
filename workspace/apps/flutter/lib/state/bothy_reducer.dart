import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import 'approval_contradictions.dart';
import 'bothy_approval_reconciler.dart';
import 'bothy_state.dart';

/// Applies a single [StateSection] snapshot to [state].
BothyState applySectionToState(BothyState state, StateSection section) {
  return switch (section) {
    RunSection() => _applyRunSection(state, section),
    ModelSection() => _applyModelSection(state, section),
    ContextSection() => state.copyWith(
        tokenUsage: section.tokenUsage,
        contextUsage: section.contextUsage,
      ),
    McpSection() => state.copyWith(mcpProviders: section.mcpProviders),
    PreferencesSection() => state.copyWith(preferences: section.preferences),
    MemorySection() => state.copyWith(memory: section.memory),
    UsageSection() => state.copyWith(usageRevision: section.revision),
    OffersSection() => state.copyWith(
        offers: section.offers,
        offerPictures: section.pictures,
      ),
    TrajectorySection() => _applyTrajectorySection(state, section),
    ExtensionSection() => state.copyWith(
        extensions: <String, ExtensionSection>{
          ...state.extensions,
          section.name: section,
        },
      ),
    UnknownStateSection() => state,
  };
}

BothyState _applyModelSection(BothyState state, ModelSection section) {
  final clearsUncertainty = !state.streamStateUncertain ||
      state.uncertainStreamTarget == null ||
      section.stream == state.uncertainStreamTarget;
  return state.copyWith(
    providerLabel: section.providerLabel,
    stream: section.stream,
    streamStateUncertain: clearsUncertainty ? false : true,
    clearUncertainStreamTarget: clearsUncertainty,
    simulated: section.simulated,
    configSource: section.configSource,
    confirmationMode: section.confirmationMode,
    configEditor: section.configEditor,
  );
}

BothyState _applyRunSection(BothyState state, RunSection section) {
  var ownership = (
    owners: state.requestOwners,
    conflicts: state.conflictedRequestIds,
  );
  for (final entry in section.runningThreads.entries) {
    ownership = _recordAuthoritativeRequestOwner(
      ownership.owners,
      ownership.conflicts,
      entry.key,
      entry.value,
    );
  }
  final curReqId = section.currentRequest?.requestId ?? '';
  if (curReqId.isNotEmpty &&
      state.activeThreadId.isNotEmpty &&
      section.runningThreads.isEmpty &&
      !ownership.conflicts.contains(curReqId) &&
      !ownership.owners.containsKey(curReqId)) {
    ownership = _recordAuthoritativeRequestOwner(
      ownership.owners,
      ownership.conflicts,
      state.activeThreadId,
      curReqId,
    );
  }
  return state.copyWith(
    activity: section.activity,
    activityTool: section.tool,
    runtimeStatus: section.runtimeStatus,
    isRunning: section.isRunning,
    currentRequest: section.currentRequest,
    clearCurrentRequest: section.currentRequest == null,
    runStartedAtEpochMillis: section.runStartedAtEpochMillis,
    clearRunStartedAt: section.runStartedAtEpochMillis == null,
    lastRun: section.lastRun,
    clearLastRun: section.lastRun == null,
    activeSessionCount: section.activeSessionCount,
    maxActiveSessions: section.maxActiveSessions,
    runningThreads: section.runningThreads,
    requestOwners: ownership.owners,
    conflictedRequestIds: ownership.conflicts,
  );
}

BothyState _applyTrajectorySection(BothyState state, TrajectorySection section) {
  var ownership = (
    owners: state.requestOwners,
    conflicts: state.conflictedRequestIds,
  );
  for (final group in section.trajectory.runGroups) {
    ownership = _recordAuthoritativeRequestOwner(
      ownership.owners,
      ownership.conflicts,
      group.sessionId,
      group.runId,
    );
  }
  return state.copyWith(
    trajectory: section.trajectory,
    requestOwners: ownership.owners,
    conflictedRequestIds: ownership.conflicts,
  );
}

({Map<String, String> owners, Set<String> conflicts})
    _recordAuthoritativeRequestOwner(
  Map<String, String> owners,
  Set<String> conflicts,
  String sessionId,
  String requestId,
) {
  if (sessionId.isEmpty || requestId.isEmpty) {
    return (owners: owners, conflicts: conflicts);
  }
  if (conflicts.contains(requestId)) {
    return (owners: owners, conflicts: conflicts);
  }
  final existing = owners[requestId];
  if (existing == sessionId) {
    return (owners: owners, conflicts: conflicts);
  }
  if (existing == null) {
    return (
      owners: <String, String>{...owners, requestId: sessionId},
      conflicts: conflicts,
    );
  }
  final nextOwners = Map<String, String>.from(owners)..remove(requestId);
  return (
    owners: nextOwners,
    conflicts: <String>{...conflicts, requestId},
  );
}

/// Applies one server notification to [state] without mutating inputs.
BothyState applyNotificationToState(
  BothyState state,
  JsonRpcNotification notification,
) {
  final params = asJsonMap(notification.params);
  switch (notification.method) {
    case 'server/features':
      return state.copyWith(
        features: asJsonList(params['features']).map((Object? e) => '$e').toSet(),
      );
    case 'thread/list/changed':
      return _applyThreadListChanged(state, params);
    case 'thread/deleted':
      return _applyThreadDeleted(state, params);
    case 'thread/selected':
      return state.withThreadSelected(ThreadSnapshot.fromJson(params));
    case 'turn/started':
      return _applyTurnStarted(state, params);
    case 'turn/completed':
      return _applyTurnCompleted(state, params);
    case 'item/started':
    case 'item/updated':
    case 'item/delta':
    case 'item/removed':
    case 'item/moved':
      return _applyItemNotification(state, notification, params);
    case 'state/changed':
      final rawSection = params['section'];
      if (rawSection is! Map<Object?, Object?>) return state;
      return applySectionToState(state, StateSection.fromJson(asJsonMap(rawSection)));
    case 'approval/resolved':
      return state.withApprovalResolved(ApprovalResolved.fromJson(params));
    case 'interaction/requested':
      final rawReq = params['request'];
      if (rawReq is! Map<Object?, Object?>) return state;
      final request = InteractionRequest.fromJson(asJsonMap(rawReq));
      final next = state.pendingInteractions
          .where((InteractionRequest r) => r.interactionId != request.interactionId)
          .toList()
        ..add(request);
      final nextDismissed = Set<String>.from(state.dismissedInteractionIds)
        ..remove(request.interactionId);
      return state.copyWith(
        pendingInteractions: next,
        dismissedInteractionIds: nextDismissed,
      );
    case 'interaction/resolved':
      final resolved = InteractionResolved.fromJson(params);
      final next = state.pendingInteractions
          .where((InteractionRequest r) => r.interactionId != resolved.interactionId)
          .toList();
      final nextDismissed = Set<String>.from(state.dismissedInteractionIds)
        ..remove(resolved.interactionId);
      return state.copyWith(
        pendingInteractions: next,
        dismissedInteractionIds: nextDismissed,
      );
    default:
      return state;
  }
}

BothyState _applyThreadListChanged(
  BothyState state,
  Map<String, Object?> params,
) {
  final synced = state.withSyncedApprovalEvidence();
  final changed = ThreadListResult.fromJson(params);
  final switched = changed.activeThreadId != synced.activeThreadId;

  // Detect definitive thread deletions when a previously known session ID
  // disappears from a non-loading authoritative thread list.
  final prevSessionIds = <String>{
    for (final s in synced.sessions)
      if (s.sessionId.isNotEmpty) s.sessionId,
  };
  final nextSessionIds = <String>{
    for (final s in changed.threads)
      if (s.sessionId.isNotEmpty) s.sessionId,
  };
  final deletedThreads = (!changed.loading &&
          params.containsKey('threads') &&
          prevSessionIds.isNotEmpty)
      ? prevSessionIds
          .difference(nextSessionIds)
          .difference(<String>{changed.activeThreadId})
      : const <String>{};

  var nextEvidence = synced.approvalEvidence;
  var nextReverse = synced.reverseApprovals;
  var nextRetained = synced.retainedPendingApprovals;
  var nextDismissed = synced.dismissedApprovalIds;
  var nextResponding = synced.respondingApprovalIds;
  final dropped = <String>{};

  if (deletedThreads.isNotEmpty && nextEvidence.isNotEmpty) {
    nextEvidence = Map<String, ApprovalEvidence>.from(nextEvidence)
      ..removeWhere((String id, ApprovalEvidence ev) {
        final remove =
            ev.threadId.isNotEmpty && deletedThreads.contains(ev.threadId);
        if (remove) dropped.add(id);
        return remove;
      });
  }

  if (switched || deletedThreads.isNotEmpty) {
    if (nextReverse.isNotEmpty) {
      nextReverse = Map<String, ApprovalRequest>.from(nextReverse)
        ..removeWhere((String id, ApprovalRequest req) {
          if (deletedThreads.contains(req.threadId)) {
            dropped.add(id);
            return true;
          }
          if (!switched) return false;
          final keep = req.threadId == changed.activeThreadId ||
              synced.followedThreads.containsKey(req.threadId);
          if (!keep) dropped.add(id);
          return !keep;
        });
    }
    if (nextRetained.isNotEmpty) {
      nextRetained = Map<String, PendingApproval>.from(nextRetained)
        ..removeWhere((String id, PendingApproval pending) {
          if (deletedThreads.contains(pending.threadId)) {
            dropped.add(id);
            return true;
          }
          if (!switched) return false;
          final keep = pending.threadId == changed.activeThreadId ||
              synced.followedThreads.containsKey(pending.threadId);
          if (!keep) dropped.add(id);
          return !keep;
        });
    }
    if (dropped.isNotEmpty) {
      nextDismissed = Set<String>.from(nextDismissed)..removeAll(dropped);
      nextResponding = Set<String>.from(nextResponding)..removeAll(dropped);
    }
  }

  var nextHistorical = synced.historicalItemIds;
  if (deletedThreads.isNotEmpty && nextHistorical.isNotEmpty) {
    nextHistorical = Map<String, Set<int>>.from(nextHistorical)
      ..removeWhere((String tid, _) => deletedThreads.contains(tid));
  }
  if (switched &&
      synced.activeThreadId.isNotEmpty &&
      !synced.followedThreads.containsKey(synced.activeThreadId) &&
      nextHistorical.containsKey(synced.activeThreadId)) {
    nextHistorical = Map<String, Set<int>>.from(nextHistorical)
      ..remove(synced.activeThreadId);
  }

  return synced
      .copyWith(
        sessions: changed.threads,
        sessionsLoading: changed.loading,
        activeThreadId: changed.activeThreadId,
        items: switched ? const <ConversationItem>[] : synced.items,
        historicalItemIds: nextHistorical,
        folded: switched ? const <int, bool>{} : synced.folded,
        approvalEvidence: nextEvidence,
        reverseApprovals: nextReverse,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withSyncedApprovalEvidence();
}

BothyState _applyThreadDeleted(
  BothyState state,
  Map<String, Object?> params,
) {
  final threadId = params['threadId']?.toString() ?? '';
  if (threadId.isEmpty) return state;

  final dropped = <String>{};
  final nextEvidence = Map<String, ApprovalEvidence>.from(state.approvalEvidence)
    ..removeWhere((String id, ApprovalEvidence ev) {
      final match = ev.threadId == threadId;
      if (match) dropped.add(id);
      return match;
    });
  final nextReverse = Map<String, ApprovalRequest>.from(state.reverseApprovals)
    ..removeWhere((String id, ApprovalRequest req) {
      final match = req.threadId == threadId || dropped.contains(id);
      if (match) dropped.add(id);
      return match;
    });
  final nextRetained =
      Map<String, PendingApproval>.from(state.retainedPendingApprovals)
        ..removeWhere((String id, PendingApproval p) {
          final match = p.threadId == threadId || dropped.contains(id);
          if (match) dropped.add(id);
          return match;
        });
  final nextDismissed = Set<String>.from(state.dismissedApprovalIds)
    ..removeAll(dropped);
  final nextResponding = Set<String>.from(state.respondingApprovalIds)
    ..removeAll(dropped);
  final nextFollowed =
      Map<String, List<ConversationItem>>.from(state.followedThreads)
        ..remove(threadId);
  final nextHistorical =
      Map<String, Set<int>>.from(state.historicalItemIds)..remove(threadId);
  final nextHasOlder = Map<String, bool>.from(state.threadHasOlder)
    ..remove(threadId);
  final nextRunning = Map<String, String>.from(state.runningThreads)
    ..remove(threadId);
  final nextOffers = Map<String, Offer>.from(state.offers)..remove(threadId);
  final nextSessions = state.sessions
      .where((SessionSummary s) => s.sessionId != threadId)
      .toList();
  final deletedActive = threadId == state.activeThreadId;
  return state
      .copyWith(
        sessions: nextSessions,
        activeThreadId: deletedActive ? '' : state.activeThreadId,
        items: deletedActive ? const <ConversationItem>[] : state.items,
        folded: deletedActive ? const <int, bool>{} : state.folded,
        followedThreads: nextFollowed,
        historicalItemIds: nextHistorical,
        threadHasOlder: nextHasOlder,
        runningThreads: nextRunning,
        offers: nextOffers,
        approvalEvidence: nextEvidence,
        reverseApprovals: nextReverse,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withSyncedApprovalEvidence();
}

/// Prepends an older transcript page in server order, replaying concurrent notifications
/// including cross-boundary `item/moved` events (exact parity with Kotlin `ServerState.withOlderPage`).
///
/// Collects explicit terminal confirmation rows directly from the RAW [page]
/// response BEFORE replaying [missed] notifications or deduplicating against
/// live rows so concurrent `PENDING` updates or live-row deduplication can
/// never erase terminal evidence. Never clears `suspended` from historical rows.
BothyState applyOlderPageToState(
  BothyState state,
  ThreadSnapshot page,
  List<JsonRpcNotification> missed,
) {
  final synced = state.withSyncedApprovalEvidence();
  final isCurrent = page.threadId == synced.activeThreadId;
  final current = isCurrent ? synced.items : synced.followedThreads[page.threadId];
  if (current == null) return synced;

  final nextEvidence =
      Map<String, ApprovalEvidence>.from(synced.approvalEvidence);
  final confirmedLiveInMissed = <int>{};
  final missedLiveTools = <ToolCallItem>[];

  void recordTerminalItem(ApprovalItem item) {
    if (item.pendingId.isEmpty || item.status == ConfirmationStatus.pending) {
      return;
    }
    nextEvidence[item.pendingId] =
        (nextEvidence[item.pendingId] ??
                ApprovalEvidence(pendingId: item.pendingId))
            .markTerminal(
      threadId: page.threadId,
      anchorItemId: item.id,
      status: item.status,
    );
  }

  // 1. Collect explicit terminal rows already present in live current items
  //    and buffered concurrent live notifications BEFORE older historical page
  //    rows, so monotonic terminal precedence prefers live resolutions first
  //    and concurrent PENDING updates or deduplication never erase terminal state.
  for (final item in current) {
    if (item is ApprovalItem) recordTerminalItem(item);
  }
  for (final notification in missed) {
    if (threadIdOfNotification(notification) != page.threadId) continue;
    if (notification.method == 'item/removed') {
      final removedId = asInt(asJsonMap(notification.params)['itemId']);
      if (removedId != null) {
        revokeTrackedToolInEvidence(
          nextEvidence,
          threadId: page.threadId,
          toolItemId: removedId,
        );
      }
      continue;
    }
    if (notification.method != 'item/started' &&
        notification.method != 'item/updated') {
      continue;
    }
    final rawItem = asJsonMap(notification.params)['item'];
    if (rawItem is Map<Object?, Object?>) {
      final parsed = ConversationItem.fromJson(asJsonMap(rawItem));
      confirmedLiveInMissed.add(parsed.id);
      if (parsed is ApprovalItem) {
        recordTerminalItem(parsed);
      } else if (parsed is ToolCallItem) {
        missedLiveTools.add(parsed);
        if (isToolCallTerminal(parsed)) {
          revokeTrackedToolInEvidence(
            nextEvidence,
            threadId: page.threadId,
            toolItemId: parsed.id,
            toolCallId: parsed.toolCallId,
          );
        }
      }
    }
  }
  for (final item in page.items) {
    if (item is ApprovalItem) recordTerminalItem(item);
  }

  final pageIds = page.items.map((ConversationItem e) => e.id).toSet();
  var older = List<ConversationItem>.from(page.items);

  for (final notification in missed) {
    if (threadIdOfNotification(notification) != page.threadId) continue;
    final params = asJsonMap(notification.params);
    final int? id = switch (notification.method) {
      'item/started' || 'item/updated' => asInt(asJsonMap(params['item'])['id']),
      'item/delta' || 'item/removed' => asInt(params['itemId']),
      _ => null,
    };
    if (id != null && pageIds.contains(id)) {
      older = applyItemEvent(older, notification, params);
    }
  }

  final liveById = <int, ConversationItem>{
    for (final item in current) item.id: item,
  };
  final merged = <ConversationItem>[
    for (final item in older) liveById[item.id] ?? item,
    for (final item in current)
      if (!pageIds.contains(item.id)) item,
  ];

  var positioned = merged;
  for (final notification in missed) {
    if (notification.method == 'item/moved' &&
        threadIdOfNotification(notification) == page.threadId) {
      final moveParams = asJsonMap(notification.params);
      final movedId = asInt(moveParams['itemId']);
      if (movedId != null) {
        revokeMoveOrderingContradictions(
          nextEvidence,
          threadId: page.threadId,
          movedItemId: movedId,
          beforeItemId: asInt(moveParams['beforeItemId']),
          visibleRowsBeforeMove: positioned,
          retained: synced.retainedPendingApprovals,
          reverse: synced.reverseApprovals,
        );
      }
      positioned = applyItemEvent(positioned, notification, moveParams);
    }
  }

  // Never allow a historical PENDING row, concurrent PENDING update, or
  // live-row deduplication to downgrade a known terminal approval back to PENDING.
  positioned = normalizeTerminalApprovalRows(positioned, nextEvidence);

  // Track historical-only provenance: rows introduced solely by thread/readOlder
  // (not already live in current and not freshly confirmed live in missed).
  final prevHist = synced.historicalItemIdsForThread(page.threadId);
  final liveCurrentIds = <int>{
    for (final item in current)
      if (!prevHist.contains(item.id)) item.id,
  };
  final positionedIds = positioned.map((ConversationItem e) => e.id).toSet();
  final nextHistForThread = <int>{
    for (final id in prevHist)
      if (positionedIds.contains(id) && !confirmedLiveInMissed.contains(id)) id,
    for (final item in page.items)
      if (positionedIds.contains(item.id) &&
          !liveCurrentIds.contains(item.id) &&
          !confirmedLiveInMissed.contains(item.id))
        item.id,
  };
  final nextHistorical = <String, Set<int>>{
    for (final entry in synced.historicalItemIds.entries)
      entry.key: Set<int>.from(entry.value),
  };
  if (nextHistForThread.isEmpty) {
    nextHistorical.remove(page.threadId);
  } else {
    nextHistorical[page.threadId] = nextHistForThread;
  }
  for (final tool in missedLiveTools) {
    revokeOffWindowToolContradictions(
      nextEvidence,
      threadId: page.threadId,
      tool: tool,
      visibleRows: positioned,
      historicalItemIds: nextHistForThread,
    );
  }

  final nextFollowed =
      Map<String, List<ConversationItem>>.from(synced.followedThreads);
  if (nextFollowed.containsKey(page.threadId)) {
    nextFollowed[page.threadId] = positioned;
  }

  final presentRepresentedPendingIds = <String>{};
  for (final item in positioned) {
    if (item is ApprovalItem && item.pendingId.isNotEmpty) {
      if (item.status != ConfirmationStatus.pending) {
        recordTerminalItem(item);
      } else {
        final ev = nextEvidence[item.pendingId];
        final isTerminalOrSuspended =
            ev != null && (ev.terminal || ev.suspended);
        final historicalShadowsLive = nextHistForThread.contains(item.id) &&
            ev?.anchorIsLive == true &&
            ev?.liveAnchorItemId != item.id;
        final historicalMismatchesReverse =
            nextHistForThread.contains(item.id) &&
                ev?.liveAnchorItemId == null &&
                ev?.reverseItemId != null &&
                ev!.reverseItemId != item.id;
        if (!isTerminalOrSuspended &&
            !historicalShadowsLive &&
            !historicalMismatchesReverse) {
          presentRepresentedPendingIds.add(item.pendingId);
        }
      }
    }
  }

  bool isTerminalId(String id) => nextEvidence[id]?.terminal == true;
  final nextReverse = Map<String, ApprovalRequest>.from(synced.reverseApprovals)
    ..removeWhere((String id, _) => isTerminalId(id));
  final nextRetained =
      Map<String, PendingApproval>.from(synced.retainedPendingApprovals)
        ..removeWhere(
          (String id, _) =>
              isTerminalId(id) || presentRepresentedPendingIds.contains(id),
        );
  sanitizeRevokedRetainedApprovals(nextRetained, nextEvidence);
  final nextDismissed = Set<String>.from(synced.dismissedApprovalIds)
    ..removeWhere(isTerminalId);
  final nextResponding = Set<String>.from(synced.respondingApprovalIds)
    ..removeWhere(isTerminalId);

  return synced
      .copyWith(
        items: isCurrent ? positioned : synced.items,
        followedThreads: nextFollowed,
        historicalItemIds: nextHistorical,
        threadHasOlder: <String, bool>{
          ...synced.threadHasOlder,
          page.threadId: page.hasOlder,
        },
        approvalEvidence: nextEvidence,
        reverseApprovals: nextReverse,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withSyncedApprovalEvidence();
}

/// Extracts `threadId` from item notifications, or null for non-item notifications.
String? threadIdOfNotification(JsonRpcNotification notification) {
  return switch (notification.method) {
    'item/started' ||
    'item/updated' ||
    'item/delta' ||
    'item/removed' ||
    'item/moved' =>
      asJsonMap(notification.params)['threadId']?.toString(),
    _ => null,
  };
}

/// Pure item-list reducer preserving opaque server ordering.
List<ConversationItem> applyItemEvent(
  List<ConversationItem> rows,
  JsonRpcNotification notification,
  Map<String, Object?> params,
) {
  switch (notification.method) {
    case 'item/started':
    case 'item/updated':
      final rawItem = params['item'];
      if (rawItem is! Map<Object?, Object?>) return rows;
      return _upsertItem(rows, ConversationItem.fromJson(asJsonMap(rawItem)));
    case 'item/delta':
      final itemId = asInt(params['itemId']);
      final delta = params['delta']?.toString() ?? '';
      if (itemId == null || delta.isEmpty) return rows;
      return _applyDelta(rows, itemId, delta);
    case 'item/removed':
      final itemId = asInt(params['itemId']);
      if (itemId == null) return rows;
      return rows.where((ConversationItem e) => e.id != itemId).toList();
    case 'item/moved':
      final itemId = asInt(params['itemId']);
      final beforeItemId = asInt(params['beforeItemId']);
      if (itemId == null) return rows;
      return _moveItem(rows, itemId, beforeItemId);
    default:
      return rows;
  }
}

BothyState _applyTurnStarted(BothyState state, Map<String, Object?> params) {
  final threadId = params['threadId']?.toString() ?? '';
  final requestId = params['requestId']?.toString() ?? '';
  final startedAt = asInt(params['startedAtEpochMillis']);
  final nextRunning = <String, String>{...state.runningThreads};
  if (threadId.isNotEmpty) nextRunning[threadId] = requestId;
  final ownership = _recordAuthoritativeRequestOwner(
    state.requestOwners,
    state.conflictedRequestIds,
    threadId,
    requestId,
  );
  final isActive = threadId == state.activeThreadId;
  return state.copyWith(
    runningThreads: nextRunning,
    requestOwners: ownership.owners,
    conflictedRequestIds: ownership.conflicts,
    isRunning: isActive ? true : state.isRunning,
    runStartedAtEpochMillis: isActive ? startedAt : state.runStartedAtEpochMillis,
  );
}

BothyState _applyTurnCompleted(BothyState state, Map<String, Object?> params) {
  final threadId = params['threadId']?.toString() ?? '';
  final requestId = params['requestId']?.toString() ?? '';
  final nextRunning = <String, String>{...state.runningThreads};
  final existingRunningReq = nextRunning[threadId];
  final clearsThreadRun = existingRunningReq == null ||
      requestId.isEmpty ||
      existingRunningReq.isEmpty ||
      existingRunningReq == requestId;
  if (clearsThreadRun) {
    nextRunning.remove(threadId);
  }
  final rawResult = params['result'];
  final result = rawResult is Map<Object?, Object?>
      ? RunResult.fromJson(asJsonMap(rawResult))
      : null;
  final isActive = threadId == state.activeThreadId;
  return state.copyWith(
    runningThreads: nextRunning,
    isRunning: isActive && clearsThreadRun ? false : state.isRunning,
    lastRun: isActive && result != null ? result : state.lastRun,
  );
}

BothyState _applyItemNotification(
  BothyState state,
  JsonRpcNotification notification,
  Map<String, Object?> params,
) {
  final threadId = params['threadId']?.toString();
  if (threadId == null || threadId.isEmpty) return state;
  final isCurrent = threadId == state.activeThreadId;
  final followed = state.followedThreads[threadId];
  if (!isCurrent && followed == null) return state;

  final synced = state.withSyncedApprovalEvidence();

  // Capture pre-mutation rows & removed item(s) BEFORE mutating the transcript
  // so direct item/moved ordering contradictions and removed ApprovalItem rows
  // reconcile cleanly even when rows are off-window.
  final sourceRows = isCurrent ? synced.items : followed!;
  final removedItems = <ConversationItem>[];
  final removedId =
      notification.method == 'item/removed' ? asInt(params['itemId']) : null;
  if (removedId != null) {
    for (final row in sourceRows) {
      if (row.id == removedId) {
        removedItems.add(row);
      }
    }
  }

  var nextEvidence = synced.approvalEvidence;
  var nextRetained = synced.retainedPendingApprovals;
  if (notification.method == 'item/moved') {
    final movedId = asInt(params['itemId']);
    if (movedId != null) {
      final updatedEvidence = Map<String, ApprovalEvidence>.from(nextEvidence);
      if (revokeMoveOrderingContradictions(
        updatedEvidence,
        threadId: threadId,
        movedItemId: movedId,
        beforeItemId: asInt(params['beforeItemId']),
        visibleRowsBeforeMove: sourceRows,
        retained: nextRetained,
        reverse: synced.reverseApprovals,
      )) {
        nextEvidence = updatedEvidence;
        final updatedRetained = Map<String, PendingApproval>.from(nextRetained);
        if (sanitizeRevokedRetainedApprovals(updatedRetained, nextEvidence)) {
          nextRetained = updatedRetained;
        }
      }
    }
  }

  var nextItems = isCurrent
      ? applyItemEvent(synced.items, notification, params)
      : synced.items;
  var nextFollowed = followed != null
      ? <String, List<ConversationItem>>{
          ...synced.followedThreads,
          threadId: applyItemEvent(followed, notification, params),
        }
      : synced.followedThreads;

  var nextHistorical = synced.historicalItemIds;
  var nextFolded = synced.folded;
  var nextReverse = synced.reverseApprovals;
  var nextDismissed = synced.dismissedApprovalIds;
  var nextResponding = synced.respondingApprovalIds;

  void removeHistoricalId(int id) {
    final existing = nextHistorical[threadId];
    if (existing == null || !existing.contains(id)) return;
    final updated = Set<int>.from(existing)..remove(id);
    nextHistorical = Map<String, Set<int>>.from(nextHistorical);
    if (updated.isEmpty) {
      nextHistorical.remove(threadId);
    } else {
      nextHistorical[threadId] = updated;
    }
  }

  if (notification.method == 'item/removed') {
    if (removedId != null) {
      removeHistoricalId(removedId);
      if (synced.folded.containsKey(removedId)) {
        nextFolded = Map<int, bool>.from(synced.folded)..remove(removedId);
      }
      final updatedEvidence = Map<String, ApprovalEvidence>.from(nextEvidence);
      if (revokeTrackedToolInEvidence(
        updatedEvidence,
        threadId: threadId,
        toolItemId: removedId,
      )) {
        nextEvidence = updatedEvidence;
        final updatedRetained = Map<String, PendingApproval>.from(nextRetained);
        if (sanitizeRevokedRetainedApprovals(updatedRetained, nextEvidence)) {
          nextRetained = updatedRetained;
        }
      }
    }
    final remainingRows = isCurrent ? nextItems : nextFollowed[threadId]!;
    final histForThread = nextHistorical[threadId] ?? const <int>{};
    final suspendIds = collectSuspendedApprovalIdsOnRemoval(
      syncedState: synced,
      threadId: threadId,
      removedId: removedId,
      removedItems: removedItems,
      remainingRows: remainingRows,
      historicalItemIds: histForThread,
      evidence: nextEvidence,
      retained: nextRetained,
    );

    if (suspendIds.isNotEmpty) {
      nextEvidence = Map<String, ApprovalEvidence>.from(nextEvidence);
      nextRetained = Map<String, PendingApproval>.from(nextRetained);
      nextDismissed = Set<String>.from(nextDismissed);
      nextResponding = Set<String>.from(nextResponding);
      for (final pendingId in suspendIds) {
        final prev = nextEvidence[pendingId] ??
            ApprovalEvidence(
              pendingId: pendingId,
              threadId: threadId,
              anchorItemId: removedId,
            );
        if (!prev.terminal) {
          nextEvidence[pendingId] = prev.copyWith(suspended: true);
        }
        nextRetained.remove(pendingId);
        nextDismissed.remove(pendingId);
        nextResponding.remove(pendingId);
      }
    }
  } else if (notification.method == 'item/started' ||
      notification.method == 'item/updated') {
    final rawItem = params['item'];
    if (rawItem is Map<Object?, Object?>) {
      final parsed = ConversationItem.fromJson(asJsonMap(rawItem));
      removeHistoricalId(parsed.id);
      if (parsed is ToolCallItem) {
        final updatedEvidence = Map<String, ApprovalEvidence>.from(nextEvidence);
        if (revokeOffWindowToolContradictions(
          updatedEvidence,
          threadId: threadId,
          tool: parsed,
          visibleRows: isCurrent ? nextItems : nextFollowed[threadId]!,
          historicalItemIds: nextHistorical[threadId] ?? const <int>{},
        )) {
          nextEvidence = updatedEvidence;
          final updatedRetained = Map<String, PendingApproval>.from(nextRetained);
          if (sanitizeRevokedRetainedApprovals(updatedRetained, nextEvidence)) {
            nextRetained = updatedRetained;
          }
        }
      }
      if (parsed is ApprovalItem && parsed.pendingId.isNotEmpty) {
        if (parsed.status == ConfirmationStatus.pending) {
          if (!synced.isApprovalTerminal(parsed.pendingId)) {
            nextEvidence = Map<String, ApprovalEvidence>.from(nextEvidence);
            final prev = nextEvidence[parsed.pendingId];
            nextEvidence[parsed.pendingId] =
                (prev ?? ApprovalEvidence(pendingId: parsed.pendingId))
                    .copyWith(
              threadId: threadId,
              anchorItemId: nextLiveAnchorId(prev, parsed.id),
              anchorIsLive: true,
              observedDomain: parsed.domain,
              suspended: false,
            );
            if (nextRetained.containsKey(parsed.pendingId)) {
              nextRetained = Map<String, PendingApproval>.from(nextRetained)
                ..remove(parsed.pendingId);
            }
          } else {
            // Never allow a late stale PENDING update to downgrade a terminal row.
            if (isCurrent) {
              nextItems = normalizeTerminalApprovalRows(nextItems, nextEvidence);
            }
            if (followed != null) {
              nextFollowed = <String, List<ConversationItem>>{
                ...nextFollowed,
                threadId: normalizeTerminalApprovalRows(
                  nextFollowed[threadId]!,
                  nextEvidence,
                ),
              };
            }
          }
        } else {
          nextEvidence = Map<String, ApprovalEvidence>.from(nextEvidence);
          nextEvidence[parsed.pendingId] =
              (nextEvidence[parsed.pendingId] ??
                      ApprovalEvidence(pendingId: parsed.pendingId))
                  .markTerminal(
            threadId: threadId,
            anchorItemId: parsed.id,
            status: parsed.status,
          );
          if (isCurrent) {
            nextItems = normalizeTerminalApprovalRows(nextItems, nextEvidence);
          }
          if (followed != null) {
            nextFollowed = <String, List<ConversationItem>>{
              ...nextFollowed,
              threadId: normalizeTerminalApprovalRows(
                nextFollowed[threadId]!,
                nextEvidence,
              ),
            };
          }
          if (nextReverse.containsKey(parsed.pendingId)) {
            nextReverse = Map<String, ApprovalRequest>.from(nextReverse)
              ..remove(parsed.pendingId);
          }
          if (nextRetained.containsKey(parsed.pendingId)) {
            nextRetained = Map<String, PendingApproval>.from(nextRetained)
              ..remove(parsed.pendingId);
          }
          if (nextDismissed.contains(parsed.pendingId)) {
            nextDismissed = Set<String>.from(nextDismissed)
              ..remove(parsed.pendingId);
          }
          if (nextResponding.contains(parsed.pendingId)) {
            nextResponding = Set<String>.from(nextResponding)
              ..remove(parsed.pendingId);
          }
        }
      }
    }
  }

  return synced
      .copyWith(
        items: nextItems,
        followedThreads: nextFollowed,
        historicalItemIds: nextHistorical,
        folded: nextFolded,
        approvalEvidence: nextEvidence,
        reverseApprovals: nextReverse,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withSyncedApprovalEvidence();
}

List<ConversationItem> _upsertItem(
  List<ConversationItem> rows,
  ConversationItem item,
) {
  final index = rows.indexWhere((ConversationItem e) => e.id == item.id);
  if (index < 0) return <ConversationItem>[...rows, item];
  final next = List<ConversationItem>.from(rows);
  next[index] = item;
  return next;
}

List<ConversationItem> _applyDelta(
  List<ConversationItem> rows,
  int itemId,
  String delta,
) {
  final index = rows.indexWhere((ConversationItem e) => e.id == itemId);
  if (index < 0) return rows;
  final target = rows[index];
  if (target is! MessageItem) return rows;
  final next = List<ConversationItem>.from(rows);
  next[index] = target.appendDelta(delta);
  return next;
}

List<ConversationItem> _moveItem(
  List<ConversationItem> rows,
  int itemId,
  int? beforeItemId,
) {
  final rowIndex = rows.indexWhere((ConversationItem e) => e.id == itemId);
  if (rowIndex < 0 || beforeItemId == itemId) return rows;
  if (beforeItemId != null &&
      !rows.any((ConversationItem e) => e.id == beforeItemId)) {
    return rows;
  }
  final moving = rows[rowIndex];
  final remaining = rows.where((ConversationItem e) => e.id != itemId).toList();
  final insertIndex = beforeItemId == null
      ? remaining.length
      : remaining.indexWhere((ConversationItem e) => e.id == beforeItemId);
  if (insertIndex < 0) return rows;
  remaining.insert(insertIndex, moving);
  return remaining;
}
