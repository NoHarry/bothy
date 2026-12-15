import 'dart:async';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

/// Registers Codex Round 4 approval suspension & older-page terminal regressions (`R4-M04`..`R4-M05`).
void registerHardeningStoreR4LifecycleTests() {
  group('R4-M04 — Historical Rows & Preserved Prefixes Cannot Unsuspend (Store)', () {
    test('olderPendingRowCannotAuthorizeLateReverseUnsuspension', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                approvalItemJson(id: -3, pendingId: 'p-hist-rev'),
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Recent',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                toolCallItemJson(
                  id: 9,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a.txt"}',
                ),
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-hist-rev',
                  status: 'PENDING',
                ),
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

      // Remove row -3 -> suspends p-hist-rev!
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -3,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, contains('p-hist-rev'));

      // Load older page introducing historical PENDING row 10 into state.items!
      expect(await store.loadOlder(), isTrue);
      expect(store.state.suspendedApprovalIds, contains('p-hist-rev'));
      expect(store.state.pendingApprovalById('p-hist-rev'), isNull);

      // Late reverse RPC arrives AFTER older page added row 10 -> MUST NOT unsuspend!
      unawaited(
        transport.sendReverseRequest(
          id: 'rev-hist-late',
          method: 'approval/request',
          params: reverseApprovalParams(
            pendingId: 'p-hist-rev',
            itemId: 10,
            toolName: 'write_file',
            argumentsJson: '{"path":"a.txt"}',
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(store.state.suspendedApprovalIds, contains('p-hist-rev'));
      expect(store.state.pendingApprovalById('p-hist-rev'), isNull);
      expect(
        await store.decideApproval('p-hist-rev', ApprovalDecision.approve),
        isFalse,
      );
      store.dispose();
    });

    test('preservedOlderPrefixCannotUnsuspendRemovedApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                approvalItemJson(id: -3, pendingId: 'p-prefix-susp'),
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Boundary item',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-prefix-susp',
                  status: 'PENDING',
                ),
              ],
            };
          }
          if (method == 'thread/read') {
            // Fresh paginated snapshot overlaps at 50 (preserving older prefix [10])
            // while raw thread.items does NOT contain p-prefix-susp!
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Boundary item',
                },
                <String, Object?>{
                  'type': 'message',
                  'id': 51,
                  'role': 'ASSISTANT',
                  'content': 'Newest',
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

      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -3,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(await store.loadOlder(), isTrue);
      expect(store.state.suspendedApprovalIds, contains('p-prefix-susp'));

      // Fresh refreshActiveThread preserves older prefix [10], MUST NOT unsuspend!
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[10, 50, 51]));
      expect(store.state.suspendedApprovalIds, contains('p-prefix-susp'));
      expect(store.state.pendingApprovalById('p-prefix-susp'), isNull);
      expect(
        await store.decideApproval('p-prefix-susp', ApprovalDecision.approve),
        isFalse,
      );
      store.dispose();
    });

    test('freshDurableReplacementStillRestoresSuspendedApproval', () async {
      var readCount = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                approvalItemJson(id: -3, pendingId: 'p-live-restore'),
                approvalItemJson(id: -4, pendingId: 'p-raw-restore'),
              ],
            );
          }
          if (method == 'thread/read') {
            readCount++;
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(id: 42, pendingId: 'p-live-restore'),
                approvalItemJson(id: 43, pendingId: 'p-raw-restore'),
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

      final revLive = transport.sendReverseRequest(
        id: 'rev-live-restore',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-live-restore',
          itemId: -3,
          toolName: 'write_file',
          argumentsJson: '{"path":"1.txt"}',
        ),
      );
      final revRaw = transport.sendReverseRequest(
        id: 'rev-raw-restore',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-raw-restore',
          itemId: -4,
          toolName: 'write_file',
          argumentsJson: '{"path":"2.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Suspend both by removing ephemeral rows -3 and -4.
      transport.emitNotification('item/removed', <String, Object?>{'threadId': 't1', 'itemId': -3});
      transport.emitNotification('item/removed', <String, Object?>{'threadId': 't1', 'itemId': -4});
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, containsAll(<String>['p-live-restore', 'p-raw-restore']));

      // 1. Fresh live item/started restores p-live-restore.
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 42, pendingId: 'p-live-restore'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, isNot(contains('p-live-restore')));
      expect(store.state.approvalEvidence['p-live-restore']?.anchorItemId, 42);
      expect(store.state.suspendedApprovalIds, contains('p-raw-restore'));

      // 2. Fresh authoritative thread/read with durable row 43 in RAW thread.items restores p-raw-restore!
      expect(await store.refreshActiveThread(), isTrue);
      expect(readCount, 1);
      expect(store.state.suspendedApprovalIds, isNot(contains('p-raw-restore')));
      expect(store.state.approvalEvidence['p-raw-restore']?.anchorItemId, 43);

      expect(await store.decideApproval('p-live-restore', ApprovalDecision.approve), isTrue);
      expect(await store.decideApproval('p-raw-restore', ApprovalDecision.approve), isTrue);
      expect((await revLive)['result'], <String, Object?>{'decision': 'approve'});
      expect((await revRaw)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });
  });

  group('R4-M05 — Raw Older-Page Terminal Evidence Is Monotonic (Store)', () {
    test('olderPageExpiredApprovalSurvivesConcurrentPendingUpdate', () async {
      final readOlderGate = Completer<Map<String, Object?>>();
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Recent item',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') return readOlderGate.future;
          if (method == 'approval/respond') respondCalls.add(params);
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final revFuture = transport.sendReverseRequest(
        id: 'rev-exp-race',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-exp-race',
          itemId: 10,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final loadFuture = store.loadOlder();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // Concurrent PENDING item/updated arrives while thread/readOlder is in flight!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 10, pendingId: 'p-exp-race', status: 'PENDING'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // Raw thread/readOlder completes carrying EXPIRED for row 10!
      readOlderGate.complete(<String, Object?>{
        'threadId': 't1',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          approvalItemJson(id: 10, pendingId: 'p-exp-race', status: 'EXPIRED'),
        ],
      });
      expect(await loadFuture, isTrue);

      final revReply = await revFuture.timeout(const Duration(seconds: 1));
      expect(revReply['result'], isNull);
      expect((revReply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.terminalApprovalIds, contains('p-exp-race'));
      expect(store.state.isApprovalTerminal('p-exp-race'), isTrue);
      expect(store.state.pendingApprovalById('p-exp-race'), isNull);
      expect(await store.decideApproval('p-exp-race', ApprovalDecision.approve), isFalse);
      expect(await store.decideApproval('p-exp-race', ApprovalDecision.deny), isFalse);
      expect(respondCalls, isEmpty);
      store.dispose();
    });

    test('olderPageDeniedApprovalSurvivesLiveRowDeduplication', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Boundary item',
                },
                // Live transcript already holds row 10 with stale PENDING status!
                approvalItemJson(id: 10, pendingId: 'p-den-dedup', status: 'PENDING'),
              ],
            );
          }
          if (method == 'thread/readOlder') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(id: 10, pendingId: 'p-den-dedup', status: 'DENIED'),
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-den-dedup',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-den-dedup',
          itemId: 10,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(await store.loadOlder(), isTrue);

      final revReply = await revFuture.timeout(const Duration(seconds: 1));
      expect(revReply['result'], isNull);
      expect((revReply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.terminalApprovalIds, contains('p-den-dedup'));
      final mergedRow = store.state.items.whereType<ApprovalItem>().single;
      expect(mergedRow.status, ConfirmationStatus.denied);
      expect(await store.decideApproval('p-den-dedup', ApprovalDecision.approve), isFalse);
      expect(await store.decideApproval('p-den-dedup', ApprovalDecision.deny), isFalse);
      expect(respondCalls, isEmpty);
      store.dispose();
    });

    test('concurrentTerminalNotificationStillWinsOverPendingOlderPage', () async {
      final readOlderGate = Completer<Map<String, Object?>>();
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Recent item',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') return readOlderGate.future;
          if (method == 'approval/respond') respondCalls.add(params);
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final revFuture = transport.sendReverseRequest(
        id: 'rev-term-wins',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-term-wins',
          itemId: 10,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final loadFuture = store.loadOlder();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // Concurrent terminal update arrives while older page is still in flight!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 10, pendingId: 'p-term-wins', status: 'DENIED'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // Older page returns stale PENDING for row 10 -> terminal MUST win!
      readOlderGate.complete(<String, Object?>{
        'threadId': 't1',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          approvalItemJson(id: 10, pendingId: 'p-term-wins', status: 'PENDING'),
        ],
      });
      expect(await loadFuture, isTrue);

      final revReply = await revFuture.timeout(const Duration(seconds: 1));
      expect(revReply['result'], isNull);
      expect((revReply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.terminalApprovalIds, contains('p-term-wins'));
      expect(store.state.pendingApprovalById('p-term-wins'), isNull);
      expect(await store.decideApproval('p-term-wins', ApprovalDecision.approve), isFalse);
      expect(await store.decideApproval('p-term-wins', ApprovalDecision.deny), isFalse);
      expect(respondCalls, isEmpty);
      store.dispose();
    });
  });
}
