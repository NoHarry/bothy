part of 'bothy_store.dart';

/// Protocol v3 approval, question, and MCP elicitation lifecycle extensions on [BothyStore].
extension BothyStoreInteractions on BothyStore {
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

  /// Explicitly approves or denies [pendingId] using Protocol v3 (`APPROVE_ONCE` / `APPROVE_SESSION` / `DENY`).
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
    if (decision.isApprove && !approval.hasEssentialContext) {
      _recordActionError('Approval context is incomplete; cannot approve.');
      return false;
    }

    _state = _state.copyWith(
      respondingApprovalIds: <String>{..._state.respondingApprovalIds, pendingId},
    );
    _notifyNow();

    final handle = _approvalHandles.remove(pendingId);
    try {
      if (handle != null &&
          handle.generation == generation &&
          !handle.responder.isSettled) {
        await handle.responder.respondResult(<String, Object?>{
          'sessionId': handle.request.sessionId,
          'approvalId': handle.request.approvalId,
          'decision': decision.wire,
        });
      } else {
        await _requireClient().respondApproval(
          sessionId: approval.threadId.isNotEmpty
              ? approval.threadId
              : _state.focusedSessionId,
          approvalId: pendingId,
          decision: decision,
        );
      }
      return true;
    } catch (error) {
      if (!_disposed && generation == _connectGeneration) {
        final nextResponding = Set<String>.from(_state.respondingApprovalIds)
          ..remove(pendingId);
        _recordActionError(_describeError(error), notify: false);
        _state = _state.copyWith(respondingApprovalIds: nextResponding);
        _notifyNow();
      }
      return false;
    }
  }

  Future<bool> answerQuestion(UserQuestion question, String text) async {
    final trimmed = text.trim();
    final sid = _state.focusedSessionId;
    if (trimmed.isEmpty || sid.isEmpty) return false;
    return _guardAction(() async {
      await _requireClient().answerQuestion(
        sessionId: sid,
        questionId: question.id,
        answerText: trimmed,
      );
      if (_disposed) return;
      final next = _state.pendingQuestions
          .where((QuestionAsked q) => q.questionId != question.id)
          .toList();
      _state = _state.copyWith(pendingQuestions: next);
      _notifyNow();
    });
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
    if (_disposed ||
        generation != _connectGeneration ||
        _state.isApprovalTerminal(request.approvalId)) {
      unawaited(
        responder
            .respondError(JsonRpcErrorCodes.rejected, 'Approval not active.')
            .catchError((Object _) {}),
      );
      return;
    }
    _approvalHandles[request.approvalId] = _PendingReverseApproval(
      generation: generation,
      request: request,
      responder: responder,
    );
    final nextReverse =
        Map<String, ApprovalRequest>.from(_state.reverseApprovals)
          ..[request.approvalId] = request;
    final nextDismissed = Set<String>.from(_state.dismissedApprovalIds)
      ..remove(request.approvalId);
    _state = _state.copyWith(
      reverseApprovals: nextReverse,
      dismissedApprovalIds: nextDismissed,
    );
    _notifyNow();
  }

  void _cancelPendingApprovalsWithoutApproving() {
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
