import 'dart:async';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

Map<String, Object?> _msgItem(int id, String content) => <String, Object?>{
      'type': 'message',
      'id': id,
      'role': 'ASSISTANT',
      'content': content,
    };

Map<String, Object?> _userItem(int id, {String turnId = 'turn-1'}) =>
    <String, Object?>{
      'type': 'userMessage',
      'id': id,
      'turnId': turnId,
      'label': 'You',
      'preview': 'Run tool',
      'fullText': 'Run tool',
    };

Map<String, Object?> _page(
  List<Map<String, Object?>> items, {
  bool hasOlder = false,
}) =>
    <String, Object?>{'threadId': 't1', 'hasOlder': hasOlder, 'items': items};

/// Registers Codex Round 8 store regressions for `R8-M02`.
void registerHardeningStoreR8MoveTests() {
  group('R8-M02 — Off-Window & Partial item/moved Contradictions (Store)', () {
    test('offWindowMoveBeforeObservedToolRevokesApproval', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final label = reverseBacked ? 'rev' : 'tx';
        final pendingId = 'p-r8-m02-offwin-$label';
        final respondCalls = <Map<String, Object?>>[];
        var readStage = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: -7, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readStage++;
              return _page(<Map<String, Object?>>[
                _msgItem(100 + readStage, 'Both rows off-window $readStage'),
              ], hasOlder: true);
            }
            if (method == 'approval/respond') respondCalls.add(params);
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        // Durable live anchor 3 supersedes ephemeral anchor -7.
        transport.emitNotification('item/started', <String, Object?>{
          'threadId': 't1',
          'item': approvalItemJson(id: 3, pendingId: pendingId),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 3,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Scroll both tool 1 and confirmation 3 off-window.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Positive control 1: unrelated move leaves approval untouched & revision stable.
        final revBeforeUnrelated = store.approvalRevision;
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 50,
          'beforeItemId': 60,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(store.approvalRevision, revBeforeUnrelated, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Positive control 2: superseded ephemeral anchor -7 moving before tool 1
        // MUST NOT revoke durable live anchor 3!
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': -7,
          'beforeItemId': 1,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(
          store.state.approvalEvidence[pendingId]?.toolObservationRevoked,
          isFalse,
          reason: label,
        );
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Contradiction: authoritative confirmation 3 moved BEFORE tracked tool 1!
        final revBeforeMove = store.approvalRevision;
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 3,
          'beforeItemId': 1,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, greaterThan(revBeforeMove), reason: label);
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
        expect(ev?.observedToolItemId, isNull, reason: label);
        expect(ev?.observedArguments, isNull, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );

        // Subsequent non-overlapping refresh keeps it revoked.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        // Deny stays available.
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'deny'},
            reason: label,
          );
        } else {
          expect(respondCalls.single['decision'], 'deny', reason: label);
        }
        store.dispose();
      }
    });

    test('partiallyVisibleMoveBeforeObservedToolRevokesApproval', () async {
      final variants = <(String label, bool confirmationOnlyVisible, bool reverseBacked)>[
        ('conf-only-tx', true, false),
        ('conf-only-rev', true, true),
        ('tool-only-tx', false, false),
        ('tool-only-rev', false, true),
      ];

      for (final (label, confirmationOnlyVisible, reverseBacked) in variants) {
        final pendingId = 'p-r8-m02-partial-$label';
        final respondCalls = <Map<String, Object?>>[];
        var readStage = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readStage++;
              if (readStage == 1) {
                return _page(
                  confirmationOnlyVisible
                      ? <Map<String, Object?>>[
                          approvalItemJson(id: 3, pendingId: pendingId),
                        ]
                      : <Map<String, Object?>>[
                          toolCallItemJson(
                            id: 1,
                            toolCallId: 'c1',
                            toolName: 'write_file',
                            argumentsJson: '{"path":"a"}',
                          ),
                        ],
                  hasOlder: true,
                );
              }
              return _page(<Map<String, Object?>>[
                _msgItem(200, 'Non-overlapping window'),
              ], hasOlder: true);
            }
            if (method == 'approval/respond') respondCalls.add(params);
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 3,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Load partially visible window (either confirmation 3 only or tool 1 only).
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Unrelated move positive control preserves context.
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 88,
          'beforeItemId': 99,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Move confirmation 3 before tracked tool 1 while only one row is visible!
        final revBefore = store.approvalRevision;
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 3,
          'beforeItemId': 1,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, greaterThan(revBefore), reason: label);
        expect(
          store.state.approvalEvidence[pendingId]?.toolObservationRevoked,
          isTrue,
          reason: label,
        );
        expect(
          store.state.approvalEvidence[pendingId]?.reverseContextInvalidated,
          isTrue,
          reason: label,
        );
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );

        // Subsequent non-overlapping refresh keeps it blocked.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        // Deny remains available.
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'deny'},
            reason: label,
          );
        } else {
          expect(respondCalls.single['decision'], 'deny', reason: label);
        }
        store.dispose();
      }
    });

    test('delayedRefreshCannotRestoreOffWindowMoveContradiction', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final label = reverseBacked ? 'rev' : 'tx';
        final pendingId = 'p-r8-m02-delayed-$label';
        final respondCalls = <Map<String, Object?>>[];
        final delayedRead = Completer<Map<String, Object?>>();
        var readStage = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readStage++;
              if (readStage == 1) {
                return _page(<Map<String, Object?>>[
                  _msgItem(100, 'Both off-window'),
                ], hasOlder: true);
              }
              if (readStage == 2) return delayedRead.future;
              return _page(<Map<String, Object?>>[
                _msgItem(101, 'Still off-window'),
              ], hasOlder: true);
            }
            if (method == 'approval/respond') respondCalls.add(params);
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 3,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Scroll both rows off-window.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Start delayed refresh BEFORE off-window move arrives.
        final delayedRefreshFuture = store.refreshActiveThread();
        await Future<void>.delayed(const Duration(milliseconds: 5));
        final revBefore = store.approvalRevision;

        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 3,
          'beforeItemId': 1,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, greaterThan(revBefore), reason: label);
        expect(
          store.state.approvalEvidence[pendingId]?.toolObservationRevoked,
          isTrue,
          reason: label,
        );
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );

        // Delayed refresh completes with old pre-move ordering [tool 1, approval 3]!
        delayedRead.complete(
          _page(<Map<String, Object?>>[
            _userItem(0),
            toolCallItemJson(
              id: 1,
              toolCallId: 'c1',
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
            approvalItemJson(id: 3, pendingId: pendingId),
          ]),
        );
        expect(await delayedRefreshFuture, isTrue, reason: label);

        // MUST stay revoked and non-approvable!
        expect(
          store.state.approvalEvidence[pendingId]?.toolObservationRevoked,
          isTrue,
          reason: label,
        );
        expect(
          store.state.approvalEvidence[pendingId]?.reverseContextInvalidated,
          isTrue,
          reason: label,
        );
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );

        // Non-overlapping window stays revoked, Deny still works.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'deny'},
            reason: label,
          );
        } else {
          expect(respondCalls.single['decision'], 'deny', reason: label);
        }
        store.dispose();
      }
    });
  });
}
