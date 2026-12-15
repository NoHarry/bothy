import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import 'bothy_state.dart';

/// Applies a single [StateSection] snapshot to [state].
BothyState applySectionToState(BothyState state, StateSection section) {
  return switch (section) {
    RunSection() => _applyRunSection(state, section),
    ModelSection() => state.copyWith(
        providerLabel: section.providerLabel,
        stream: section.stream,
        streamStateUncertain: false,
        simulated: section.simulated,
        configSource: section.configSource,
        confirmationMode: section.confirmationMode,
        configEditor: section.configEditor,
      ),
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
      final changed = ThreadListResult.fromJson(params);
      final switched = changed.activeThreadId != state.activeThreadId;
      var nextReverse = state.reverseApprovals;
      var nextSuspended = state.suspendedApprovalIds;
      var nextAmbiguous = state.ambiguousApprovalIds;
      var nextRetained = state.retainedPendingApprovals;
      var nextDismissed = state.dismissedApprovalIds;
      var nextResponding = state.respondingApprovalIds;
      if (switched) {
        final dropped = <String>{};
        if (nextReverse.isNotEmpty) {
          nextReverse = Map<String, ApprovalRequest>.from(nextReverse)
            ..removeWhere((String id, ApprovalRequest req) {
              final keep = req.threadId == changed.activeThreadId ||
                  state.followedThreads.containsKey(req.threadId);
              if (!keep) dropped.add(id);
              return !keep;
            });
        }
        if (nextRetained.isNotEmpty) {
          nextRetained = Map<String, PendingApproval>.from(nextRetained)
            ..removeWhere((String id, PendingApproval pending) {
              final keep = pending.threadId == changed.activeThreadId ||
                  state.followedThreads.containsKey(pending.threadId);
              if (!keep) dropped.add(id);
              return !keep;
            });
        }
        if (dropped.isNotEmpty) {
          nextSuspended = Set<String>.from(nextSuspended)..removeAll(dropped);
          nextAmbiguous = Set<String>.from(nextAmbiguous)..removeAll(dropped);
          nextDismissed = Set<String>.from(nextDismissed)..removeAll(dropped);
          nextResponding = Set<String>.from(nextResponding)..removeAll(dropped);
        }
      }
      return state
          .copyWith(
            sessions: changed.threads,
            sessionsLoading: changed.loading,
            activeThreadId: changed.activeThreadId,
            items: switched ? const <ConversationItem>[] : state.items,
            folded: switched ? const <int, bool>{} : state.folded,
            reverseApprovals: nextReverse,
            suspendedApprovalIds: nextSuspended,
            ambiguousApprovalIds: nextAmbiguous,
            retainedPendingApprovals: nextRetained,
            dismissedApprovalIds: nextDismissed,
            respondingApprovalIds: nextResponding,
          )
          .withLatchedAmbiguity();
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

/// Prepends an older transcript page in server order, replaying concurrent notifications
/// including cross-boundary `item/moved` events (exact parity with Kotlin `ServerState.withOlderPage`).
BothyState applyOlderPageToState(
  BothyState state,
  ThreadSnapshot page,
  List<JsonRpcNotification> missed,
) {
  final isCurrent = page.threadId == state.activeThreadId;
  final current = isCurrent ? state.items : state.followedThreads[page.threadId];
  if (current == null) return state;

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
      positioned = applyItemEvent(
        positioned,
        notification,
        asJsonMap(notification.params),
      );
    }
  }

  final nextFollowed =
      Map<String, List<ConversationItem>>.from(state.followedThreads);
  if (nextFollowed.containsKey(page.threadId)) {
    nextFollowed[page.threadId] = positioned;
  }

  // Reconcile explicit terminal ApprovalItems revealed by the older page
  // (never infer terminalization from absence in an older page, and never
  // unsuspend approvals from historical older rows).
  final revealedTerminalIds = <String>{};
  final presentPendingIds = <String>{};
  for (final item in positioned) {
    if (item is ApprovalItem && item.pendingId.isNotEmpty) {
      if (item.status != ConfirmationStatus.pending) {
        revealedTerminalIds.add(item.pendingId);
      } else {
        presentPendingIds.add(item.pendingId);
      }
    }
  }
  final nextTerminal = <String>{
    ...state.terminalApprovalIds,
    ...revealedTerminalIds,
  };
  final nextReverse = Map<String, ApprovalRequest>.from(state.reverseApprovals)
    ..removeWhere((String id, _) => nextTerminal.contains(id));
  final nextSuspended = Set<String>.from(state.suspendedApprovalIds)
    ..removeAll(nextTerminal);
  final nextAmbiguous = Set<String>.from(state.ambiguousApprovalIds)
    ..removeAll(nextTerminal);
  final nextRetained =
      Map<String, PendingApproval>.from(state.retainedPendingApprovals)
        ..removeWhere(
          (String id, _) =>
              nextTerminal.contains(id) || presentPendingIds.contains(id),
        );
  final nextDismissed = Set<String>.from(state.dismissedApprovalIds)
    ..removeAll(nextTerminal);
  final nextResponding = Set<String>.from(state.respondingApprovalIds)
    ..removeAll(nextTerminal);

  return state
      .copyWith(
        items: isCurrent ? positioned : state.items,
        followedThreads: nextFollowed,
        threadHasOlder: <String, bool>{
          ...state.threadHasOlder,
          page.threadId: page.hasOlder,
        },
        reverseApprovals: nextReverse,
        terminalApprovalIds: nextTerminal,
        suspendedApprovalIds: nextSuspended,
        ambiguousApprovalIds: nextAmbiguous,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withLatchedAmbiguity();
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

  // Capture any removed item(s) BEFORE mutating the transcript so removed
  // ConfirmationItem/ApprovalItem rows can invalidate orphaned reverse requests.
  final removedItems = <ConversationItem>[];
  if (notification.method == 'item/removed') {
    final removedId = asInt(params['itemId']);
    if (removedId != null) {
      final sourceRows = isCurrent ? state.items : followed!;
      for (final row in sourceRows) {
        if (row.id == removedId) {
          removedItems.add(row);
        }
      }
    }
  }

  final nextItems =
      isCurrent ? applyItemEvent(state.items, notification, params) : state.items;
  final nextFollowed = followed != null
      ? <String, List<ConversationItem>>{
          ...state.followedThreads,
          threadId: applyItemEvent(followed, notification, params),
        }
      : state.followedThreads;

  var nextFolded = state.folded;
  var nextReverse = state.reverseApprovals;
  var nextTerminal = state.terminalApprovalIds;
  var nextSuspended = state.suspendedApprovalIds;
  var nextAmbiguous = state.ambiguousApprovalIds;
  var nextRetained = state.retainedPendingApprovals;
  var nextDismissed = state.dismissedApprovalIds;
  var nextResponding = state.respondingApprovalIds;
  if (notification.method == 'item/removed') {
    final removedId = asInt(params['itemId']);
    if (removedId != null && state.folded.containsKey(removedId)) {
      nextFolded = Map<int, bool>.from(state.folded)..remove(removedId);
    }
    final remainingRows = isCurrent ? nextItems : nextFollowed[threadId]!;
    for (final removed in removedItems) {
      if (removed is ApprovalItem &&
          removed.pendingId.isNotEmpty &&
          !nextTerminal.contains(removed.pendingId)) {
        final hasOtherActiveRow = remainingRows.any(
          (ConversationItem row) =>
              row is ApprovalItem &&
              row.pendingId == removed.pendingId &&
              row.status == ConfirmationStatus.pending,
        );
        if (!hasOtherActiveRow) {
          if (!nextSuspended.contains(removed.pendingId)) {
            nextSuspended = <String>{...nextSuspended, removed.pendingId};
          }
          if (nextRetained.containsKey(removed.pendingId)) {
            nextRetained = Map<String, PendingApproval>.from(nextRetained)
              ..remove(removed.pendingId);
          }
          if (nextDismissed.contains(removed.pendingId)) {
            nextDismissed = Set<String>.from(nextDismissed)
              ..remove(removed.pendingId);
          }
          if (nextResponding.contains(removed.pendingId)) {
            nextResponding = Set<String>.from(nextResponding)
              ..remove(removed.pendingId);
          }
        }
      }
    }
    if (removedId != null && nextRetained.isNotEmpty) {
      final matchingRetainedIds = <String>[
        for (final entry in nextRetained.entries)
          if (entry.value.itemId == removedId &&
              (entry.value.threadId.isEmpty || entry.value.threadId == threadId))
            entry.key,
      ];
      if (matchingRetainedIds.isNotEmpty) {
        nextRetained = Map<String, PendingApproval>.from(nextRetained);
        nextSuspended = Set<String>.from(nextSuspended);
        nextDismissed = Set<String>.from(nextDismissed);
        nextResponding = Set<String>.from(nextResponding);
        for (final pendingId in matchingRetainedIds) {
          nextRetained.remove(pendingId);
          if (!nextTerminal.contains(pendingId)) {
            nextSuspended.add(pendingId);
          }
          nextDismissed.remove(pendingId);
          nextResponding.remove(pendingId);
        }
      }
    }
  } else if (notification.method == 'item/started' ||
      notification.method == 'item/updated') {
    final rawItem = params['item'];
    if (rawItem is Map<Object?, Object?>) {
      final parsed = ConversationItem.fromJson(asJsonMap(rawItem));
      if (parsed is ApprovalItem) {
        if (parsed.status == ConfirmationStatus.pending) {
          if (nextSuspended.contains(parsed.pendingId)) {
            nextSuspended = Set<String>.from(nextSuspended)
              ..remove(parsed.pendingId);
          }
          if (nextRetained.containsKey(parsed.pendingId)) {
            nextRetained = Map<String, PendingApproval>.from(nextRetained)
              ..remove(parsed.pendingId);
          }
        } else {
          if (!nextTerminal.contains(parsed.pendingId)) {
            nextTerminal = <String>{...nextTerminal, parsed.pendingId};
          }
          if (nextReverse.containsKey(parsed.pendingId)) {
            nextReverse = Map<String, ApprovalRequest>.from(nextReverse)
              ..remove(parsed.pendingId);
          }
          if (nextSuspended.contains(parsed.pendingId)) {
            nextSuspended = Set<String>.from(nextSuspended)
              ..remove(parsed.pendingId);
          }
          if (nextAmbiguous.contains(parsed.pendingId)) {
            nextAmbiguous = Set<String>.from(nextAmbiguous)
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
  return state
      .copyWith(
        items: nextItems,
        followedThreads: nextFollowed,
        folded: nextFolded,
        reverseApprovals: nextReverse,
        terminalApprovalIds: nextTerminal,
        suspendedApprovalIds: nextSuspended,
        ambiguousApprovalIds: nextAmbiguous,
        retainedPendingApprovals: nextRetained,
        dismissedApprovalIds: nextDismissed,
        respondingApprovalIds: nextResponding,
      )
      .withLatchedAmbiguity();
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
