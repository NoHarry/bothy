import 'dart:convert';

import 'package:bothy_mobile/protocol/bothy_client.dart';
import 'package:bothy_mobile/protocol/interaction_models.dart';
import 'package:bothy_mobile/protocol/json_rpc.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('JsonRpcCodec (Protocol v3)', () {
    test(
      'encodes without jsonrpc field and preserves int vs string IDs',
      _testJsonRpcCodecV3,
    );
  });

  group('BothyClient Protocol v3 handshake & RPCs', () {
    test(
      'negotiates protocolVersion 3, buffers early notifications, and handles reverse RPC',
      _testHandshakeAndReverseRpc,
    );
  });
}

void _testJsonRpcCodecV3() {
  final intFrame = JsonRpcCodec.encode(
    const JsonRpcRequest(
      id: JsonRpcId.integer(42),
      method: 'session/list',
      params: <String, Object?>{},
    ),
  );
  final decodedInt = jsonDecode(intFrame) as Map<String, Object?>;
  expect(decodedInt.containsKey('jsonrpc'), isFalse);
  expect(decodedInt['id'], 42);

  final strMsg = JsonRpcCodec.decode(
    '{"id":"42","method":"approval/request","params":{"approvalId":"ap1","sessionId":"s1"}}',
  );
  expect(strMsg, isA<JsonRpcRequest>());
  final req = strMsg as JsonRpcRequest;
  expect(req.id.isString, isTrue);
  expect(req.id.key, isNot(const JsonRpcId.integer(42).key));

  final replyFrame = JsonRpcCodec.encode(
    JsonRpcResponse.result(
      id: req.id,
      result: const <String, Object?>{'decision': 'APPROVE_ONCE'},
    ),
  );
  final decodedReply = jsonDecode(replyFrame) as Map<String, Object?>;
  expect(decodedReply['id'], '42');
  expect(decodedReply.containsKey('jsonrpc'), isFalse);
}

FixtureTransport _buildHandshakeTransport() {
  late FixtureTransport transport;
  transport = FixtureTransport(
    onRequest: (String method, Map<String, Object?> params) async {
      if (method == 'initialize') {
        expect(params['clientName'], 'bothy-mobile');
        expect(params['ceiling'], isA<Map<String, Object?>>());
        transport.emitNotification('item/delta', <String, Object?>{
          'sessionId': 's1',
          'turnId': 'turn-1',
          'itemId': 'item-1',
          'text': ' world',
        });
        return sampleInitializeResult();
      }
      if (method == 'turn/start') {
        expect(params['sessionId'], 's1');
        expect(params['inputText'], 'Hello');
        expect(params['reasoningEffort'], 'high');
        return const <String, Object?>{'turnId': 'turn-1'};
      }
      if (method == 'config/setOption') {
        expect(params['key'], 'reasoningEffort');
        expect(params['value'], 'high');
        return sampleConfigSnapshot(reasoningEffort: 'high');
      }
      return const <String, Object?>{};
    },
  );
  return transport;
}

Future<void> _testHandshakeAndReverseRpc() async {
  final transport = _buildHandshakeTransport();
  final receivedLive = <String>[];
  final client = BothyClient(
    transport: transport,
    onNotification: (JsonRpcNotification n) => receivedLive.add(n.method),
  );
  client.onApprovalRequest = (ApprovalRequest req) async {
    expect(req.approvalId, 'ap-1');
    return ApprovalDecision.deny;
  };

  final handshake = await client.startHandshake();
  expect(handshake.initializeResult.protocolVersion, 3);
  expect(handshake.earlyNotifications, hasLength(1));
  expect(receivedLive, isEmpty);

  final state = _applyInitialAndEarly(handshake);
  expect((state.items.single as MessageItem).content, 'Hello world');

  await client.finishHandshake(inFront: true);
  expect(
    transport.sentMethods,
    equals(<String>['initialize', 'initialized', 'app/inFront']),
  );

  final snap = await client.setConfigOption('reasoningEffort', 'high');
  expect(snap.reasoningEffort, 'high');
  expect(await client.startTurn('s1', 'Hello', reasoningEffort: 'high'), 'turn-1');

  await _verifyReverseApproval(transport);
  await client.close();
}

BothyState _applyInitialAndEarly(ConnectHandshake handshake) {
  final initialRead = SessionReadResult.fromJson(
    sampleSessionRead(
      summary: sampleSessionSummary(sessionId: 's1'),
      items: <Map<String, Object?>>[
        sampleSessionItem(
          itemId: 'item-1',
          kind: 'AGENT_MESSAGE',
          text: 'Hello',
        ),
      ],
    ),
  );
  var state = BothyState.fromInitialize(
    handshake.initializeResult,
    focusedRead: initialRead,
  );
  for (final early in handshake.earlyNotifications) {
    state = state.applyNotification(early);
  }
  return state;
}

Future<void> _verifyReverseApproval(FixtureTransport transport) async {
  final reply = await transport.sendReverseRequest(
    id: 'srv-1',
    method: 'approval/request',
    params: const <String, Object?>{
      'approvalId': 'ap-1',
      'sessionId': 's1',
      'turnId': 'turn-1',
      'callId': 'call-1',
      'tool': 'createOrder',
      'argumentsJson': '{"sku":"a"}',
      'domain': 'commerce',
      'reason': 'Purchase confirmation required',
    },
  );
  expect(reply['id'], 'srv-1');
  expect((reply['result'] as Map<String, Object?>)['decision'], 'DENY');
}
