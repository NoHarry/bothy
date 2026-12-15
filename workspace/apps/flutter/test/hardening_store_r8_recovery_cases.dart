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

/// Registers Codex Round 8 store regressions for `R8-M03`.
void registerHardeningStoreR8RecoveryTests() {
  group('R8-M03 — Targeted Approval Recovery Snapshot Authority (Store)', () {
    test('recoverySnapshotTerminalToolCannotBeReactivatedByCachedRunningRow', () async {
      final variants = <(String status, bool reverseBacked)>[
        ('DONE', false),
        ('FAILED', false),
        ('CANCELLED', false),
        ('DONE', true),
        ('FAILED', true),
        ('CANCELLED', true),
      ];

      for (final (terminalStatus, reverseBacked) in variants) {
        final label = '$terminalStatus-${reverseBacked ? "rev" : "tx"}';
        final pendingId = 'p-r8-m03-term-$label';
        final respondDecisions = <String>[];
        var readThreadCalls = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readThreadCalls++;
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                  status: terminalStatus,
                  finishedAt: terminalStatus == 'CANCELLED' ? null : 1005,
                ),
                approvalItemJson(id: 2, pendingId: pendingId),
              ]);
            }
            if (method == 'approval/respond') {
              respondDecisions.add(params['decision']?.toString() ?? '');
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          approvalResponseTimeout: const Duration(milliseconds: 40),
        );
        await store.connect();

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Submit initial valid Approve -> arms actual recovery timer (40ms).
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
          expect(respondDecisions, isEmpty, reason: label);
        } else {
          expect(respondDecisions, <String>['approve'], reason: label);
        }

        // Wait for actual approval recovery timer to execute thread/read.
        await Future<void>.delayed(const Duration(milliseconds: 100));
        expect(readThreadCalls, 1, reason: label);
        expect(store.state.respondingApprovalIds, isEmpty, reason: label);

        // Cached transcript still holds old RUNNING tool 1 (updateTranscript: false),
        // yet recovery revocation MUST NOT be undone!
        final cachedTool = store.state.items.whereType<ToolCallItem>().single;
        expect(cachedTool.status, ToolCallStatus.running, reason: label);
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
        expect(ev?.observedArguments, isNull, reason: label);
        final afterRecovery = store.state.pendingApprovalById(pendingId);
        expect(afterRecovery, isNotNull, reason: label);
        expect(afterRecovery!.argumentsJson, isNull, reason: label);
        expect(afterRecovery.hasEssentialContext, isFalse, reason: label);

        // Unrelated live message MUST NOT reactivate cached RUNNING row.
        transport.emitNotification('item/started', <String, Object?>{
          'threadId': 't1',
          'item': _msgItem(99, 'Unrelated progress'),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );

        // Retry Approve MUST be refused; Deny MUST succeed!
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        expect(
          respondDecisions,
          reverseBacked ? <String>['deny'] : <String>['approve', 'deny'],
          reason: label,
        );
        store.dispose();
      }

      // Positive recovery control: after recovery revocation, a genuinely new
      // live item/updated delivering fresh valid context allows recovery cleanly!
      for (final reverseBacked in <bool>[false, true]) {
        final label = 'live-recover-${reverseBacked ? "rev" : "tx"}';
        final pendingId = 'p-r8-m03-term-rec-$label';
        final respondDecisions = <String>[];
        var readThreadCalls = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readThreadCalls++;
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                  status: 'DONE',
                  finishedAt: 1005,
                ),
                approvalItemJson(id: 2, pendingId: pendingId),
              ]);
            }
            if (method == 'approval/respond') {
              respondDecisions.add(params['decision']?.toString() ?? '');
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          approvalResponseTimeout: const Duration(milliseconds: 40),
        );
        await store.connect();
        if (reverseBacked) {
          final rev = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isTrue);
          await rev.timeout(const Duration(seconds: 1));
        } else {
          expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isTrue);
        }

        await Future<void>.delayed(const Duration(milliseconds: 100));
        expect(readThreadCalls, 1, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );

        // Fresh live item/updated delivers updated running tool -> recovers!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c2',
            toolName: 'write_file',
            argumentsJson: '{"path":"fresh"}',
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        final recovered = store.state.pendingApprovalById(pendingId);
        expect(recovered?.hasEssentialContext, isTrue, reason: label);
        expect(recovered?.argumentsJson, '{"path":"fresh"}', reason: label);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
          reason: label,
        );
        expect(
          respondDecisions,
          reverseBacked ? <String>['approve'] : <String>['approve', 'approve'],
          reason: label,
        );
        store.dispose();
      }
    });

    test('recoverySnapshotReplacementWithoutArgumentsCannotReuseCachedArguments', () async {
      final variants = <(String label, int snapToolId, String? snapCallId, bool reverseBacked)>[
        ('new-item-c2-tx', 4, 'c2', false),
        ('new-item-c2-rev', 4, 'c2', true),
        ('new-item-null-tx', 4, null, false),
        ('new-item-null-rev', 4, null, true),
        ('same-item-c2-tx', 1, 'c2', false),
        ('same-item-c2-rev', 1, 'c2', true),
      ];

      for (final (label, snapToolId, snapCallId, reverseBacked) in variants) {
        final pendingId = 'p-r8-m03-rep-$label';
        final respondDecisions = <String>[];
        var readThreadCalls = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readThreadCalls++;
              if (readThreadCalls == 1) {
                // Recovery snapshot replaces tool with a replacement lacking arguments!
                return _page(<Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: snapToolId,
                    toolCallId: snapCallId,
                    toolName: 'write_file',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ]);
              }
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: snapToolId,
                  toolCallId: snapCallId ?? 'c-fresh',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"verified"}',
                ),
                approvalItemJson(id: 2, pendingId: pendingId),
              ]);
            }
            if (method == 'approval/respond') {
              respondDecisions.add(params['decision']?.toString() ?? '');
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          approvalResponseTimeout: const Duration(milliseconds: 40),
        );
        await store.connect();

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
        }

        // Wait for actual recovery timer.
        await Future<void>.delayed(const Duration(milliseconds: 100));
        expect(readThreadCalls, 1, reason: label);
        expect(store.state.respondingApprovalIds, isEmpty, reason: label);

        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
        expect(ev?.observedArguments, isNull, reason: label);
        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending, isNotNull, reason: label);
        expect(pending!.argumentsJson, isNull, reason: label);
        expect(pending.hasEssentialContext, isFalse, reason: label);

        // Retry Approve MUST fail without sending anything; Deny succeeds!
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        expect(
          respondDecisions,
          reverseBacked ? <String>['deny'] : <String>['approve', 'deny'],
          reason: label,
        );

        // Subsequent fresh full refresh delivering valid arguments restores context cleanly!
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        final refreshed = store.state.pendingApprovalById(pendingId);
        expect(refreshed?.argumentsJson, '{"path":"verified"}', reason: label);
        expect(refreshed?.hasEssentialContext, isTrue, reason: label);
        expect(
          store.state.approvalEvidence[pendingId]?.staleTranscriptBlocked,
          isFalse,
          reason: label,
        );
        store.dispose();
      }
    });

    test('recoverySnapshotMoveCannotRestoreFollowingToolArguments', () async {
      final variants = <(String label, bool hasOlder, bool reverseBacked)>[
        ('complete-tx', false, false),
        ('complete-rev', false, true),
        ('partial-tx', true, false),
        ('partial-rev', true, true),
      ];

      for (final (label, hasOlder, reverseBacked) in variants) {
        final pendingId = 'p-r8-m03-move-$label';
        final respondDecisions = <String>[];
        var readThreadCalls = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: hasOlder,
                items: <Map<String, Object?>>[
                  if (!hasOlder) _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readThreadCalls++;
              if (readThreadCalls == 1) {
                // Recovery snapshot shows approval 2 now BEFORE tool 1!
                return _page(<Map<String, Object?>>[
                  if (!hasOlder) _userItem(0),
                  approvalItemJson(id: 2, pendingId: pendingId),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                ], hasOlder: hasOlder);
              }
              // Subsequent fresh full refresh with valid order recovers cleanly.
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 5,
                  toolCallId: 'c5',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"ordered"}',
                ),
                approvalItemJson(id: 2, pendingId: pendingId),
              ]);
            }
            if (method == 'approval/respond') {
              respondDecisions.add(params['decision']?.toString() ?? '');
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          approvalResponseTimeout: const Duration(milliseconds: 40),
        );
        await store.connect();

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
        }

        // Wait for actual recovery timer.
        await Future<void>.delayed(const Duration(milliseconds: 100));
        expect(readThreadCalls, 1, reason: label);
        expect(store.state.respondingApprovalIds, isEmpty, reason: label);

        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
        expect(ev?.staleTranscriptBlocked, isTrue, reason: label);
        expect(ev?.observedArguments, isNull, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: label,
        );

        // Live item/updated for tool 1 while cached transcript order is still
        // stale [tool 1, approval 2] MUST NOT restore following tool arguments!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: '{"path":"a"}',
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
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

        // Deny still works immediately!
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        expect(
          respondDecisions,
          reverseBacked ? <String>['deny'] : <String>['approve', 'deny'],
          reason: label,
        );

        // Fresh full refreshActiveThread replaces transcript order and clears
        // staleTranscriptBlocked cleanly!
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.approvalEvidence[pendingId]?.staleTranscriptBlocked,
          isFalse,
          reason: label,
        );
        expect(
          store.state.pendingApprovalById(pendingId)?.argumentsJson,
          '{"path":"ordered"}',
          reason: label,
        );
        store.dispose();
      }
    });

    test('unchangedPendingRecoveryStillPermitsExplicitRetry', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final label = reverseBacked ? 'rev' : 'tx';
        final pendingId = 'p-r8-m03-retry-$label';
        final respondDecisions = <String>[];
        var readThreadCalls = 0;

        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a","n":1}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readThreadCalls++;
              // Recovery snapshot confirms approval remains pending with same
              // tool identity and semantically equivalent arguments.
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"n": 1.0, "path": "a"}',
                ),
                approvalItemJson(id: 2, pendingId: pendingId),
              ]);
            }
            if (method == 'approval/respond') {
              respondDecisions.add(params['decision']?.toString() ?? '');
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          approvalResponseTimeout: const Duration(milliseconds: 40),
        );
        await store.connect();

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a","n":1}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // First decision -> sends over reverse RPC (or approval/respond) & arms timer.
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
          reason: label,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
          expect(respondDecisions, isEmpty, reason: label);
        } else {
          expect(respondDecisions, <String>['approve'], reason: label);
        }

        // Wait for actual recovery timer to execute thread/read.
        await Future<void>.delayed(const Duration(milliseconds: 100));
        expect(readThreadCalls, 1, reason: label);
        expect(store.state.respondingApprovalIds, isEmpty, reason: label);
        expect(store.lastActionError, isNotNull, reason: label);

        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isFalse, reason: label);
        expect(ev?.reverseContextInvalidated, isFalse, reason: label);
        expect(ev?.staleTranscriptBlocked, isFalse, reason: label);
        final retryable = store.state.pendingApprovalById(pendingId);
        expect(retryable, isNotNull, reason: label);
        expect(retryable!.hasEssentialContext, isTrue, reason: label);
        expect(retryable.argumentsJson, '{"path":"a","n":1}', reason: label);

        // Explicit retry succeeds and emits the expected outbound decision!
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
          reason: label,
        );
        expect(
          respondDecisions,
          reverseBacked ? <String>['approve'] : <String>['approve', 'approve'],
          reason: label,
        );
        store.dispose();
      }
    });
  });
}
