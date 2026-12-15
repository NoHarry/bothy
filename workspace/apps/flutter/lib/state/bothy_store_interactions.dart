part of 'bothy_store.dart';

// A recovery can still check its own approval after losing thread-wide freshness.
class _ApprovalRecoveryTarget {
  _ApprovalRecoveryTarget(BothyStore store, this.threadId, this.pendingId)
      : seq = ++store._threadReadSeq,
        epochBefore = store._selectionEpoch,
        evidence = store._state.approvalEvidence[pendingId],
        reverse = store._state.reverseApprovals[pendingId] {
    rows = _targetRows(store._state);
  }

  final String threadId;
  final String pendingId;
  final int seq;
  final int epochBefore;
  final ApprovalEvidence? evidence;
  final ApprovalRequest? reverse;
  late List<ConversationItem> rows;

  bool isCurrent(BothyStore store, ThreadSnapshot snapshot) =>
      epochBefore == store._selectionEpoch &&
      snapshot.threadId == threadId &&
      identical(store._latestApprovalRecovery[pendingId], this) &&
      matches(store._state);

  bool matches(BothyState state) =>
      state.approvalEvidence[pendingId] == evidence &&
      identical(state.reverseApprovals[pendingId], reverse) &&
      listEquals(rows, _targetRows(state));

  // Paging can add historical copies. Only live row identity and relative
  // order matter, including a live replacement with identical fields.
  List<ConversationItem> _targetRows(BothyState state) {
    final items = threadId == state.activeThreadId
        ? state.items
        : state.followedThreads[threadId] ?? const <ConversationItem>[];
    return [
      for (final row in items)
        if (!state.isHistoricalItem(threadId, row.id) &&
            (row is ApprovalItem && row.pendingId == pendingId ||
                row is ToolCallItem &&
                    evidenceTracksToolItem(
                      evidence,
                      toolItemId: row.id,
                      toolCallId: row.toolCallId,
                    )))
          row,
    ];
  }
}

/// Approval, question, and MCP elicitation lifecycle extensions on [BothyStore].
extension BothyStoreInteractions on BothyStore {
  /// Hides the approval sheet while keeping the approval pending in the banner (NEVER approves!).
  void dismissApprovalModal(String pendingId) {
    if (_state.dismissedApprovalIds.contains(pendingId)) return;
    _state = _state.copyWith(
      dismissedApprovalIds: <String>{..._state.dismissedApprovalIds, pendingId},
    );
    _notifyNow();
  }

  void reopenApprovalModal(String pendingId) {
    if (!_state.dismissedApprovalIds.contains(pendingId)) return;
    final next = Set<String>.from(_state.dismissedApprovalIds)..remove(pendingId);
    _state = _state.copyWith(dismissedApprovalIds: next);
    _notifyNow();
  }

  /// Explicitly approves or denies [pendingId], routing to reverse RPC or fallback `approval/respond`.
  ///
  /// Refuses to approve when tool attribution is missing or ambiguous, never optimistically
  /// synthesizes `approved` or `denied`, retains the [ReverseRpcResponder] on send failure so
  /// fallback explicitly settles it without orphaning waiters, and runs bounded recovery if
  /// `approval/resolved` never arrives.
  Future<bool> decideApproval(
    String pendingId,
    ApprovalDecision decision, {
    int? expectedGeneration,
  }) async {
    if (_disposed || !_state.connected) return false;
    final generation = _connectGeneration;
    if (expectedGeneration != null && expectedGeneration != generation) {
      return false;
    }
    if (_state.isApprovalTerminal(pendingId)) return false;
    if (_state.respondingApprovalIds.contains(pendingId)) return false;
    final approval = _state.pendingApprovalById(pendingId);
    if (approval == null) return false;
    if (decision == ApprovalDecision.approve && !approval.hasEssentialContext) {
      _recordActionError(
        'Approval context is incomplete or ambiguous; cannot approve.',
      );
      return false;
    }

    final attemptToken = ++_decisionAttemptSeq;
    _activeDecisionAttempt[pendingId] = attemptToken;
    _state = _state.copyWith(
      respondingApprovalIds: <String>{..._state.respondingApprovalIds, pendingId},
    );
    _notifyNow();

    void onSendFailed(Object error) {
      if (_disposed ||
          generation != _connectGeneration ||
          _activeDecisionAttempt[pendingId] != attemptToken) {
        return;
      }
      _activeDecisionAttempt.remove(pendingId);
      final nextResponding = Set<String>.from(_state.respondingApprovalIds)
        ..remove(pendingId);
      _recordActionError(_describeError(error), notify: false);
      _state = _state.copyWith(respondingApprovalIds: nextResponding);
      _notifyNow();
    }

    final handle = _approvalHandles[pendingId];
    if (handle != null &&
        handle.generation == generation &&
        !handle.responder.isSettled &&
        !handle.reverseReplyFailed) {
      try {
        await handle.responder.respondResult(
          <String, Object?>{'decision': decision.wire},
        );
        if (handle.responder.isSettled &&
            identical(_approvalHandles[pendingId], handle)) {
          _approvalHandles.remove(pendingId);
        }
        if (!_disposed && generation == _connectGeneration) {
          _startApprovalRecoveryTimer(
            generation, pendingId, approval.threadId, attemptToken,
          );
          return true;
        }
        return false;
      } catch (error) {
        handle.reverseReplyFailed = true;
        if (handle.responder.isSettled &&
            identical(_approvalHandles[pendingId], handle)) {
          _approvalHandles.remove(pendingId);
        }
        onSendFailed(error);
        return false;
      }
    }

    try {
      await _requireClient()
          .respondApproval(pendingId: pendingId, decision: decision);
      if (handle != null &&
          handle.generation == generation &&
          !handle.responder.isSettled) {
        await _settleOrRecoverReverseResponder(
          generation: generation,
          responder: handle.responder,
          code: JsonRpcErrorCodes.notInitialized,
          message: 'Resolved via approval/respond fallback.',
          pendingId: pendingId,
          handle: handle,
        );
      }
      if (!_disposed && generation == _connectGeneration && _state.connected) {
        _startApprovalRecoveryTimer(
          generation, pendingId, approval.threadId, attemptToken,
        );
        return true;
      }
      return false;
    } catch (error) {
      onSendFailed(error);
      return false;
    }
  }

  Future<bool> answerQuestion(UserQuestion question, String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty) return false;
    return _guardAction(
      () => _requireClient().answerQuestion(question: question, text: trimmed),
    );
  }

  void dismissInteractionModal(String interactionId) {
    if (_state.dismissedInteractionIds.contains(interactionId)) return;
    _state = _state.copyWith(
      dismissedInteractionIds: <String>{
        ..._state.dismissedInteractionIds,
        interactionId,
      },
    );
    _notifyNow();
  }

  void reopenInteractionModal(String interactionId) {
    if (!_state.dismissedInteractionIds.contains(interactionId)) return;
    final next = Set<String>.from(_state.dismissedInteractionIds)
      ..remove(interactionId);
    _state = _state.copyWith(dismissedInteractionIds: next);
    _notifyNow();
  }

  Future<bool> respondInteraction(
    String interactionId,
    InteractionResponse response,
  ) =>
      _guardAction(() async {
        await _requireClient().respondInteraction(
          interactionId: interactionId,
          response: response,
        );
        if (_disposed) return;
        final nextList = _state.pendingInteractions
            .where((InteractionRequest r) => r.interactionId != interactionId)
            .toList();
        final nextDismissed = Set<String>.from(_state.dismissedInteractionIds)
          ..remove(interactionId);
        _state = _state.copyWith(
          pendingInteractions: nextList,
          dismissedInteractionIds: nextDismissed,
        );
        _notifyNow();
      });

  void _onReverseApproval(
    int generation,
    ApprovalRequest request,
    ReverseRpcResponder responder,
  ) {
    if (_disposed || generation != _connectGeneration) {
      unawaited(
        _settleOrRecoverReverseResponder(
          generation: generation,
          responder: responder,
          code: JsonRpcErrorCodes.rejected,
          message: 'Stale connection generation.',
        ),
      );
      return;
    }
    if (_state.isApprovalTerminal(request.pendingId)) {
      unawaited(
        _settleOrRecoverReverseResponder(
          generation: generation,
          responder: responder,
          code: JsonRpcErrorCodes.rejected,
          message: 'Approval already resolved.',
        ),
      );
      return;
    }
    if (_state.connected &&
        request.threadId.isNotEmpty &&
        request.threadId != _state.activeThreadId &&
        !_state.followedThreads.containsKey(request.threadId)) {
      unawaited(
        _settleOrRecoverReverseResponder(
          generation: generation,
          responder: responder,
          code: JsonRpcErrorCodes.rejected,
          message: 'Approval thread is not active.',
        ),
      );
      return;
    }

    final previous = _approvalHandles[request.pendingId];
    if (previous != null && !previous.responder.isSettled) {
      unawaited(
        _settleOrRecoverReverseResponder(
          generation: previous.generation,
          responder: previous.responder,
          code: JsonRpcErrorCodes.rejected,
          message: 'Superseded by newer approval request.',
        ),
      );
    }
    _approvalHandles[request.pendingId] = _PendingReverseApproval(
      generation: generation,
      request: request,
      responder: responder,
    );

    final synced = _state.withSyncedApprovalEvidence();
    final nextReverse =
        Map<String, ApprovalRequest>.from(synced.reverseApprovals)
          ..[request.pendingId] = request;
    final nextEvidence =
        Map<String, ApprovalEvidence>.from(synced.approvalEvidence);
    final effectiveThreadId = request.threadId.isEmpty
        ? synced.activeThreadId
        : request.threadId;
    final existingEv = nextEvidence[request.pendingId];
    final requestItemId = request.itemId != 0 ? request.itemId : null;
    final nextReverseItemId = requestItemId ?? existingEv?.reverseItemId;
    final replacingDifferentHistoricalAnchor = existingEv != null &&
        !existingEv.terminal &&
        existingEv.liveAnchorItemId == null &&
        requestItemId != null &&
        existingEv.anchorItemId != null &&
        existingEv.anchorItemId != requestItemId;

    // Determine exact tool call attribution on arrival so an earlier complete
    // reverse request can never supply arguments to a later replacement call.
    final threadRows =
        (effectiveThreadId.isEmpty || effectiveThreadId == synced.activeThreadId)
            ? synced.items
            : synced.followedThreads[effectiveThreadId];
    final histIds = synced.historicalItemIdsForThread(effectiveThreadId);
    final liveAnchorIdx = findApprovalAnchorIndex(
      threadRows,
      request.pendingId,
      historicalItemIds: histIds,
      liveAnchorItemId: existingEv?.liveAnchorItemId,
      reverseItemId: nextReverseItemId,
    );
    ToolCallItem? arrivalLiveCall;
    if (threadRows != null &&
        liveAnchorIdx >= 0 &&
        !histIds.contains(threadRows[liveAnchorIdx].id) &&
        existingEv?.staleTranscriptBlocked != true) {
      final corr = correlatePrecedingToolCall(
        threadRows,
        approvalIndex: liveAnchorIdx,
      );
      if (!corr.ambiguous &&
          corr.matched != null &&
          !histIds.contains(corr.matched!.id)) {
        arrivalLiveCall = corr.matched;
      }
    }
    String? boundToolCallId;
    int? boundToolItemId;
    if (arrivalLiveCall != null) {
      boundToolCallId = hasToolCallId(arrivalLiveCall.toolCallId)
          ? arrivalLiveCall.toolCallId
          : null;
      boundToolItemId = arrivalLiveCall.id;
    } else if (!replacingDifferentHistoricalAnchor &&
        existingEv != null &&
        !existingEv.toolObservationRevoked) {
      boundToolCallId = hasToolCallId(existingEv.observedToolCallId)
          ? existingEv.observedToolCallId
          : null;
      boundToolItemId = existingEv.observedToolItemId;
    }
    final requestHasCompleteContext = request.toolName.trim().isNotEmpty &&
        hasValidApprovalArguments(request.argumentsJson);

    // Preserve ALL existing live safety evidence (observed live tool/args,
    // ambiguity, suspension, live anchorItemId). Reverse RPC ALONE NEVER clears
    // `suspended` and NEVER discards retained live transcript context, while an
    // explicit nonzero `request.itemId` overrides a different historical anchor.
    if (existingEv == null) {
      nextEvidence[request.pendingId] = ApprovalEvidence(
        pendingId: request.pendingId,
        threadId: effectiveThreadId,
        anchorItemId: requestItemId,
        reverseItemId: requestItemId,
        reverseBoundToolItemId: boundToolItemId,
        reverseBoundToolCallId: boundToolCallId,
        observedDomain: request.domain,
      );
    } else if (!existingEv.terminal) {
      final nextAnchorId = existingEv.liveAnchorItemId ??
          requestItemId ??
          existingEv.anchorItemId;
      final clearHistoricalTool =
          replacingDifferentHistoricalAnchor && !existingEv.observedToolFromLive;
      final nextRevoked = existingEv.toolObservationRevoked &&
          !(requestHasCompleteContext && arrivalLiveCall == null);
      nextEvidence[request.pendingId] = existingEv.copyWith(
        threadId: existingEv.threadId.isEmpty ? effectiveThreadId : null,
        anchorItemId: nextAnchorId,
        reverseItemId: nextReverseItemId,
        clearObservedTool: clearHistoricalTool,
        clearObservedMetadata: replacingDifferentHistoricalAnchor,
        observedDomain: request.domain,
        toolObservationRevoked: nextRevoked,
        clearReverseBinding: true,
        reverseBoundToolItemId: boundToolItemId,
        reverseBoundToolCallId: boundToolCallId,
        reverseContextInvalidated: false,
      );
    }
    final nextRetained =
        Map<String, PendingApproval>.from(synced.retainedPendingApprovals)
          ..remove(request.pendingId);
    final nextDismissed = Set<String>.from(synced.dismissedApprovalIds)
      ..remove(request.pendingId);
    _state = synced
        .copyWith(
          approvalEvidence: nextEvidence,
          reverseApprovals: nextReverse,
          retainedPendingApprovals: nextRetained,
          dismissedApprovalIds: nextDismissed,
        )
        .withSyncedApprovalEvidence();
    _bumpApprovalRevision();
    _notifyNow();
  }

  /// Attempts bounded delivery of a terminal reverse-RPC error response.
  ///
  /// Retains any tracked handle in `_approvalHandles` until `isSettled == true`
  /// or the connection closes. Bounded retry applies ONLY to definitive
  /// non-timeout send rejections; a send timeout permanently compromises the
  /// responder and closes the peer immediately so no duplicate wire response can
  /// ever be emitted. If definitive delivery still fails while the peer remains
  /// open, triggers a controlled transport close so no waiter can be orphaned.
  Future<void> _settleOrRecoverReverseResponder({
    required int generation,
    required ReverseRpcResponder responder,
    required int code,
    required String message,
    String? pendingId,
    _PendingReverseApproval? handle,
  }) async {
    const maxAttempts = 2;
    try {
      for (var attempt = 0; attempt < maxAttempts; attempt++) {
        if (responder.isSettled || responder.isCompromised) return;
        try {
          await responder.respondError(code, message);
          return;
        } catch (_) {
          if (responder.isSettled || responder.isCompromised) return;
          if (attempt + 1 < maxAttempts) {
            await Future<void>.delayed(const Duration(milliseconds: 20));
          }
        }
      }
      if (!responder.isSettled &&
          !responder.isCompromised &&
          !_disposed &&
          generation == _connectGeneration) {
        final client = _client;
        if (client != null && !client.isClosed) {
          _lastActionError =
              'Reverse approval response delivery failed; closing connection to recover.';
          await _closeSpecificClient(client);
        }
      }
    } finally {
      if (handle != null) {
        handle.terminalSettlementInProgress = false;
      }
      if (pendingId != null &&
          handle != null &&
          handle.responder.isSettled &&
          identical(_approvalHandles[pendingId], handle)) {
        _approvalHandles.remove(pendingId);
      }
    }
  }

  void _reconcileApprovalHandlesWithState() {
    for (final pendingId in _approvalHandles.keys.toList()) {
      if (!_state.reverseApprovals.containsKey(pendingId)) {
        final existing = _approvalHandles[pendingId];
        if (existing == null) continue;
        if (existing.responder.isSettled) {
          _approvalHandles.remove(pendingId);
        } else if (!existing.terminalSettlementInProgress) {
          existing.terminalSettlementInProgress = true;
          unawaited(
            _settleOrRecoverReverseResponder(
              generation: existing.generation,
              responder: existing.responder,
              code: JsonRpcErrorCodes.rejected,
              message: 'Approval already resolved.',
              pendingId: pendingId,
              handle: existing,
            ),
          );
        }
      }
    }
    for (final pendingId in _activeDecisionAttempt.keys.toList()) {
      if (!_state.respondingApprovalIds.contains(pendingId)) {
        _activeDecisionAttempt.remove(pendingId);
        _cancelApprovalRecoveryTimer(pendingId);
      }
    }
  }

  void _startApprovalRecoveryTimer(
    int generation,
    String pendingId,
    String threadId,
    int attemptToken,
  ) {
    if (_activeDecisionAttempt[pendingId] != attemptToken) return;
    _cancelApprovalRecoveryTimer(pendingId);
    _approvalRecoveryTimers[pendingId] = Timer(_approvalResponseTimeout, () {
      _approvalRecoveryTimers.remove(pendingId);
      unawaited(_recoverStuckRespondingApproval(
        generation, pendingId, threadId, attemptToken,
      ));
    });
  }

  void _cancelApprovalRecoveryTimer(String pendingId) {
    _approvalRecoveryTimers.remove(pendingId)?.cancel();
  }

  void _cancelAllApprovalRecoveryTimers() {
    for (final timer in _approvalRecoveryTimers.values) {
      timer.cancel();
    }
    _approvalRecoveryTimers.clear();
    _activeDecisionAttempt.clear();
    _latestApprovalRecovery.clear();
    _latestAppliedFreshReadSeq.clear();
  }

  void _recordFreshRead(
    ThreadSnapshot snapshot,
    int seq, {
    BothyState? beforeRefresh,
  }) {
    // Any newer read prevents thread-wide reconciliation by older reads.
    // Only supersede targets whose approval AND tool context this window covers.
    _latestAppliedFreshReadSeq[snapshot.threadId] = seq;
    for (final target in _latestApprovalRecovery.values.toList()) {
      if (target.threadId != snapshot.threadId) continue;
      final superseded =
          target.seq < seq && _snapshotCoversTarget(snapshot, target);
      if (superseded || (beforeRefresh != null && !target.matches(beforeRefresh))) {
        _latestApprovalRecovery.remove(target.pendingId);
      } else if (beforeRefresh != null) {
        // Follow freshly decoded rows only if a live update hadn't already
        // replaced the target. Subsequent live replacements still invalidate it.
        target.rows = target._targetRows(_state);
      }
    }
  }

  bool _snapshotCoversTarget(
    ThreadSnapshot snapshot,
    _ApprovalRecoveryTarget target,
  ) {
    if (!snapshot.hasOlder) return true;
    final ev = target.evidence;
    final anchorIdx = findApprovalAnchorIndex(
      snapshot.items,
      target.pendingId,
      historicalItemIds: const <int>{},
      liveAnchorItemId: ev?.liveAnchorItemId,
      reverseItemId: ev?.reverseItemId,
    );
    if (anchorIdx < 0) return false;
    final tracksObserved = ev != null &&
        !ev.toolObservationRevoked &&
        (ev.observedToolItemId != null ||
            hasToolCallId(ev.observedToolCallId));
    final tracksReverse = ev != null &&
        !ev.reverseContextInvalidated &&
        (ev.reverseBoundToolItemId != null ||
            hasToolCallId(ev.reverseBoundToolCallId));
    if (tracksObserved || tracksReverse) {
      for (var i = 0; i < anchorIdx; i++) {
        final row = snapshot.items[i];
        if (row is ToolCallItem &&
            evidenceTracksToolItem(
              ev,
              toolItemId: row.id,
              toolCallId: row.toolCallId,
            )) {
          return true;
        }
      }
      return false;
    }
    final corr = correlatePrecedingToolCall(
      snapshot.items,
      approvalIndex: anchorIdx,
    );
    return corr.matched != null || corr.ambiguous;
  }

  Future<void> _recoverStuckRespondingApproval(
    int generation,
    String pendingId,
    String threadId,
    int attemptToken,
  ) async {
    if (_disposed ||
        generation != _connectGeneration ||
        !_state.connected ||
        _activeDecisionAttempt[pendingId] != attemptToken ||
        !_state.respondingApprovalIds.contains(pendingId)) {
      return;
    }
    final client = _client;
    if (client != null && threadId.isNotEmpty) {
      final transcriptRevBefore = _threadTranscriptRevision[threadId] ?? 0;
      final approvalRevBefore = _approvalRevision;
      final knownPendingIdsAtStart = _knownPendingApprovalIdsForThread(threadId);
      final target = _ApprovalRecoveryTarget(this, threadId, pendingId);
      _latestApprovalRecovery[pendingId] = target;
      try {
        final snapshot = await client.readThread(threadId);
        if (_disposed || generation != _connectGeneration) return;
        // Even a superseded read can carry an explicit terminal confirmation.
        final targetFresh = _activeDecisionAttempt[pendingId] == attemptToken &&
            target.isCurrent(this, snapshot);
        final isFresh = targetFresh &&
            target.seq > (_latestAppliedFreshReadSeq[threadId] ?? 0) &&
            (_threadTranscriptRevision[threadId] ?? 0) == transcriptRevBefore &&
            _approvalRevision == approvalRevBefore;
        final prevEvidence = _state.approvalEvidence;
        _state = _state.reconcileSnapshotApprovals(
          snapshot,
          updateTranscript: false,
          allowAbsenceInference: isFresh && !snapshot.hasOlder,
          isFresh: isFresh,
          knownPendingIdsAtStart: knownPendingIdsAtStart,
          targetPendingId: pendingId,
          allowTargetContradictions: targetFresh,
        );
        if (isFresh) _recordFreshRead(snapshot, target.seq);
        // Reconciliation can copy unchanged evidence while other reads are in flight.
        if (!mapEquals(_state.approvalEvidence, prevEvidence)) {
          _bumpApprovalRevision();
        }
        _reconcileApprovalHandlesWithState();
      } catch (_) {
        if (_disposed || generation != _connectGeneration) return;
      } finally {
        if (identical(_latestApprovalRecovery[pendingId], target)) {
          _latestApprovalRecovery.remove(pendingId);
        }
      }
    }
    _finishApprovalRecovery(pendingId, attemptToken);
  }

  void _finishApprovalRecovery(String pendingId, int attemptToken) {
    if (_activeDecisionAttempt[pendingId] == attemptToken) {
      _activeDecisionAttempt.remove(pendingId);
      final nextResponding = Set<String>.from(_state.respondingApprovalIds)
        ..remove(pendingId);
      _lastActionError =
          'Approval status was not confirmed by server; please retry.';
      _state = _state.copyWith(respondingApprovalIds: nextResponding);
    }
    _notifyNow();
  }

  void _cancelPendingApprovalsWithoutApproving() {
    _cancelAllApprovalRecoveryTimers();
    final pending = _approvalHandles.values.toList();
    _approvalHandles.clear();
    for (final handle in pending) {
      if (!handle.responder.isSettled) {
        unawaited(
          handle.responder
              .respondError(JsonRpcErrorCodes.rejected, 'Connection closed.')
              .catchError((Object _) {}),
        );
      }
    }
  }
}
