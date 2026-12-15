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

/// Registers Codex Round 8 store regressions for `R8-M01`.
void registerHardeningStoreR8ToolTests() {
  group('R8-M01 — Off-Window Live Tool Changes Revoke Stale Arguments (Store)', () {
    test('offWindowApprovalCannotUseArgumentsAfterLiveToolArgumentsChange', () async {
      final variants = <(String label, String changedArgs, bool reverseBacked)>[
        ('path-change-tx', '{"path":"b"}', false),
        ('path-change-rev', '{"path":"b"}', true),
        ('lossless-int-diff-tx', '{"path":"a","id":9007199254740992}', false),
        ('lossless-int-diff-rev', '{"path":"a","id":9007199254740992}', true),
      ];

      for (final (label, changedArgs, reverseBacked) in variants) {
        final pendingId = 'p-r8-m01-args-$label';
        final initialArgs = label.startsWith('lossless')
            ? '{"path":"a","id":9007199254740993}'
            : '{"path":"a"}';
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
                    argumentsJson: initialArgs,
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readStage++;
              if (readStage == 1) {
                return _page(<Map<String, Object?>>[
                  _msgItem(100, 'Approval scrolled off-window'),
                ], hasOlder: true);
              }
              if (readStage == 2) {
                return delayedRead.future;
              }
              return _page(<Map<String, Object?>>[
                _msgItem(101, 'Subsequent non-overlapping window'),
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
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: initialArgs,
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Scroll approval & tool off-window -> retained context initially valid.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Start a delayed refresh capturing the old state before the live change.
        final delayedRefreshFuture = store.refreshActiveThread();
        await Future<void>.delayed(const Duration(milliseconds: 5));
        final revBefore = store.approvalRevision;

        // Live item/updated changes tool 1's arguments while approval 2 is off-window!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: changedArgs,
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        // 1. Immediate off-window state MUST be revoked and revision advanced!
        expect(store.approvalRevision, greaterThan(revBefore), reason: label);
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
        expect(ev?.observedArguments, isNull, reason: label);
        if (!reverseBacked) {
          expect(
            store.state.retainedPendingApprovals[pendingId]?.argumentsJson,
            isNull,
            reason: label,
          );
        }
        final blocked = store.state.pendingApprovalById(pendingId);
        expect(blocked, isNotNull, reason: label);
        expect(blocked!.argumentsJson, isNull, reason: label);
        expect(blocked.hasEssentialContext, isFalse, reason: label);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );

        // 2. Delayed refresh returning old arguments MUST NOT restore Approve!
        delayedRead.complete(
          _page(<Map<String, Object?>>[
            _userItem(0),
            toolCallItemJson(
              id: 1,
              toolCallId: 'c1',
              toolName: 'write_file',
              argumentsJson: initialArgs,
            ),
            approvalItemJson(id: 2, pendingId: pendingId),
          ]),
        );
        expect(await delayedRefreshFuture, isTrue, reason: label);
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

        // 3. Subsequent non-overlapping window MUST stay blocked!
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

        // 4. Deny remains available.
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

    test('offWindowApprovalCannotSurviveLiveToolIdentityReplacement', () async {
      final variants = <(
        String label,
        String method,
        int toolItemId,
        String? newCallId,
        String newToolName,
        String? newArgs,
        bool reverseBacked,
      )>[
        ('toolname-tx', 'item/updated', 1, 'c1', 'delete_file', '{"path":"a"}', false),
        ('toolname-rev', 'item/updated', 1, 'c1', 'delete_file', '{"path":"a"}', true),
        ('callid-c2-noargs-tx', 'item/updated', 1, 'c2', 'write_file', null, false),
        ('callid-c2-noargs-rev', 'item/updated', 1, 'c2', 'write_file', null, true),
        ('callid-omitted-tx', 'item/updated', 1, null, 'write_file', '{"path":"a"}', false),
        ('callid-omitted-rev', 'item/updated', 1, null, 'write_file', '{"path":"a"}', true),
        ('started-same-callid-diff-tool-tx', 'item/started', 4, 'c1', 'delete_file', null, false),
        ('started-same-callid-diff-tool-rev', 'item/started', 4, 'c1', 'delete_file', null, true),
      ];

      for (final (
            label,
            notifyMethod,
            toolItemId,
            newCallId,
            newToolName,
            newArgs,
            reverseBacked,
          ) in variants) {
        final pendingId = 'p-r8-m01-id-$label';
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
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readStage++;
              if (readStage == 1) {
                return _page(<Map<String, Object?>>[
                  _msgItem(100, 'Approval off-window'),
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
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Scroll off-window -> initially approvable.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Start delayed refresh before live identity replacement arrives.
        final delayedRefreshFuture = store.refreshActiveThread();
        await Future<void>.delayed(const Duration(milliseconds: 5));
        final revBefore = store.approvalRevision;

        transport.emitNotification(notifyMethod, <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: toolItemId,
            toolCallId: newCallId,
            toolName: newToolName,
            argumentsJson: newArgs,
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, greaterThan(revBefore), reason: label);
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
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

        // Delayed refresh returning old tool 1 + approval 2 MUST NOT resurrect Approve!
        delayedRead.complete(
          _page(<Map<String, Object?>>[
            _userItem(0),
            toolCallItemJson(
              id: 1,
              toolCallId: 'c1',
              toolName: 'write_file',
              argumentsJson: '{"path":"a"}',
            ),
            approvalItemJson(id: 2, pendingId: pendingId),
          ]),
        );
        expect(await delayedRefreshFuture, isTrue, reason: label);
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

        // Subsequent non-overlapping window keeps Approve blocked.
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

        // Deny still succeeds immediately without requiring fresh correlation.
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

    test('offWindowApprovalPreservesSemanticallyEquivalentLiveArguments', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final label = reverseBacked ? 'rev' : 'tx';
        final pendingId = 'p-r8-m01-equiv-$label';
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
                    argumentsJson: '{"path":"a","count":1,"big":9007199254740993}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readStage++;
              return _page(<Map<String, Object?>>[
                _msgItem(100 + readStage, 'Off-window page $readStage'),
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
              itemId: 2,
              toolName: 'write_file',
              argumentsJson: '{"path":"a","count":1,"big":9007199254740993}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Scroll approval off-window.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        final revBefore = store.approvalRevision;

        // Live item/updated with identical identity and semantically equivalent JSON.
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: ' { "big": 9007199254740993 , "count": 1.0, "path": "a" } ',
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, revBefore, reason: label);
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isFalse, reason: label);
        expect(ev?.reverseContextInvalidated, isFalse, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );

        // Subsequent non-overlapping window preserves approvability.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isTrue,
          reason: label,
        );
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
        } else {
          expect(respondCalls.single['decision'], 'approve', reason: label);
        }
        store.dispose();
      }
    });
  });
}
