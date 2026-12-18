import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import 'bothy_state.dart';

/// Pure Protocol v3 reducer applying one server notification without mutating [state].
BothyState applyNotificationToState(
  BothyState state,
  JsonRpcNotification notification,
) {
  final params = asJsonMap(notification.params);
  return switch (notification.method) {
    'server/features' => state.copyWith(
        features: asJsonList(params['features']).map((Object? e) => '$e').toSet(),
      ),
    'config/changed' => _applyConfigChanged(state, params),
    'session/summary/updated' => _applySessionSummaryUpdated(state, params),
    'turn/started' => _applyTurnStarted(state, params),
    'turn/completed' => _applyTurnCompleted(state, params),
    'turn/failed' => _applyTurnFailed(state, params),
    'item/started' ||
    'item/updated' ||
    'item/completed' =>
      _applyItemUpsert(state, params),
    'item/delta' => _applyItemDelta(state, params),
    'item/invalidated' => _applyItemInvalidated(state, params),
    'usage/updated' => _applyUsageUpdated(state, params),
    'approval/resolved' =>
      _applyApprovalResolved(state, ApprovalResolved.fromJson(params)),
    'question/asked' => _applyQuestionAsked(state, QuestionAsked.fromJson(params)),
    'interaction/requested' => _applyInteractionRequested(state, params),
    'interaction/resolved' => _applyInteractionResolved(state, params),
    _ => state,
  };
}

String? sessionIdOfNotification(JsonRpcNotification notification) {
  final params = asJsonMap(notification.params);
  final sid = params['sessionId']?.toString();
  return (sid == null || sid.isEmpty) ? null : sid;
}

BothyState _applyConfigChanged(BothyState state, Map<String, Object?> params) {
  final raw = params['snapshot'];
  if (raw is! Map<Object?, Object?>) return state;
  return state.copyWith(config: ConfigSnapshotDto.fromJson(asJsonMap(raw)));
}

BothyState _applySessionSummaryUpdated(
  BothyState state,
  Map<String, Object?> params,
) {
  final raw = params['summary'];
  if (raw is! Map<Object?, Object?>) return state;
  final updated = SessionSummary.fromJson(asJsonMap(raw));
  final nextSessions = <SessionSummary>[
    for (final s in state.sessions)
      if (s.sessionId == updated.sessionId) updated else s,
  ];
  if (!nextSessions.any((SessionSummary s) => s.sessionId == updated.sessionId)) {
    nextSessions.insert(0, updated);
  }
  final seq = asInt(params['cursorSeq']);
  final nextCursors = seq != null
      ? <String, int>{...state.sessionCursorSeqs, updated.sessionId: seq}
      : state.sessionCursorSeqs;
  return state.copyWith(
    sessions: nextSessions,
    sessionCursorSeqs: nextCursors,
  );
}

BothyState _applyTurnStarted(BothyState state, Map<String, Object?> params) {
  final sessionId = params['sessionId']?.toString() ?? '';
  final turnId = params['turnId']?.toString() ?? '';
  if (sessionId.isEmpty) return state;
  final nextRunning = <String, String>{...state.runningThreads, sessionId: turnId};
  final isFocused = sessionId == state.focusedSessionId;
  return state.copyWith(
    runningThreads: nextRunning,
    isRunning: isFocused ? true : state.isRunning,
    activity: isFocused ? RunActivity.thinking : state.activity,
    runStartedAtEpochMillis: isFocused
        ? DateTime.now().millisecondsSinceEpoch
        : state.runStartedAtEpochMillis,
  );
}

BothyState _applyTurnCompleted(BothyState state, Map<String, Object?> params) {
  final sessionId = params['sessionId']?.toString() ?? '';
  if (sessionId.isEmpty) return state;
  final nextRunning = Map<String, String>.from(state.runningThreads)
    ..remove(sessionId);
  final isFocused = sessionId == state.focusedSessionId;
  return state.copyWith(
    runningThreads: nextRunning,
    isRunning: isFocused ? false : state.isRunning,
    activity: isFocused ? RunActivity.idle : state.activity,
    activityTool: isFocused ? '' : state.activityTool,
    clearRunStartedAt: isFocused,
  );
}

BothyState _applyTurnFailed(BothyState state, Map<String, Object?> params) {
  final sessionId = params['sessionId']?.toString() ?? '';
  final message = params['errorMessage']?.toString() ?? 'Turn failed.';
  if (sessionId.isEmpty) return state;
  final nextRunning = Map<String, String>.from(state.runningThreads)
    ..remove(sessionId);
  final isFocused = sessionId == state.focusedSessionId;
  final nextItems = isFocused
      ? <ConversationItem>[
          ...state.items,
          MessageItem(
            id: stableItemIntId('err:${params['turnId']}:${state.items.length}'),
            role: TranscriptRole.error,
            content: message,
            isFinal: true,
            turnId: params['turnId']?.toString(),
          ),
        ]
      : state.items;
  return state.copyWith(
    runningThreads: nextRunning,
    items: nextItems,
    isRunning: isFocused ? false : state.isRunning,
    activity: isFocused ? RunActivity.idle : state.activity,
    clearRunStartedAt: isFocused,
  );
}

BothyState _applyItemUpsert(BothyState state, Map<String, Object?> params) {
  final sessionId = params['sessionId']?.toString() ?? '';
  if (sessionId != state.focusedSessionId) return state;
  final rawItem = params['item'];
  if (rawItem is! Map<Object?, Object?>) return state;
  final item = ConversationItem.fromJson(asJsonMap(rawItem));
  final nextItems = List<ConversationItem>.from(state.items);
  final idx = nextItems.indexWhere(
    (ConversationItem existing) =>
        (item.rawItemId.isNotEmpty && existing.rawItemId == item.rawItemId) ||
        existing.id == item.id,
  );
  if (idx >= 0) {
    nextItems[idx] = item;
  } else {
    nextItems.add(item);
  }
  final seq = asInt(params['cursorSeq']);
  final nextCursors = seq != null
      ? <String, int>{...state.sessionCursorSeqs, sessionId: seq}
      : state.sessionCursorSeqs;
  final nextTool = item is ToolCallItem && item.status == ToolCallStatus.running
      ? item.toolName
      : state.activityTool;
  final nextActivity = item is ToolCallItem && item.status == ToolCallStatus.running
      ? RunActivity.runningTool
      : state.activity;
  return state.copyWith(
    items: nextItems,
    sessionCursorSeqs: nextCursors,
    activity: nextActivity,
    activityTool: nextTool,
  );
}

BothyState _applyItemDelta(BothyState state, Map<String, Object?> params) {
  final sessionId = params['sessionId']?.toString() ?? '';
  if (sessionId != state.focusedSessionId) return state;
  final rawItemId = params['itemId']?.toString() ?? '';
  final delta = params['text']?.toString() ?? '';
  if (rawItemId.isEmpty || delta.isEmpty) return state;
  final intId = stableItemIntId(rawItemId);
  final nextItems = List<ConversationItem>.from(state.items);
  final idx = nextItems.indexWhere(
    (ConversationItem i) => i.rawItemId == rawItemId || i.id == intId,
  );
  if (idx >= 0 && nextItems[idx] is MessageItem) {
    nextItems[idx] = (nextItems[idx] as MessageItem).appendDelta(delta);
  } else if (idx < 0) {
    nextItems.add(
      MessageItem(
        id: intId,
        rawItemId: rawItemId,
        role: TranscriptRole.assistant,
        content: delta,
        turnId: params['turnId']?.toString(),
      ),
    );
  }
  return state.copyWith(items: nextItems, activity: RunActivity.working);
}

BothyState _applyItemInvalidated(
  BothyState state,
  Map<String, Object?> params,
) {
  final sessionId = params['sessionId']?.toString() ?? '';
  if (sessionId != state.focusedSessionId) return state;
  final invalidIds =
      asJsonList(params['itemIds']).map((Object? e) => '$e').toSet();
  if (invalidIds.isEmpty) return state;
  final nextItems = state.items
      .where((ConversationItem i) => !invalidIds.contains(i.rawItemId))
      .toList();
  return state.copyWith(items: nextItems);
}

BothyState _applyUsageUpdated(BothyState state, Map<String, Object?> params) {
  final sessionId = params['sessionId']?.toString() ?? '';
  if (sessionId != state.focusedSessionId) return state;
  final usage = asJsonMap(params['usage']);
  final input = asInt(usage['inputTokens']) ?? 0;
  final output = asInt(usage['outputTokens']) ?? 0;
  final reasoning = asInt(usage['reasoningTokens']) ?? 0;
  final cacheRead = asInt(usage['cacheReadTokens']) ?? 0;
  final cacheWrite = asInt(usage['cacheWriteTokens']) ?? 0;
  return state.copyWith(
    tokenUsage: TokenUsageState(
      requestCount: state.tokenUsage.requestCount + 1,
      inputTokens: input,
      outputTokens: output,
      reasoningTokens: reasoning,
      totalTokens: input + output,
      cachedInputTokens: cacheRead,
      cacheWriteTokens: cacheWrite,
    ),
    usageRevision: state.usageRevision + 1,
  );
}

BothyState _applyApprovalResolved(
  BothyState state,
  ApprovalResolved resolved,
) {
  final nextReverse = Map<String, ApprovalRequest>.from(state.reverseApprovals)
    ..remove(resolved.approvalId);
  final nextDismissed = Set<String>.from(state.dismissedApprovalIds)
    ..remove(resolved.approvalId);
  final nextResponding = Set<String>.from(state.respondingApprovalIds)
    ..remove(resolved.approvalId);
  final nextEvidence = Map<String, ApprovalEvidence>.from(state.approvalEvidence)
    ..[resolved.approvalId] = (state.approvalEvidence[resolved.approvalId] ??
            ApprovalEvidence(pendingId: resolved.approvalId))
        .markTerminal(threadId: resolved.sessionId, status: resolved.status);
  return state.copyWith(
    reverseApprovals: nextReverse,
    dismissedApprovalIds: nextDismissed,
    respondingApprovalIds: nextResponding,
    approvalEvidence: nextEvidence,
  );
}

BothyState _applyQuestionAsked(BothyState state, QuestionAsked question) {
  final next = state.pendingQuestions
      .where((QuestionAsked q) => q.questionId != question.questionId)
      .toList()
    ..add(question);
  return state.copyWith(pendingQuestions: next);
}

BothyState _applyInteractionRequested(
  BothyState state,
  Map<String, Object?> params,
) {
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
}

BothyState _applyInteractionResolved(
  BothyState state,
  Map<String, Object?> params,
) {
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
}
