import 'dart:convert';

import 'package:bothy_mobile/protocol/bothy_client.dart';
import 'package:bothy_mobile/protocol/interaction_models.dart';
import 'package:bothy_mobile/protocol/json_rpc.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/protocol/rpc_peer.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';
import 'package:bothy_mobile/transport/platform_channel_transport.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('JsonRpcCodec', () {
    test('encodes without jsonrpc field and preserves int vs string IDs', () {
      final intFrame = JsonRpcCodec.encode(
        const JsonRpcRequest(
          id: JsonRpcId.integer(42),
          method: 'thread/list',
          params: <String, Object?>{},
        ),
      );
      final decodedInt = jsonDecode(intFrame) as Map<String, Object?>;
      expect(decodedInt.containsKey('jsonrpc'), isFalse);
      expect(decodedInt['id'], isA<int>());
      expect(decodedInt['id'], 42);

      final strMsg = JsonRpcCodec.decode(
        '{"id":"42","method":"approval/request","params":{"pendingId":"p1"}}',
      );
      expect(strMsg, isA<JsonRpcRequest>());
      final req = strMsg as JsonRpcRequest;
      expect(req.id.isString, isTrue);
      expect(req.id.raw, '42');
      expect(req.id.key, isNot(const JsonRpcId.integer(42).key));

      final replyFrame = JsonRpcCodec.encode(
        JsonRpcResponse.result(
          id: req.id,
          result: const <String, Object?>{'decision': 'approve'},
        ),
      );
      final decodedReply = jsonDecode(replyFrame) as Map<String, Object?>;
      expect(decodedReply['id'], '42');
      expect(decodedReply['id'], isA<String>());
      expect(decodedReply.containsKey('jsonrpc'), isFalse);
    });
  });

  group('RpcPeer & BothyClient handshake', () {
    test('buffers early notifications during initialize and preserves reverse RPC IDs', () async {
      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) async {
          if (method == 'initialize') {
            expect(params['clientInfo'], <String, Object?>{
              'name': 'bothy-mobile',
              'version': kBothyMobileVersion,
              'title': 'Bothy Mobile',
            });
            // Server pushes an early notification BEFORE responding to initialize!
            transport.emitNotification('item/delta', <String, Object?>{
              'threadId': 't1',
              'itemId': 10,
              'delta': ' world',
            });
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 10,
                  'role': 'ASSISTANT',
                  'content': 'Hello',
                },
              ],
            );
          }
          return const <String, Object?>{};
        },
      );

      final receivedLive = <String>[];
      final client = BothyClient(
        transport: transport,
        onNotification: (JsonRpcNotification n) => receivedLive.add(n.method),
      );
      client.onApprovalRequest = (ApprovalRequest req) async {
        expect(req.pendingId, 'p-str');
        return ApprovalDecision.deny;
      };

      final handshake = await client.startHandshake();
      expect(handshake.earlyNotifications, hasLength(1));
      expect(handshake.earlyNotifications.first.method, 'item/delta');
      expect(receivedLive, isEmpty);

      var state = BothyState.fromInitialize(handshake.initializeResult);
      for (final early in handshake.earlyNotifications) {
        state = state.applyNotification(early);
      }
      expect((state.items.single as MessageItem).content, 'Hello world');

      await client.finishHandshake(inFront: true);
      expect(
        transport.sentMethods,
        equals(<String>['initialize', 'initialized', 'app/inFront']),
      );

      // Reverse RPC with String ID "srv-1" AND numeric ID 1 (same as client ID 1!)
      final strReply = await transport.sendReverseRequest(
        id: 'srv-1',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 't1',
          'itemId': 11,
          'pendingId': 'p-str',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'delete_file',
        },
      );
      expect(strReply['id'], 'srv-1');
      expect(strReply['result'], <String, Object?>{'decision': 'deny'});

      await client.close();
    });

    test('fails pending requests cleanly on transport close and timeout', () async {
      final slowTransport = FixtureTransport();
      slowTransport.sendHook = (String _) async {
        await Future<void>.delayed(const Duration(milliseconds: 200));
      };
      final peer = RpcPeer(
        transport: slowTransport,
        defaultTimeout: const Duration(milliseconds: 40),
      );

      await expectLater(
        peer.request('thread/list'),
        throwsA(
          isA<JsonRpcException>().having(
            (JsonRpcException e) => e.message,
            'message',
            contains('timed out'),
          ),
        ),
      );
      await peer.close();

      // Disconnect during in-flight request fails with CONNECTION_CLOSED (-32003)
      final closingTransport = FixtureTransport();
      final peer2 = RpcPeer(transport: closingTransport);
      final future = peer2.request('thread/list');
      final expectation = expectLater(
        future,
        throwsA(
          isA<JsonRpcException>().having(
            (JsonRpcException e) => e.code,
            'code',
            JsonRpcErrorCodes.connectionClosed,
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      await closingTransport.close();
      await expectation;
      await peer2.close();
    });

    test('BothyStore recognizes structured IOS_RUNTIME_PENDING without looping', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return const FixtureRpcError(
              JsonRpcErrorCodes.connectionClosed,
              'Embedded iOS runtime pending',
              data: <String, Object?>{
                'code': 'IOS_RUNTIME_PENDING',
                'retryable': false,
              },
            );
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(
          status: const DeviceStatus(platform: 'ios'),
        ),
      );

      await store.connect();
      expect(store.state.connectionPhase, ConnectionPhase.error);
      expect(store.state.isIosRuntimePending, isTrue);
      expect(
        transport.sentMethods.where((String m) => m == 'initialize').length,
        1,
      );
      store.dispose();
    });
  });

  group('PlatformChannelTransport', () {
    tearDown(() {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMessageHandler(kProtocolChannelName, null);
      messenger.setMockMethodCallHandler(
        const MethodChannel(kProtocolControlChannelName),
        null,
      );
    });

    test('enforces strict ok ACK, generation-scoped protocol_control, terminal ACK closure, and immediate inbound ok ACK', () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const codec = StringCodec();
      final controlCalls = <(String, Object?)>[];
      var nextGen = 0;
      String? nextAck = 'ok';

      messenger.setMockMethodCallHandler(
        const MethodChannel(kProtocolControlChannelName),
        (MethodCall call) async {
          controlCalls.add((call.method, call.arguments));
          if (call.method == 'connect') return ++nextGen;
          return true;
        },
      );
      messenger.setMockMessageHandler(kProtocolChannelName, (ByteData? _) async {
        return nextAck == null ? null : codec.encodeMessage(nextAck);
      });

      final transport = await PlatformChannelTransport.open();
      expect(transport.generation, 1);
      expect(controlCalls.map(((String, Object?) c) => c.$1).toList(), equals(<String>['connect']));

      final inbound = <String>[];
      final sub = transport.incoming.listen(inbound.add);

      // Inbound frame must be acked immediately with 'ok'.
      String? inboundAck;
      await messenger.handlePlatformMessage(
        kProtocolChannelName,
        codec.encodeMessage('{"method":"ping","params":{}}'),
        (ByteData? rawAck) {
          inboundAck = codec.decodeMessage(rawAck);
        },
      );
      expect(inboundAck, 'ok');
      await Future<void>.delayed(Duration.zero);
      expect(inbound, equals(<String>['{"method":"ping","params":{}}']));

      // Outbound exact 'ok' succeeds.
      await transport.send('{"id":1,"method":"thread/list","params":{}}');

      // Explicit close sends disconnect carrying generation 1.
      await sub.cancel();
      await transport.close();
      expect(controlCalls.last.$1, 'disconnect');
      expect(controlCalls.last.$2, <String, Object?>{'generation': 1});

      // Terminal null ACK throws TransportException and closes transport immediately!
      final transport2 = await PlatformChannelTransport.open();
      nextAck = null;
      await expectLater(
        transport2.send('{"id":2,"method":"thread/list","params":{}}'),
        throwsA(isA<TransportException>()),
      );
      expect(transport2.isClosed, isTrue);
      await transport2.done;

      // Terminal error:not_connected ACK throws TransportException and closes transport!
      final transport3 = await PlatformChannelTransport.open();
      nextAck = 'error:not_connected';
      await expectLater(
        transport3.send('{"id":3,"method":"thread/list","params":{}}'),
        throwsA(isA<TransportException>()),
      );
      expect(transport3.isClosed, isTrue);
      await transport3.done;
    });
  });
}
