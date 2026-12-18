import 'package:bothy_mobile/protocol/settings_models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('Protocol v3 Store Hardening', () {
    test('provider save blocks blank key across origin/provider change and profile mismatch', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          switch (method) {
            case 'initialize':
              return sampleInitializeResult();
            case 'config/get':
              return sampleConfigSnapshot(
                providerId: 'openai',
                baseUrl: 'https://api.openai.com/v1',
                model: 'gpt-4o',
                hasApiKey: true,
              );
            case 'config/connect':
              return sampleConfigSnapshot(
                providerId: params['providerId']?.toString() ?? 'openai',
                baseUrl: params['baseUrl']?.toString() ?? 'https://api.openai.com/v1',
                model: params['model']?.toString() ?? 'gpt-4o',
                hasApiKey: true,
              );
            case 'session/list':
              return const <String, Object?>{'items': <Object?>[]};
            default:
              return const <String, Object?>{};
          }
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Cross-origin with blank key -> refused without RPC.
      expect(
        await store.saveProvider(
          provider: ModelProvider.openai,
          endpoint: ProviderEndpoint.chatCompletions,
          model: 'gpt-4o',
          baseUrl: 'https://evil.example.com/v1',
          apiKey: '',
          expectedProfileId: 'openai',
        ),
        isFalse,
      );
      // Provider type change with blank key -> refused without RPC.
      expect(
        await store.saveProvider(
          provider: ModelProvider.anthropic,
          endpoint: ProviderEndpoint.messages,
          model: 'claude-3-7',
          baseUrl: 'https://api.openai.com/v1',
          apiKey: '',
          expectedProfileId: 'openai',
        ),
        isFalse,
      );
      // Profile mismatch -> refused without RPC.
      expect(
        await store.saveProvider(
          provider: ModelProvider.openai,
          endpoint: ProviderEndpoint.chatCompletions,
          model: 'gpt-4o-mini',
          baseUrl: 'https://api.openai.com/v1',
          apiKey: '',
          expectedProfileId: 'other-profile',
        ),
        isFalse,
      );
      expect(
        calls.where(((String, Map<String, Object?>) c) => c.$1 == 'config/connect'),
        isEmpty,
      );

      // Same-origin (normalized port 443) with blank key -> allowed.
      expect(
        await store.saveProvider(
          provider: ModelProvider.openai,
          endpoint: ProviderEndpoint.chatCompletions,
          model: 'gpt-4o-mini',
          baseUrl: 'HTTPS://API.OPENAI.COM:443/v2',
          apiKey: '',
          expectedProfileId: 'openai',
        ),
        isTrue,
      );
      expect(
        calls.where(((String, Map<String, Object?>) c) => c.$1 == 'config/connect'),
        hasLength(1),
      );
      store.dispose();
    });

    test('disconnect fails closed on pending reverse approvals without approving', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          switch (method) {
            case 'initialize':
              return sampleInitializeResult();
            case 'config/get':
              return sampleConfigSnapshot();
            case 'session/list':
              return const <String, Object?>{'items': <Object?>[]};
            default:
              return const <String, Object?>{};
          }
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final replyFuture = transport.sendReverseRequest(
        id: 'ap-req-1',
        method: 'approval/request',
        params: const <String, Object?>{
          'approvalId': 'ap-1',
          'sessionId': 's1',
          'toolName': 'createOrder',
          'argumentsJson': '{"amount":99}',
        },
      );
      await Future<void>.delayed(Duration.zero);
      expect(store.state.pendingApprovals, hasLength(1));

      await store.disconnect();
      final reply = await replyFuture;
      expect(reply['error'], isNotNull);
      expect(reply.containsKey('result'), isFalse);
      store.dispose();
    });
  });
}
