part of 'bothy_store.dart';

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
    if (_state.respondingApprovalIds.contains(pendingId)) return false;
    final approval = _state.pendingApprovalById(pendingId);
    if (approval == null) return false;
    if (decision == ApprovalDecision.approve && !approval.hasEssentialContext) {
      _lastActionError =
          'Approval context is incomplete or ambiguous; cannot approve.';
      _notifyNow();
      return false;
    }

    _state = _state.copyWith(
      respondingApprovalIds: <String>{..._state.respondingApprovalIds, pendingId},
    );
    _notifyNow();

    final handle = _approvalHandles[pendingId];
    if (handle != null &&
        handle.generation == generation &&
        !handle.responder.isSettled &&
        !handle.reverseReplyFailed) {
      try {
        await handle.responder.respondResult(
          <String, Object?>{'decision': decision.wire},
        );
        if (identical(_approvalHandles[pendingId], handle)) {
          _approvalHandles.remove(pendingId);
        }
        if (!_disposed && generation == _connectGeneration) {
          _startApprovalRecoveryTimer(generation, pendingId, approval.threadId);
          return true;
        }
        return false;
      } catch (error) {
        handle.reverseReplyFailed = true;
        if (handle.responder.isSettled &&
            identical(_approvalHandles[pendingId], handle)) {
          _approvalHandles.remove(pendingId);
        }
        if (!_disposed && generation == _connectGeneration) {
          final nextResponding = Set<String>.from(_state.respondingApprovalIds)
            ..remove(pendingId);
          _lastActionError = _describeError(error);
          _state = _state.copyWith(respondingApprovalIds: nextResponding);
          _notifyNow();
        }
        return false;
      }
    }

    try {
      await _requireClient()
          .respondApproval(pendingId: pendingId, decision: decision);
      if (handle != null &&
          handle.generation == generation &&
          !handle.responder.isSettled) {
        await _settleReverseHandle(
          pendingId,
          handle,
          code: JsonRpcErrorCodes.notInitialized,
          message: 'Resolved via approval/respond fallback.',
        );
      }
      if (!_disposed && generation == _connectGeneration) {
        _startApprovalRecoveryTimer(generation, pendingId, approval.threadId);
        return true;
      }
      return false;
    } catch (error) {
      if (!_disposed && generation == _connectGeneration) {
        final nextResponding = Set<String>.from(_state.respondingApprovalIds)
          ..remove(pendingId);
        _lastActionError = _describeError(error);
        _state = _state.copyWith(respondingApprovalIds: nextResponding);
        _notifyNow();
      }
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
        responder
            .respondError(
              JsonRpcErrorCodes.rejected,
              'Stale connection generation.',
            )
            .catchError((Object _) {}),
      );
      return;
    }
    if (_state.isApprovalTerminal(request.pendingId)) {
      unawaited(
        responder
            .respondError(
              JsonRpcErrorCodes.rejected,
              'Approval already resolved.',
            )
            .catchError((Object _) {}),
      );
      return;
    }
    if (_state.connected &&
        request.threadId.isNotEmpty &&
        request.threadId != _state.activeThreadId &&
        !_state.followedThreads.containsKey(request.threadId)) {
      unawaited(
        responder
            .respondError(
              JsonRpcErrorCodes.rejected,
              'Approval thread is not active.',
            )
            .catchError((Object _) {}),
      );
      return;
    }

    final previous = _approvalHandles.remove(request.pendingId);
    if (previous != null && !previous.responder.isSettled) {
      unawaited(
        previous.responder
            .respondError(
              JsonRpcErrorCodes.rejected,
              'Superseded by newer approval request.',
            )
            .catchError((Object _) {}),
      );
    }
    _approvalHandles[request.pendingId] = _PendingReverseApproval(
      generation: generation,
      request: request,
      responder: responder,
    );

    final nextReverse = Map<String, ApprovalRequest>.from(_state.reverseApprovals)
      ..[request.pendingId] = request;
    final nextDismissed = Set<String>.from(_state.dismissedApprovalIds)
      ..remove(request.pendingId);
    _state = _state.copyWith(
      reverseApprovals: nextReverse,
      dismissedApprovalIds: nextDismissed,
    );
    _notifyNow();
  }

  Future<void> _settleReverseHandle(
    String pendingId,
    _PendingReverseApproval handle, {
    required int code,
    required String message,
  }) async {
    try {
      await handle.responder.respondError(code, message);
    } catch (_) {
      // Best-effort settlement; if transport closed responder is settled too.
    } finally {
      if (handle.responder.isSettled &&
          identical(_approvalHandles[pendingId], handle)) {
        _approvalHandles.remove(pendingId);
      }
    }
  }

  void _reconcileApprovalHandlesWithState() {
    for (final pendingId in _approvalHandles.keys.toList()) {
      if (!_state.reverseApprovals.containsKey(pendingId)) {
        final existing = _approvalHandles.remove(pendingId);
        if (existing != null && !existing.responder.isSettled) {
          unawaited(
            existing.responder
                .respondError(
                  JsonRpcErrorCodes.rejected,
                  'Approval already resolved.',
                )
                .catchError((Object _) {}),
          );
        }
      }
    }
    for (final pendingId in _approvalRecoveryTimers.keys.toList()) {
      if (!_state.respondingApprovalIds.contains(pendingId)) {
        _cancelApprovalRecoveryTimer(pendingId);
      }
    }
  }

  void _startApprovalRecoveryTimer(
    int generation,
    String pendingId,
    String threadId,
  ) {
    _cancelApprovalRecoveryTimer(pendingId);
    _approvalRecoveryTimers[pendingId] = Timer(_approvalResponseTimeout, () {
      _approvalRecoveryTimers.remove(pendingId);
      unawaited(_recoverStuckRespondingApproval(generation, pendingId, threadId));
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
  }

  Future<void> _recoverStuckRespondingApproval(
    int generation,
    String pendingId,
    String threadId,
  ) async {
    if (_disposed ||
        generation != _connectGeneration ||
        !_state.connected ||
        !_state.respondingApprovalIds.contains(pendingId)) {
      return;
    }
    final client = _client;
    if (client != null && threadId.isNotEmpty) {
      try {
        final snapshot = await client.readThread(threadId);
        if (_disposed || generation != _connectGeneration) return;
        _state = _state.reconcileSnapshotApprovals(snapshot);
        _reconcileApprovalHandlesWithState();
      } catch (_) {
        if (_disposed || generation != _connectGeneration) return;
      }
    }
    if (_state.respondingApprovalIds.contains(pendingId)) {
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
