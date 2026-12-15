import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/protocol/rpc_peer.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:bothy_mobile/transport/platform_channel_transport.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

/// Registers Round-2 store/transport hardening tests covering MOBILE-01 through MOBILE-05.
void registerHardeningStoreR2ApprovalTests() {
  group('MOBILE-01 — Strict Approval Attribution (Store)', () {
    test('approvalNeverUsesToolCallFollowingItsTranscriptRow', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'approval',
                  'id': 10,
                  'turnId': 'turn-1',
                  'pendingId': 'p-before-call',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1000,
                },
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 11,
                  'turnId': 'turn-1',
                  'toolName': 'delete_file',
                  'argumentsJson': '{"path":"/etc/hosts"}',
                  'status': 'RUNNING',
                  'startedAt': 1001,
                },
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

      final pending = store.state.pendingApprovalById('p-before-call');
      expect(pending, isNotNull);
      expect(pending!.toolName, isEmpty);
      expect(pending.argumentsJson, isNull);
      expect(pending.hasEssentialContext, isFalse);

      // BothyStore.decideApproval MUST refuse Approve without valid preceding context.
      expect(
        await store.decideApproval('p-before-call', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond'),
        isEmpty,
      );

      // Explicit Deny remains safe and allowed.
      expect(
        await store.decideApproval('p-before-call', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        calls.where(((String, Map<String, Object?>) c) =>
            c.$1 == 'approval/respond' && c.$2['decision'] == 'deny'),
        hasLength(1),
      );
      store.dispose();
    });

    test('reverseApprovalNeverBorrowsArgumentsFromAnotherTool', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 20,
                  'turnId': 'turn-1',
                  'toolName': 'read_file',
                  'argumentsJson': '{"path":"safe.txt"}',
                  'status': 'RUNNING',
                  'startedAt': 1000,
                },
                <String, Object?>{
                  'type': 'approval',
                  'id': 21,
                  'turnId': 'turn-1',
                  'pendingId': 'p-mismatch',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1001,
                },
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

      final reverseReply = transport.sendReverseRequest(
        id: 'rev-mismatch',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 't1',
          'itemId': 21,
          'pendingId': 'p-mismatch',
          'domain': 'files',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'delete_file',
        },
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-mismatch');
      expect(pending, isNotNull);
      expect(pending!.toolName, 'delete_file');
      expect(pending.argumentsJson, isNull);
      expect(pending.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);

      // Approving mismatched/ambiguous attribution MUST be refused in store.
      expect(
        await store.decideApproval('p-mismatch', ApprovalDecision.approve),
        isFalse,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      // Denying succeeds and settles the reverse waiter.
      expect(
        await store.decideApproval('p-mismatch', ApprovalDecision.deny),
        isTrue,
      );
      final reply = await reverseReply;
      expect(reply['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    test('ambiguousApprovalContextCannotBeApproved', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 30,
                  'turnId': 'turn-1',
                  'toolName': 'read_file',
                  'argumentsJson': '{"path":"a.txt"}',
                  'status': 'RUNNING',
                  'startedAt': 1000,
                },
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 31,
                  'turnId': 'turn-1',
                  'toolName': 'delete_file',
                  'argumentsJson': '{"path":"b.txt"}',
                  'status': 'RUNNING',
                  'startedAt': 1001,
                },
                <String, Object?>{
                  'type': 'approval',
                  'id': 32,
                  'turnId': 'turn-1',
                  'pendingId': 'p-ambig',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1002,
                },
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

      final pending = store.state.pendingApprovalById('p-ambig');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);

      expect(
        await store.decideApproval('p-ambig', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond'),
        isEmpty,
      );
      expect(
        await store.decideApproval('p-ambig', ApprovalDecision.deny),
        isTrue,
      );
      store.dispose();
    });
  });

  group('MOBILE-02 — Terminal Approvals & Bounded Recovery (Store)', () {
    test('expiredApprovalRejectsLateReverseRpc', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) =>
            method == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Resolution arrives FIRST.
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-expired',
        'status': 'EXPIRED',
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Late reverse RPC MUST be immediately rejected (-32001) and never resurrected.
      final reply = await transport.sendReverseRequest(
        id: 'rev-late-exp',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 't1',
          'itemId': 40,
          'pendingId': 'p-expired',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'delete_file',
          'argumentsJson': '{"path":"x"}',
        },
      );
      expect((reply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.reverseApprovals, isEmpty);
      expect(transport.pendingReverseWaiterCount, 0);
      store.dispose();
    });

    test('terminalTranscriptBeforeReverseRpcCannotReopenApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'approval',
                  'id': 41,
                  'pendingId': 'p-already-denied',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'DENIED',
                  'createdAt': 1000,
                },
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

      final reply = await transport.sendReverseRequest(
        id: 'rev-late-denied',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 't1',
          'itemId': 41,
          'pendingId': 'p-already-denied',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'delete_file',
          'argumentsJson': '{"path":"x"}',
        },
      );
      expect((reply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.reverseApprovals, isEmpty);
      store.dispose();
    });

    test('approvalResolvedWhileDifferentThreadIsActiveCannotRemainActionable', () async {
      var threadASnapshotStatus = 'PENDING';
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 'thread-A',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 1,
                  'turnId': 'turn-a',
                  'toolName': 'write_file',
                  'argumentsJson': '{"path":"a.txt"}',
                  'status': 'RUNNING',
                  'startedAt': 1000,
                },
                <String, Object?>{
                  'type': 'approval',
                  'id': 2,
                  'turnId': 'turn-a',
                  'pendingId': 'p-thread-a',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1001,
                },
              ],
            );
          }
          if (method == 'thread/select' || method == 'thread/read') {
            final tid = params['threadId']?.toString() ?? '';
            if (tid == 'thread-B') {
              return <String, Object?>{
                'threadId': 'thread-B',
                'hasOlder': false,
                'items': const <Object?>[],
              };
            }
            return <String, Object?>{
              'threadId': 'thread-A',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'approval',
                  'id': 2,
                  'turnId': 'turn-a',
                  'pendingId': 'p-thread-a',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': threadASnapshotStatus,
                  'createdAt': 1001,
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

      final reverseFuture = transport.sendReverseRequest(
        id: 'rev-a',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 'thread-A',
          'itemId': 2,
          'pendingId': 'p-thread-a',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'write_file',
          'argumentsJson': '{"path":"a.txt"}',
        },
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-thread-a'), isNotNull);

      // Switch to thread-B; approval resolves on server without delivering approval/resolved.
      threadASnapshotStatus = 'EXPIRED';
      expect(await store.selectThread('thread-B'), isTrue);

      // Reverse waiter settled cleanly and approval is NOT actionable while on thread-B!
      final reply = await reverseFuture;
      expect((reply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovalById('p-thread-a'), isNull);
      expect(store.state.pendingApprovals, isEmpty);

      // Returning to thread-A loads authoritative EXPIRED snapshot -> stays non-actionable & terminal!
      expect(await store.selectThread('thread-A'), isTrue);
      expect(store.state.pendingApprovalById('p-thread-a'), isNull);
      expect(store.state.terminalApprovalIds, contains('p-thread-a'));
      store.dispose();
    });

    test('respondingApprovalRecoversWhenResolutionNotificationIsAbsent', () async {
      var readThreadStatus = 'APPROVED';
      var readThreadCalls = 0;

      FixtureTransport buildTransport() => FixtureTransport(
            onRequest: (String method, Map<String, Object?> params) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  items: <Map<String, Object?>>[
                    <String, Object?>{
                      'type': 'toolCall',
                      'id': 1,
                      'turnId': 'turn-1',
                      'toolName': 'write_file',
                      'argumentsJson': '{"path":"a.txt"}',
                      'status': 'RUNNING',
                      'startedAt': 1000,
                    },
                    <String, Object?>{
                      'type': 'approval',
                      'id': 2,
                      'turnId': 'turn-1',
                      'pendingId': 'p-recover',
                      'domain': 'files',
                      'mode': 'ASK_EVERY_TIME',
                      'status': 'PENDING',
                      'createdAt': 1001,
                    },
                  ],
                );
              }
              if (method == 'thread/read') {
                readThreadCalls++;
                return <String, Object?>{
                  'threadId': 't1',
                  'hasOlder': false,
                  'items': <Map<String, Object?>>[
                    <String, Object?>{
                      'type': 'toolCall',
                      'id': 1,
                      'turnId': 'turn-1',
                      'toolName': 'write_file',
                      'argumentsJson': '{"path":"a.txt"}',
                      'status': 'RUNNING',
                      'startedAt': 1000,
                    },
                    <String, Object?>{
                      'type': 'approval',
                      'id': 2,
                      'turnId': 'turn-1',
                      'pendingId': 'p-recover',
                      'domain': 'files',
                      'mode': 'ASK_EVERY_TIME',
                      'status': readThreadStatus,
                      'createdAt': 1001,
                    },
                  ],
                };
              }
              return const <String, Object?>{};
            },
          );

      // Case A: server resolved approval but approval/resolved notification was dropped.
      final store = BothyStore(
        transportFactory: () async => buildTransport(),
        deviceBridge: FakeDeviceBridge(),
        approvalResponseTimeout: const Duration(milliseconds: 40),
      );
      await store.connect();
      expect(await store.decideApproval('p-recover', ApprovalDecision.approve), isTrue);
      expect(store.state.respondingApprovalIds, contains('p-recover'));

      await Future<void>.delayed(const Duration(milliseconds: 90));
      expect(readThreadCalls, 1);
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(store.state.pendingApprovalById('p-recover'), isNull);
      expect(store.state.terminalApprovalIds, contains('p-recover'));
      store.dispose();

      // Case B: server still shows PENDING after timeout -> responding clears so user can retry!
      readThreadStatus = 'PENDING';
      readThreadCalls = 0;
      final store2 = BothyStore(
        transportFactory: () async => buildTransport(),
        deviceBridge: FakeDeviceBridge(),
        approvalResponseTimeout: const Duration(milliseconds: 40),
      );
      await store2.connect();
      expect(await store2.decideApproval('p-recover', ApprovalDecision.approve), isTrue);
      expect(store2.state.respondingApprovalIds, contains('p-recover'));

      await Future<void>.delayed(const Duration(milliseconds: 90));
      expect(readThreadCalls, 1);
      expect(store2.state.respondingApprovalIds, isEmpty);
      expect(store2.state.pendingApprovalById('p-recover'), isNotNull);
      expect(store2.lastActionError, isNotNull);
      store2.dispose();
    });
  });

  group('MOBILE-03 — Reverse Responder Settlement (Store)', () {
    test('failedReverseReplyAndFallbackLeaveNoOutstandingReverseWaiters', () async {
      final calls = <(String, Map<String, Object?>)>[];
      var failFirstReverseSend = true;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'approval',
                  'id': 50,
                  'pendingId': 'pend-fail',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1000,
                },
              ],
            );
          }
          return const <String, Object?>{};
        },
      );
      transport.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (failFirstReverseSend && decoded['id'] == 'rev-orphan-check') {
          failFirstReverseSend = false;
          throw const TransportException('Transient reverse send error');
        }
      };

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Keep the reverse-request future (NO unawaited!).
      final reverseFuture = transport.sendReverseRequest(
        id: 'rev-orphan-check',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 't1',
          'itemId': 50,
          'pendingId': 'pend-fail',
          'domain': 'files',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'write_file',
          'argumentsJson': '{"path":"a.txt"}',
        },
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(transport.pendingReverseWaiterCount, 1);

      // Initial reverse reply send fails -> remains recoverable, waiter not orphaned!
      expect(await store.decideApproval('pend-fail', ApprovalDecision.approve), isFalse);
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(transport.pendingReverseWaiterCount, 1);

      // Fallback routes via approval/respond AND explicitly settles the original reverse RPC waiter!
      expect(await store.decideApproval('pend-fail', ApprovalDecision.approve), isTrue);
      expect(
        calls.any(((String, Map<String, Object?>) c) =>
            c.$1 == 'approval/respond' && c.$2['pendingId'] == 'pend-fail'),
        isTrue,
      );

      // Original reverse-request future MUST settle cleanly WITHOUT closing the fixture!
      final reverseReply = await reverseFuture.timeout(const Duration(seconds: 1));
      expect(reverseReply['id'], 'rev-orphan-check');
      expect((reverseReply['error'] as Map<String, Object?>)['code'], -32002);
      expect(transport.pendingReverseWaiterCount, 0);
      expect(transport.isClosed, isFalse);

      store.dispose();
    });
  });

  group('MOBILE-04 — Connect-Time Disconnect Buffering (Transport)', () {
    test('oldDisconnectDuringPendingConnectCannotCloseNewGeneration', () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const codec = StringCodec();
      const methodCodec = StandardMethodCodec();
      final connectGate = Completer<int>();
      var connectCalled = false;

      addTearDown(() {
        messenger.setMockMessageHandler(kProtocolChannelName, null);
        messenger.setMockMethodCallHandler(
          const MethodChannel(kProtocolControlChannelName),
          null,
        );
      });

      messenger.setMockMethodCallHandler(
        const MethodChannel(kProtocolControlChannelName),
        (MethodCall call) async {
          if (call.method == 'connect') {
            connectCalled = true;
            return connectGate.future;
          }
          return true;
        },
      );
      messenger.setMockMessageHandler(kProtocolChannelName, (ByteData? raw) async {
        final frame = codec.decodeMessage(raw);
        if (frame != null) {
          final decoded = jsonDecode(frame) as Map<String, Object?>;
          if (decoded['id'] != null && decoded['method'] == 'ping') {
            scheduleMicrotask(() {
              messenger.handlePlatformMessage(
                kProtocolChannelName,
                codec.encodeMessage(
                  jsonEncode(<String, Object?>{
                    'id': decoded['id'],
                    'result': <String, Object?>{'pong': true},
                  }),
                ),
                (_) {},
              );
            });
          }
        }
        return codec.encodeMessage('ok');
      });

      final openFuture = PlatformChannelTransport.open();
      await Future<void>.delayed(Duration.zero);
      expect(connectCalled, isTrue);

      // Deliver stale generation 1 onDisconnected WHILE generation 2 connect is in flight!
      await messenger.handlePlatformMessage(
        kProtocolControlChannelName,
        methodCodec.encodeMethodCall(
          const MethodCall('onDisconnected', <String, Object?>{
            'generation': 1,
            'reason': 'stale gen 1 closed',
          }),
        ),
        (_) {},
      );

      // Complete connect with generation 2 -> transport MUST stay open and usable!
      connectGate.complete(2);
      final transport = await openFuture;
      expect(transport.generation, 2);
      expect(transport.isClosed, isFalse);

      final peer = RpcPeer(transport: transport);
      final reply = await peer.request('ping');
      expect(reply, <String, Object?>{'pong': true});
      await peer.close();

      // Verify matching generation disconnect during connect causes open() to throw cleanly.
      final connectGate3 = Completer<int>();
      messenger.setMockMethodCallHandler(
        const MethodChannel(kProtocolControlChannelName),
        (MethodCall call) async {
          if (call.method == 'connect') return connectGate3.future;
          return true;
        },
      );
      final openGen3 = PlatformChannelTransport.open();
      await Future<void>.delayed(Duration.zero);
      await messenger.handlePlatformMessage(
        kProtocolControlChannelName,
        methodCodec.encodeMethodCall(
          const MethodCall('onDisconnected', <String, Object?>{
            'generation': 3,
            'reason': 'gen 3 died during connect',
          }),
        ),
        (_) {},
      );
      connectGate3.complete(3);
      await expectLater(openGen3, throwsA(isA<TransportException>()));
    });
  });

  group('MOBILE-05 — Epoch-Guarded Paging (Store)', () {
    test('olderPageFromPreviousSelectionOfSameThreadCannotCreateHistoryGap', () async {
      final staleReadOlderGate = Completer<Map<String, Object?>>();
      var readOlderCalls = 0;

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 'A',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{'type': 'message', 'id': 20, 'role': 'ASSISTANT', 'content': 'm20'},
                <String, Object?>{'type': 'message', 'id': 21, 'role': 'ASSISTANT', 'content': 'm21'},
              ],
            );
          }
          if (method == 'thread/select') {
            final tid = params['threadId']?.toString();
            if (tid == 'B') {
              return <String, Object?>{'threadId': 'B', 'hasOlder': false, 'items': const <Object?>[]};
            }
            // Refreshed thread A window is [21, 22] with hasOlder=true.
            return <String, Object?>{
              'threadId': 'A',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{'type': 'message', 'id': 21, 'role': 'ASSISTANT', 'content': 'm21'},
                <String, Object?>{'type': 'message', 'id': 22, 'role': 'ASSISTANT', 'content': 'm22'},
              ],
            };
          }
          if (method == 'thread/readOlder') {
            readOlderCalls++;
            if (readOlderCalls == 1) {
              expect(params['beforeItemId'], 20);
              return staleReadOlderGate.future;
            }
            expect(params['beforeItemId'], 21);
            return <String, Object?>{
              'threadId': 'A',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                <String, Object?>{'type': 'message', 'id': 19, 'role': 'ASSISTANT', 'content': 'm19'},
                <String, Object?>{'type': 'message', 'id': 20, 'role': 'ASSISTANT', 'content': 'm20'},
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

      // Start loadOlder(<20) on A.
      final staleFuture = store.loadOlder();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // Switch A -> B -> refreshed A [21, 22].
      expect(await store.selectThread('B'), isTrue);
      expect(await store.selectThread('A'), isTrue);
      expect(store.state.items.map((ConversationItem e) => e.id).toList(), <int>[21, 22]);
      expect(store.state.hasOlderForActive, isTrue);

      // Deliver stale [18, 19], hasOlder=false from earlier selection of A -> MUST be rejected!
      staleReadOlderGate.complete(<String, Object?>{
        'threadId': 'A',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          <String, Object?>{'type': 'message', 'id': 18, 'role': 'ASSISTANT', 'content': 'm18'},
          <String, Object?>{'type': 'message', 'id': 19, 'role': 'ASSISTANT', 'content': 'm19'},
        ],
      });
      expect(await staleFuture, isFalse);
      expect(store.state.items.map((ConversationItem e) => e.id).toList(), <int>[21, 22]);
      expect(store.state.hasOlderForActive, isTrue);

      // Fresh loadOlder(<21) on refreshed A still works cleanly with zero gap!
      expect(await store.loadOlder(), isTrue);
      expect(store.state.items.map((ConversationItem e) => e.id).toList(), <int>[19, 20, 21, 22]);
      expect(store.state.hasOlderForActive, isFalse);
      store.dispose();
    });
  });
}
