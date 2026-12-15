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

/// Registers Codex Round 7 store regressions for `R7-M01` and `R7-M02`.
void registerHardeningStoreR7IdentityTests() {
  group('R7-M01 — Missing Original Call ID Cross-Call Inheritance (Store)', () {
    test('missingOriginalCallIdCannotSupplyArgumentsToDifferentToolItem', () async {
      final variants = <(String label, String? replacementCallId, bool reverseBacked)>[
        ('nonblank-tx', 'c2', false),
        ('missing-tx', null, false),
        ('nonblank-rev', 'c2', true),
        ('missing-rev', null, true),
      ];

      for (final (label, replacementCallId, reverseBacked) in variants) {
        final pendingId = 'p-r7-m01-diff-$label';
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
                  toolCallItemJson(
                    id: 4,
                    toolCallId: replacementCallId,
                    toolName: 'write_file',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ], hasOlder: true);
              }
              return _page(<Map<String, Object?>>[
                _msgItem(100, 'Newer window'),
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
        expect(store.state.approvalEvidence[pendingId]?.observedToolItemId, 1, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isTrue, reason: label);

        // Partial refresh replaces item 1 (no callId) with item 4 (no arguments).
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        final visible = store.state.pendingApprovalById(pendingId);
        expect(visible, isNotNull, reason: label);
        expect(visible!.toolCallId, replacementCallId ?? '', reason: label);
        expect(visible.argumentsJson, isNull, reason: label);
        expect(visible.hasEssentialContext, isFalse, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.observedToolItemId, 4, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, isNull, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);

        // Subsequent paging pushing approval off-window MUST keep arguments null.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        final offWindow = store.state.pendingApprovalById(pendingId);
        expect(offWindow?.argumentsJson, isNull, reason: label);
        expect(offWindow?.hasEssentialContext, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        // Deny still succeeds.
        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue, reason: label);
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

      // Positive controls: (a) exact same toolItemId update (missing original callId),
      // and (b) exact non-blank toolCallId match across item ID migration.
      for (final byCallId in <bool>[false, true]) {
        final pendingId = 'p-r7-m01-pos-${byCallId ? "cid" : "item"}';
        final respondCalls = <Map<String, Object?>>[];
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolCallId: byCallId ? 'c1' : null,
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: byCallId ? 4 : 1,
                  toolCallId: byCallId ? 'c1' : 'c1-gained',
                  toolName: 'write_file',
                ),
                approvalItemJson(id: 2, pendingId: pendingId),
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
        expect(await store.refreshActiveThread(), isTrue);
        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending?.argumentsJson, '{"path":"a"}');
        expect(pending?.hasEssentialContext, isTrue);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isTrue);
        expect(respondCalls.single['decision'], 'approve');
        store.dispose();
      }
    });

    test('invalidatedReverseWithMissingOriginalCallIdCannotReintroduceArguments', () async {
      for (final thirdCallId in <String?>['c3', null]) {
        final pendingId = 'p-r7-m01-invrev-${thirdCallId ?? "null"}';
        var readStage = 0;
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> _) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: false,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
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
                // Complete live replacement with item 4 (no callId, {"path":"b"})
                // invalidates reverse binding to item 1.
                return _page(<Map<String, Object?>>[
                  toolCallItemJson(
                    id: 4,
                    toolName: 'write_file',
                    argumentsJson: '{"path":"b"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ]);
              }
              if (readStage == 2) {
                // Partial refresh replaces item 4 (no callId) with item 5 (no args).
                return _page(<Map<String, Object?>>[
                  toolCallItemJson(
                    id: 5,
                    toolCallId: thirdCallId,
                    toolName: 'write_file',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ], hasOlder: true);
              }
              return _page(<Map<String, Object?>>[
                _msgItem(100, 'Scrolled away'),
              ], hasOlder: true);
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        final revFuture = transport.sendReverseRequest(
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
        expect(store.state.approvalEvidence[pendingId]?.reverseBoundToolItemId, 1);

        // Stage 1: item 4 replaces item 1 -> reverseContextInvalidated == true.
        expect(await store.refreshActiveThread(), isTrue);
        expect(store.state.approvalEvidence[pendingId]?.reverseContextInvalidated, isTrue);
        expect(store.state.approvalEvidence[pendingId]?.observedToolItemId, 4);
        expect(store.state.pendingApprovalById(pendingId)?.argumentsJson, '{"path":"b"}');

        // Stage 2: partial refresh replaces item 4 with item 5 (no args) -> MUST stay null!
        expect(await store.refreshActiveThread(), isTrue);
        final stage2 = store.state.pendingApprovalById(pendingId);
        expect(stage2?.argumentsJson, isNull);
        expect(stage2?.hasEssentialContext, isFalse);
        expect(store.state.approvalEvidence[pendingId]?.observedToolItemId, 5);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, isNull);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);

        // Stage 3: subsequent paging off-window MUST NOT reintroduce {"path":"a"} or {"path":"b"}!
        expect(await store.refreshActiveThread(), isTrue);
        final stage3 = store.state.pendingApprovalById(pendingId);
        expect(stage3?.argumentsJson, isNull);
        expect(stage3?.hasEssentialContext, isFalse);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) =>
              m['id'] == 'rev-$pendingId' || m['method'] == 'approval/respond'),
          isEmpty,
        );

        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue);
        expect(
          (await revFuture.timeout(const Duration(seconds: 1)))['result'],
          <String, Object?>{'decision': 'deny'},
        );
        store.dispose();
      }
    });

    test('historicalToolWithoutCallIdCannotPopulateDifferentLiveToolArguments', () async {
      // Direction A: live tool (item 4, no args) first -> historical different tool
      // (item 1, no callId, {"path":"old"}) via readOlder CANNOT populate item 4!
      for (final liveHasCallId in <bool>[false, true]) {
        final pendingId = 'p-r7-m01-h2l-${liveHasCallId ? "cid" : "nocid"}';
        final respondCalls = <Map<String, Object?>>[];
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 4,
                    toolCallId: liveHasCallId ? 'c-live' : null,
                    toolName: 'write_file',
                  ),
                  approvalItemJson(id: 5, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              return _page(<Map<String, Object?>>[
                approvalItemJson(id: 5, pendingId: pendingId),
              ], hasOlder: true);
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"old"}',
                ),
              ]);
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
        expect(store.state.approvalEvidence[pendingId]?.observedToolItemId, 4);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, isNull);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse);

        // Refresh drops live item 4 off-window; loadOlder loads historical item 1.
        expect(await store.refreshActiveThread(), isTrue);
        expect(await store.loadOlder(), isTrue);

        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending?.contextAmbiguous, isTrue);
        expect(pending?.argumentsJson, isNull);
        expect(pending?.hasEssentialContext, isFalse);
        expect(store.state.approvalEvidence[pendingId]?.observedToolItemId, 4);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, isNull);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);
        expect(respondCalls, isEmpty);
        store.dispose();
      }

      // Direction B: historical tool (item 1, no callId, {"path":"old"}) first ->
      // partial live refresh with different tool (item 4, no args) CANNOT inherit!
      final respondCallsB = <Map<String, Object?>>[];
      final transportB = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[_msgItem(50, 'Latest')],
            );
          }
          if (method == 'thread/readOlder') {
            return _page(<Map<String, Object?>>[
              toolCallItemJson(
                id: 1,
                toolName: 'write_file',
                argumentsJson: '{"path":"old"}',
              ),
              approvalItemJson(id: 5, pendingId: 'p-r7-m01-hist-first'),
            ]);
          }
          if (method == 'thread/read') {
            return _page(<Map<String, Object?>>[
              toolCallItemJson(
                id: 4,
                toolName: 'write_file',
              ),
              approvalItemJson(id: 5, pendingId: 'p-r7-m01-hist-first'),
            ], hasOlder: true);
          }
          if (method == 'approval/respond') respondCallsB.add(params);
          return const <String, Object?>{};
        },
      );
      final storeB = BothyStore(
        transportFactory: () async => transportB,
        deviceBridge: FakeDeviceBridge(),
      );
      await storeB.connect();
      expect(await storeB.loadOlder(), isTrue);
      expect(storeB.state.approvalEvidence['p-r7-m01-hist-first']?.observedToolItemId, 1);

      expect(await storeB.refreshActiveThread(), isTrue);
      final afterLive = storeB.state.pendingApprovalById('p-r7-m01-hist-first');
      expect(afterLive?.argumentsJson, isNull);
      expect(afterLive?.hasEssentialContext, isFalse);
      expect(await storeB.decideApproval('p-r7-m01-hist-first', ApprovalDecision.approve), isFalse);
      expect(respondCallsB, isEmpty);
      storeB.dispose();
    });
  });

  group('R7-M02 — Partial Transcript Explicit Tool Contradiction Revocation (Store)', () {
    test('partialPrefixMovedApprovalCannotUseFollowingObservedTool', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final pendingId = 'p-r7-m02-move-${reverseBacked ? "rev" : "tx"}';
        final respondCalls = <Map<String, Object?>>[];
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
                    toolName: 'delete_file',
                    argumentsJson: '{"path":"/etc/hosts"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              return _page(<Map<String, Object?>>[
                approvalItemJson(id: 2, pendingId: pendingId),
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
              toolName: 'delete_file',
              argumentsJson: '{"path":"/etc/hosts"}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isTrue);

        // Move approval 2 BEFORE tool 1 on a partial transcript (hasOlder == true, no turn start).
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 2,
          'beforeItemId': 1,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        // 1. Intermediate state: tool observation MUST be revoked!
        final evMid = store.state.approvalEvidence[pendingId];
        expect(evMid?.toolObservationRevoked, isTrue);
        expect(evMid?.reverseContextInvalidated, isTrue);
        expect(evMid?.observedToolItemId, isNull);
        expect(evMid?.observedArguments, isNull);
        final mid = store.state.pendingApprovalById(pendingId);
        expect(mid?.argumentsJson, isNull);
        expect(mid?.hasEssentialContext, isFalse);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);

        // 2. Post-refresh partial state MUST stay revoked!
        expect(await store.refreshActiveThread(), isTrue);
        final after = store.state.pendingApprovalById(pendingId);
        expect(after?.argumentsJson, isNull);
        expect(after?.hasEssentialContext, isFalse);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);
        expect(respondCalls, isEmpty);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
        );

        // 3. Deny still succeeds.
        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue);
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'deny'},
          );
        } else {
          expect(respondCalls.single['decision'], 'deny');
        }
        store.dispose();
      }
    });

    test('partialPrefixFinishedToolCannotRemainApprovable', () async {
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
        final pendingId = 'p-r7-m02-fin-$label';
        final respondCalls = <Map<String, Object?>>[];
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
              return _page(<Map<String, Object?>>[
                _msgItem(100, 'Partial page'),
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

        // Tool 1 finishes with terminalStatus on a partial transcript (hasOlder == true).
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: '{"path":"a"}',
            status: terminalStatus,
            finishedAt: terminalStatus == 'CANCELLED' ? null : 1005,
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        // 1. Intermediate state revoked!
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.toolObservationRevoked, isTrue, reason: label);
        expect(ev?.reverseContextInvalidated, isTrue, reason: label);
        expect(ev?.observedArguments, isNull, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);

        // 2. Post-refresh off-window state stays revoked!
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue, reason: label);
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

    test('partialPrefixRemovedToolCannotRemainApprovable', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final pendingId = 'p-r7-m02-rm-${reverseBacked ? "rev" : "tx"}';
        final respondCalls = <Map<String, Object?>>[];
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
              return _page(<Map<String, Object?>>[
                approvalItemJson(id: 2, pendingId: pendingId),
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

        // Explicitly remove observed tool item 1 on a partial transcript.
        transport.emitNotification('item/removed', <String, Object?>{
          'threadId': 't1',
          'itemId': 1,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        // 1. Intermediate state revoked!
        expect(store.state.approvalEvidence[pendingId]?.toolObservationRevoked, isTrue);
        expect(store.state.approvalEvidence[pendingId]?.reverseContextInvalidated, isTrue);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);

        // 2. Post-refresh state stays revoked!
        expect(await store.refreshActiveThread(), isTrue);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse);
        expect(respondCalls, isEmpty);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
        );

        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue);
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'deny'},
          );
        } else {
          expect(respondCalls.single['decision'], 'deny');
        }
        store.dispose();
      }
    });

    test('offWindowApprovalRevokesObservedToolOnTerminalUpdate', () async {
      final variants = <(String status, bool reverseBacked)>[
        ('DONE', false),
        ('FAILED', false),
        ('DONE', true),
        ('FAILED', true),
      ];

      for (final (terminalStatus, reverseBacked) in variants) {
        final label = '$terminalStatus-${reverseBacked ? "rev" : "tx"}';
        final pendingId = 'p-r7-m02-offwin-$label';
        final respondCalls = <Map<String, Object?>>[];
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
              return _page(<Map<String, Object?>>[
                _msgItem(100, 'Approval scrolled off-window'),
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

        // Scroll approval & tool off-window with NO contradiction -> remains approvable!
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isTrue, reason: label);

        // Live terminal update arrives for observed tool 1 while approval 2 is off-window!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: '{"path":"a"}',
            status: terminalStatus,
            finishedAt: 1010,
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        // 1. Intermediate off-window state MUST be revoked!
        expect(store.state.approvalEvidence[pendingId]?.toolObservationRevoked, isTrue, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.reverseContextInvalidated, isTrue, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);

        // 2. Subsequent partial refresh keeps it revoked!
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue, reason: label);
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
