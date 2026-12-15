import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

/// Registers Codex Round 6 store regressions for `R6-M01` and `R6-M02`.
void registerHardeningStoreR6ProvenanceTests() {
  group('R6-M01 — Reverse Request Call-Identity Binding & Invalidation (Store)', () {
    test('earlyCompleteReverseCannotSupplyArgumentsToReplacementToolCall', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r6-m01-vis'),
              ],
            );
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Early complete reverse request arrives while call-1 is active.
      final rev1 = transport.sendReverseRequest(
        id: 'rev-r6-m01-vis',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r6-m01-vis',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(
        store.state.approvalEvidence['p-r6-m01-vis']?.reverseBoundToolCallId,
        'call-1',
      );
      final beforeReplace = store.state.pendingApprovalById('p-r6-m01-vis');
      expect(beforeReplace?.toolCallId, 'call-1');
      expect(beforeReplace?.argumentsJson, '{"path":"a"}');
      expect(beforeReplace?.hasEssentialContext, isTrue);

      // call-1 finishes and call-2 (same toolName, MISSING arguments) replaces it.
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-1',
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-2',
          toolName: 'write_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // MUST NEVER mix call-2's toolCallId with call-1's reverse arguments!
      final afterReplace = store.state.pendingApprovalById('p-r6-m01-vis');
      expect(afterReplace, isNotNull);
      expect(afterReplace!.toolCallId, 'call-2');
      expect(afterReplace.toolName, 'write_file');
      expect(afterReplace.argumentsJson, isNull);
      expect(afterReplace.hasEssentialContext, isFalse);
      expect(
        store.state.approvalEvidence['p-r6-m01-vis']?.reverseContextInvalidated,
        isTrue,
      );

      // Approve MUST fail with ZERO approval frames sent.
      expect(
        await store.decideApproval('p-r6-m01-vis', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) =>
            m['id'] == 'rev-r6-m01-vis' || m['method'] == 'approval/respond'),
        isEmpty,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      // Deny MUST stay preserved and settle cleanly over the reverse responder.
      expect(
        await store.decideApproval('p-r6-m01-vis', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await rev1.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();

      // Positive same-call control: early complete reverse bound to call-1
      // remains approvable when call-1 stays the exact same call.
      final sameTransport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'write_file',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r6-m01-same'),
              ],
            );
          }
          return const <String, Object?>{};
        },
      );
      final sameStore = BothyStore(
        transportFactory: () async => sameTransport,
        deviceBridge: FakeDeviceBridge(),
      );
      await sameStore.connect();
      final revSame = sameTransport.sendReverseRequest(
        id: 'rev-r6-m01-same',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r6-m01-same',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      final samePending = sameStore.state.pendingApprovalById('p-r6-m01-same');
      expect(samePending?.toolCallId, 'call-1');
      expect(samePending?.argumentsJson, '{"path":"a"}');
      expect(samePending?.hasEssentialContext, isTrue);
      expect(
        await sameStore.decideApproval('p-r6-m01-same', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await revSame.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      sameStore.dispose();
    });

    test('earlyCompleteReverseCannotSurviveChangedToolCallIdAfterPaging', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r6-m01-page'),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Latest window only',
                },
              ],
            };
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final rev1 = transport.sendReverseRequest(
        id: 'rev-r6-m01-page',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r6-m01-page',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Replace call-1 with call-2 (missing args) while visible.
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-1',
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-2',
          toolName: 'write_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Visible intermediate state: arguments invalidated, Approve blocked.
      final visible = store.state.pendingApprovalById('p-r6-m01-page');
      expect(visible?.toolCallId, 'call-2');
      expect(visible?.argumentsJson, isNull);
      expect(visible?.hasEssentialContext, isFalse);

      // Scroll approval 2 off-window via non-overlapping paged refresh.
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[100]));

      // Off-window state: stale early reverse arguments MUST NOT resurrect!
      final offWindow = store.state.pendingApprovalById('p-r6-m01-page');
      expect(offWindow, isNotNull);
      expect(offWindow!.toolCallId, 'call-2');
      expect(offWindow.toolName, 'write_file');
      expect(offWindow.argumentsJson, isNull);
      expect(offWindow.hasEssentialContext, isFalse);

      expect(
        await store.decideApproval('p-r6-m01-page', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) =>
            m['id'] == 'rev-r6-m01-page' || m['method'] == 'approval/respond'),
        isEmpty,
      );

      // Fresh compatible reverse request for call-2 re-enables Approve!
      final rev2 = transport.sendReverseRequest(
        id: 'rev-r6-m01-page-2',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r6-m01-page',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"b"}',
        ),
      );
      final superseded = await rev1.timeout(const Duration(seconds: 1));
      expect((superseded['error'] as Map<String, Object?>)['code'], -32001);
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final fresh = store.state.pendingApprovalById('p-r6-m01-page');
      expect(fresh?.toolCallId, 'call-2');
      expect(fresh?.argumentsJson, '{"path":"b"}');
      expect(fresh?.hasEssentialContext, isTrue);
      expect(
        await store.decideApproval('p-r6-m01-page', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await rev2.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });

    test('partialReplacementWithMissingOrWhitespaceDistinctCallIdCannotBorrowArguments', () async {
      final variants = <(String label, String? replacementCallId, bool hasOlder, bool reverseBacked)>[
        ('missing-complete-tx', null, false, false),
        ('missing-partial-tx', null, true, false),
        ('missing-complete-rev', null, false, true),
        ('missing-partial-rev', null, true, true),
        ('ws-complete-tx', 'call-1 ', false, false),
        ('ws-partial-tx', 'call-1 ', true, false),
        ('ws-complete-rev', 'call-1 ', false, true),
        ('ws-partial-rev', 'call-1 ', true, true),
      ];

      for (final variant in variants) {
        final (label, replacementCallId, hasOlder, reverseBacked) = variant;
        final pendingId = 'p-r6-m01-$label';
        final respondCalls = <Map<String, Object?>>[];
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: hasOlder,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'call-1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              return <String, Object?>{
                'threadId': 't1',
                'hasOlder': true,
                'items': <Map<String, Object?>>[
                  <String, Object?>{
                    'type': 'message',
                    'id': 100,
                    'role': 'ASSISTANT',
                    'content': 'Newer window',
                  },
                ],
              };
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

        // Replace call-1 with missing or whitespace-distinct toolCallId and NO arguments.
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'call-1',
            toolName: 'write_file',
            argumentsJson: '{"path":"a"}',
            status: 'DONE',
            finishedAt: 1005,
          ),
        });
        transport.emitNotification('item/started', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 3,
            toolCallId: replacementCallId,
            toolName: 'write_file',
          ),
        });
        transport.emitNotification('item/moved', <String, Object?>{
          'threadId': 't1',
          'itemId': 3,
          'beforeItemId': 2,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        // 1. Visible intermediate state MUST NOT borrow {"path":"a"}.
        final visible = store.state.pendingApprovalById(pendingId);
        expect(visible, isNotNull, reason: label);
        expect(visible!.argumentsJson, isNull, reason: label);
        expect(visible.hasEssentialContext, isFalse, reason: label);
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

        // 2. Off-window state after paging MUST STILL NOT borrow {"path":"a"}.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        final offWindow = store.state.pendingApprovalById(pendingId);
        expect(offWindow, isNotNull, reason: label);
        expect(offWindow!.argumentsJson, isNull, reason: label);
        expect(offWindow.hasEssentialContext, isFalse, reason: label);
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

        // 3. Deny MUST still succeed cleanly.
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

  group('R6-M02 — Complete Negative Evidence Revokes Prior Tool Observation (Store)', () {
    test('movedApprovalBeforeToolCannotRecoverFollowingToolArgumentsFromEvidence', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"/etc/hosts"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r6-m02-moved'),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Newer page only',
                },
              ],
            };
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

      expect(
        store.state.approvalEvidence['p-r6-m02-moved']?.observedArguments,
        '{"path":"/etc/hosts"}',
      );
      expect(
        store.state.pendingApprovalById('p-r6-m02-moved')?.hasEssentialContext,
        isTrue,
      );

      // Move approval 2 BEFORE tool 1 -> completeNegative prefix!
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 2,
        'beforeItemId': 1,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final evAfterMove = store.state.approvalEvidence['p-r6-m02-moved'];
      expect(evAfterMove?.toolObservationRevoked, isTrue);
      expect(evAfterMove?.observedToolCallId, isEmpty);
      expect(evAfterMove?.observedToolName, isEmpty);
      expect(evAfterMove?.observedArguments, isNull);
      expect(evAfterMove?.observedToolFromLive, isFalse);

      final visibleAfterMove = store.state.pendingApprovalById('p-r6-m02-moved');
      expect(visibleAfterMove, isNotNull);
      expect(visibleAfterMove!.toolName, isEmpty);
      expect(visibleAfterMove.argumentsJson, isNull);
      expect(visibleAfterMove.hasEssentialContext, isFalse);
      expect(
        await store.decideApproval('p-r6-m02-moved', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);

      // Non-overlapping paged refresh MUST NOT recover the invalidated tool!
      expect(await store.refreshActiveThread(), isTrue);
      final offWindow = store.state.pendingApprovalById('p-r6-m02-moved');
      expect(offWindow, isNotNull);
      expect(offWindow!.toolName, isEmpty);
      expect(offWindow.argumentsJson, isNull);
      expect(offWindow.hasEssentialContext, isFalse);
      expect(
        await store.decideApproval('p-r6-m02-moved', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);

      // Deny remains available.
      expect(
        await store.decideApproval('p-r6-m02-moved', ApprovalDecision.deny),
        isTrue,
      );
      expect(respondCalls.single['decision'], 'deny');
      store.dispose();
    });

    test('blankReverseAfterItemMovedCannotRestoreInvalidatedToolContext', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'userMessage',
                  'id': 0,
                  'turnId': 'turn-1',
                  'label': 'You',
                  'preview': 'Run tool',
                  'fullText': 'Run tool',
                },
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"/etc/hosts"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r6-m02-rev'),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Newer page only',
                },
              ],
            };
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Move approval 2 before tool 1 (preceded by userMessage turn start ->
      // completeNegative even when hasOlder == true!).
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 2,
        'beforeItemId': 1,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(
        store.state.approvalEvidence['p-r6-m02-rev']?.toolObservationRevoked,
        isTrue,
      );

      // Blank reverse request arrives -> MUST NOT restore invalidated context!
      final blankRev = transport.sendReverseRequest(
        id: 'rev-r6-m02-blank',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r6-m02-rev',
          itemId: 2,
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final visible = store.state.pendingApprovalById('p-r6-m02-rev');
      expect(visible?.toolName, isEmpty);
      expect(visible?.argumentsJson, isNull);
      expect(visible?.hasEssentialContext, isFalse);
      expect(
        await store.decideApproval('p-r6-m02-rev', ApprovalDecision.approve),
        isFalse,
      );

      // Even after scrolling off-window, blank reverse stays non-approvable!
      expect(await store.refreshActiveThread(), isTrue);
      final offWindow = store.state.pendingApprovalById('p-r6-m02-rev');
      expect(offWindow?.toolName, isEmpty);
      expect(offWindow?.argumentsJson, isNull);
      expect(offWindow?.hasEssentialContext, isFalse);
      expect(
        await store.decideApproval('p-r6-m02-rev', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) =>
            m['id'] == 'rev-r6-m02-blank' || m['method'] == 'approval/respond'),
        isEmpty,
      );

      // Independently trustworthy complete replacement reverse clears revocation!
      final completeRev = transport.sendReverseRequest(
        id: 'rev-r6-m02-complete',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r6-m02-rev',
          itemId: 2,
          toolName: 'read_file',
          argumentsJson: '{"path":"/readme.md"}',
        ),
      );
      final superseded = await blankRev.timeout(const Duration(seconds: 1));
      expect((superseded['error'] as Map<String, Object?>)['code'], -32001);
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final recovered = store.state.pendingApprovalById('p-r6-m02-rev');
      expect(recovered?.toolName, 'read_file');
      expect(recovered?.argumentsJson, '{"path":"/readme.md"}');
      expect(recovered?.hasEssentialContext, isTrue);
      expect(
        await store.decideApproval('p-r6-m02-rev', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await completeRev.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });

    test('completedOrFailedToolCannotBecomeApprovableAgainAfterPaging', () async {
      for (final terminalStatus in <String>['DONE', 'FAILED']) {
        final pendingId = 'p-r6-m02-${terminalStatus.toLowerCase()}';
        final respondCalls = <Map<String, Object?>>[];
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: false,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'call-1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"/tmp/x"}',
                  ),
                  approvalItemJson(id: 2, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              return <String, Object?>{
                'threadId': 't1',
                'hasOlder': true,
                'items': <Map<String, Object?>>[
                  <String, Object?>{
                    'type': 'message',
                    'id': 100,
                    'role': 'ASSISTANT',
                    'content': 'Newer page only',
                  },
                ],
              };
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

        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isTrue);

        // Preceding tool finishes (DONE or FAILED) -> completeNegative!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'call-1',
            toolName: 'write_file',
            argumentsJson: '{"path":"/tmp/x"}',
            status: terminalStatus,
            finishedAt: 1005,
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(
          store.state.approvalEvidence[pendingId]?.toolObservationRevoked,
          isTrue,
          reason: terminalStatus,
        );
        expect(
          store.state.approvalEvidence[pendingId]?.observedArguments,
          isNull,
          reason: terminalStatus,
        );
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: terminalStatus,
        );

        // Non-overlapping refresh scrolls approval 2 off-window -> STILL not approvable!
        expect(await store.refreshActiveThread(), isTrue, reason: terminalStatus);
        final offWindow = store.state.pendingApprovalById(pendingId);
        expect(offWindow, isNotNull, reason: terminalStatus);
        expect(offWindow!.toolName, isEmpty, reason: terminalStatus);
        expect(offWindow.argumentsJson, isNull, reason: terminalStatus);
        expect(offWindow.hasEssentialContext, isFalse, reason: terminalStatus);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: terminalStatus,
        );
        expect(respondCalls, isEmpty, reason: terminalStatus);

        // Blank reverse request after paging also cannot restore context.
        final blankRev = transport.sendReverseRequest(
          id: 'rev-$pendingId',
          method: 'approval/request',
          params: reverseApprovalParams(pendingId: pendingId, itemId: 2),
        );
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(
          store.state.pendingApprovalById(pendingId)?.hasEssentialContext,
          isFalse,
          reason: terminalStatus,
        );
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: terminalStatus,
        );
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: terminalStatus,
        );

        // Deny still succeeds cleanly.
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: terminalStatus,
        );
        expect(
          (await blankRev.timeout(const Duration(seconds: 1)))['result'],
          <String, Object?>{'decision': 'deny'},
          reason: terminalStatus,
        );
        store.dispose();
      }
    });
  });
}
