import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/protocol/json_rpc.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/protocol/rpc_peer.dart';
import 'package:bothy_mobile/protocol/settings_models.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:bothy_mobile/transport/platform_channel_transport.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';
import 'hardening_store_r2_approvals_cases.dart';
import 'hardening_store_r2_state_cases.dart';
import 'hardening_store_r3_cases.dart';
import 'hardening_store_r4_approvals_cases.dart';
import 'hardening_store_r4_lifecycle_cases.dart';
import 'hardening_store_r4_runtime_cases.dart';
import 'hardening_store_r5_anchors_cases.dart';
import 'hardening_store_r5_approvals_cases.dart';
import 'hardening_store_r6_provenance_cases.dart';
import 'hardening_store_r6_reconciliation_cases.dart';
import 'hardening_store_r7_identity_cases.dart';
import 'hardening_store_r7_provenance_cases.dart';
import 'hardening_store_r8_move_cases.dart';
import 'hardening_store_r8_recovery_cases.dart';
import 'hardening_store_r8_tool_cases.dart';
import 'hardening_store_r9_recovery_cases.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('Codex Section 7 — Credential Origin Guards (Store)', () {
    test('1. provider save blocks blank key across origin/provider change and profile mismatch', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'configEditor': <String, Object?>{
                    'profileId': 'prof-a',
                    'profileLabel': 'OpenAI Primary',
                    'provider': 'OPENAI',
                    'endpoint': 'CHAT_COMPLETIONS',
                    'baseUrl': 'https://api.openai.com/v1',
                    'model': 'gpt-4o',
                    'hasApiKey': true,
                  },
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

      // Cross-origin with blank key -> refused without RPC!
      final crossOrigin = await store.saveProvider(
        provider: ModelProvider.openai,
        endpoint: ProviderEndpoint.chatCompletions,
        model: 'gpt-4o',
        baseUrl: 'https://evil.example.com/v1',
        apiKey: '',
        expectedProfileId: 'prof-a',
      );
      expect(crossOrigin, isFalse);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'provider/save'), isEmpty);

      // Provider type change with blank key -> refused without RPC!
      final providerSwitch = await store.saveProvider(
        provider: ModelProvider.anthropic,
        endpoint: ProviderEndpoint.messages,
        model: 'claude-3-7',
        baseUrl: 'https://api.openai.com/v1',
        apiKey: '',
        expectedProfileId: 'prof-a',
      );
      expect(providerSwitch, isFalse);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'provider/save'), isEmpty);

      // Mismatched expectedProfileId -> refused without RPC!
      final wrongProfile = await store.saveProvider(
        provider: ModelProvider.openai,
        endpoint: ProviderEndpoint.chatCompletions,
        model: 'gpt-4o-mini',
        baseUrl: 'https://api.openai.com/v1',
        apiKey: '',
        expectedProfileId: 'prof-other',
      );
      expect(wrongProfile, isFalse);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'provider/save'), isEmpty);

      // Same-origin (normalized port 443 + path change) with blank key -> allowed!
      final sameOrigin = await store.saveProvider(
        provider: ModelProvider.openai,
        endpoint: ProviderEndpoint.chatCompletions,
        model: 'gpt-4o-mini',
        baseUrl: 'HTTPS://API.OPENAI.COM:443/v2',
        apiKey: '',
        expectedProfileId: 'prof-a',
      );
      expect(sameOrigin, isTrue);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'provider/save'), hasLength(1));

      // Cross-origin WITH explicit new key -> allowed!
      final explicitKey = await store.saveProvider(
        provider: ModelProvider.openai,
        endpoint: ProviderEndpoint.chatCompletions,
        model: 'qwen',
        baseUrl: 'https://relay.example.com/v1',
        apiKey: 'sk-fresh',
        expectedProfileId: 'prof-a',
      );
      expect(explicitKey, isTrue);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'provider/save'), hasLength(2));

      store.dispose();
    });

    test('2. MCP save blocks blank credentials with clearSecrets=false across origin change', () async {
      final savedDrafts = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'mcp',
                  'mcpProviders': <Map<String, Object?>>[
                    <String, Object?>{
                      'id': 'mcp-1',
                      'label': 'Docs',
                      'enabled': true,
                      'server': <String, Object?>{
                        'id': 'mcp-1',
                        'label': 'Docs',
                        'kind': 'HTTP',
                        'enabled': true,
                        'url': 'https://docs.example.com/mcp',
                      },
                    },
                  ],
                },
              ],
            );
          }
          if (method == 'mcp/save') {
            savedDrafts.add(params);
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Cross-origin + clearSecrets=false + blank secrets -> refused without RPC!
      final blocked = await store.saveMcpServer(
        const McpServerDraft(
          id: 'mcp-1',
          label: 'Docs',
          url: 'https://attacker.example.net/mcp',
          token: '',
          headers: '',
          clearSecrets: false,
        ),
      );
      expect(blocked.ok, isFalse);
      expect(savedDrafts, isEmpty);

      // Cross-origin + clearSecrets=true -> allowed!
      final cleared = await store.saveMcpServer(
        const McpServerDraft(
          id: 'mcp-1',
          label: 'Docs',
          url: 'https://new-host.example.net/mcp',
          clearSecrets: true,
        ),
      );
      expect(cleared.ok, isTrue);
      expect(savedDrafts, hasLength(1));
      expect(savedDrafts.single['clearSecrets'], isTrue);

      // Same-origin path edit + clearSecrets=false + blank secrets -> allowed!
      final sameOrigin = await store.saveMcpServer(
        const McpServerDraft(
          id: 'mcp-1',
          label: 'Docs',
          url: 'https://docs.example.com:443/v2/mcp',
          clearSecrets: false,
        ),
      );
      expect(sameOrigin.ok, isTrue);
      expect(savedDrafts, hasLength(2));

      store.dispose();
    });
  });

  group('Codex Section 7 — Approvals, Transport & Lifecycle (Store)', () {
    test('3. reverse approval send failure leaves recoverable pending decision and never marks approved', () async {
      final calls = <(String, Map<String, Object?>)>[];
      var failNextReverseReply = true;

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
        if (failNextReverseReply && decoded['id'] == 'rev-1') {
          failNextReverseReply = false;
          throw const TransportException('Simulated reverse send failure');
        }
      };

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final reverseFuture = transport.sendReverseRequest(
        id: 'rev-1',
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

      final firstAttempt = await store.decideApproval(
        'pend-fail',
        ApprovalDecision.approve,
      );
      expect(firstAttempt, isFalse);
      // Must NOT mark approved, must clear respondingApprovalIds, must remain recoverable!
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(store.state.pendingApprovalById('pend-fail'), isNotNull);
      expect(store.state.pendingApprovalById('pend-fail')!.toolName, 'write_file');
      final approvalRow = store.state.items.single as ApprovalItem;
      expect(approvalRow.status, ConfirmationStatus.pending);
      expect(store.lastActionError, isNotNull);

      // Explicit user retry routes via approval/respond, settles reverse waiter, and still waits for approval/resolved!
      final secondAttempt = await store.decideApproval(
        'pend-fail',
        ApprovalDecision.approve,
      );
      expect(secondAttempt, isTrue);
      final reverseReply = await reverseFuture;
      expect((reverseReply['error'] as Map<String, Object?>)['code'], -32002);
      expect(transport.pendingReverseWaiterCount, 0);
      expect(
        calls.any(((String, Map<String, Object?>) c) =>
            c.$1 == 'approval/respond' &&
            c.$2['pendingId'] == 'pend-fail' &&
            c.$2['decision'] == 'approve'),
        isTrue,
      );
      expect(store.state.respondingApprovalIds, contains('pend-fail'));
      expect((store.state.items.single as ApprovalItem).status, ConfirmationStatus.pending);

      // Authoritative server approval/resolved clears responding and transitions status!
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'pend-fail',
        'status': 'APPROVED',
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(store.state.pendingApprovals, isEmpty);
      expect((store.state.items.single as ApprovalItem).status, ConfirmationStatus.approved);

      store.dispose();
    });

    test('4. pre-initialize reverse approval is preserved and transcript-first approval correlates ToolCallItem', () async {
      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) async {
          if (method == 'initialize') {
            // Reverse approval/request arrives BEFORE initialize completes!
            unawaited(
              transport.sendReverseRequest(
                id: 'rev-pre-init',
                method: 'approval/request',
                params: <String, Object?>{
                  'threadId': 't1',
                  'itemId': 12,
                  'pendingId': 'pend-pre-init',
                  'domain': 'calendar',
                  'mode': 'ASK_EVERY_TIME',
                  'toolName': 'create_event',
                  'argumentsJson': '{"title":"Sync"}',
                },
              ),
            );
            await Future<void>.delayed(const Duration(milliseconds: 10));
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 20,
                  'turnId': 'turn-9',
                  'toolName': 'write_file',
                  'argumentsJson': '{"path":"notes.md"}',
                  'status': 'RUNNING',
                  'startedAt': 1000,
                },
                <String, Object?>{
                  'type': 'approval',
                  'id': 21,
                  'turnId': 'turn-9',
                  'pendingId': 'pend-transcript-correlated',
                  'domain': 'write_file',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1001,
                },
                <String, Object?>{
                  'type': 'approval',
                  'id': 31,
                  'turnId': 'turn-orphan',
                  'pendingId': 'pend-missing-context',
                  'domain': 'unknown',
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

      // Pre-initialize reverse approval survived BothyState.fromInitialize!
      final preInit = store.state.pendingApprovalById('pend-pre-init');
      expect(preInit, isNotNull);
      expect(preInit!.toolName, 'create_event');
      expect(preInit.argumentsJson, '{"title":"Sync"}');
      expect(preInit.hasEssentialContext, isTrue);

      // Transcript-first approval correlated with running ToolCallItem in turn-9!
      final correlated = store.state.pendingApprovalById('pend-transcript-correlated');
      expect(correlated, isNotNull);
      expect(correlated!.toolName, 'write_file');
      expect(correlated.argumentsJson, '{"path":"notes.md"}');
      expect(correlated.hasEssentialContext, isTrue);

      // Orphan transcript approval lacks essential context -> blocks blind approval!
      final orphan = store.state.pendingApprovalById('pend-missing-context');
      expect(orphan, isNotNull);
      expect(orphan!.hasEssentialContext, isFalse);

      store.dispose();
    });

    test('6. native onDisconnected and terminal error:not_connected transition BothyStore to disconnected', () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const codec = StringCodec();
      const methodCodec = StandardMethodCodec();
      var nextGen = 0;
      String? nextAck = 'ok';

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
          if (call.method == 'connect') return ++nextGen;
          return true;
        },
      );
      messenger.setMockMessageHandler(kProtocolChannelName, (ByteData? raw) async {
        if (nextAck != 'ok') {
          return nextAck == null ? null : codec.encodeMessage(nextAck);
        }
        final frame = codec.decodeMessage(raw);
        if (frame != null) {
          final decoded = jsonDecode(frame) as Map<String, Object?>;
          final method = decoded['method'];
          final id = decoded['id'];
          if (id != null && method is String) {
            final replyPayload = method == 'initialize'
                ? sampleInitializeResult(activeThreadId: 't1')
                : const <String, Object?>{};
            scheduleMicrotask(() {
              messenger.handlePlatformMessage(
                kProtocolChannelName,
                codec.encodeMessage(
                  jsonEncode(<String, Object?>{'id': id, 'result': replyPayload}),
                ),
                (_) {},
              );
            });
          }
        }
        return codec.encodeMessage('ok');
      });

      final store = BothyStore(deviceBridge: FakeDeviceBridge());
      await store.connect();
      expect(store.state.connectionPhase, ConnectionPhase.connected);

      // Stale onDisconnected (generation 999) must be ignored!
      await messenger.handlePlatformMessage(
        kProtocolControlChannelName,
        methodCodec.encodeMethodCall(
          const MethodCall('onDisconnected', <String, Object?>{
            'generation': 999,
            'reason': 'stale',
          }),
        ),
        (_) {},
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.connectionPhase, ConnectionPhase.connected);

      // Matching onDisconnected (generation 1) transitions store to disconnected!
      await messenger.handlePlatformMessage(
        kProtocolControlChannelName,
        methodCodec.encodeMethodCall(
          const MethodCall('onDisconnected', <String, Object?>{
            'generation': 1,
            'reason': 'server stream closed',
          }),
        ),
        (_) {},
      );
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(store.state.connectionPhase, ConnectionPhase.disconnected);

      // Reconnect (generation 2), then native rejects frame with terminal error:not_connected -> disconnected!
      await store.connect();
      expect(store.state.connectionPhase, ConnectionPhase.connected);
      nextAck = 'error:not_connected';
      final sent = await store.sendMessage('hello');
      expect(sent, isFalse);
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(store.state.connectionPhase, ConnectionPhase.disconnected);

      store.dispose();
    });

    test('7a. overlapping initialize reconnects never detach newest connection', () async {
      final firstInitGate = Completer<Map<String, Object?>>();
      final created = <FixtureTransport>[];

      final store = BothyStore(
        transportFactory: () async {
          final index = created.length;
          late FixtureTransport t;
          t = FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) async {
              if (method == 'initialize') {
                if (index == 0) return firstInitGate.future;
                return sampleInitializeResult(activeThreadId: 'thread-new');
              }
              if (method == 'services/list') {
                return <String, Object?>{
                  'services': <Map<String, Object?>>[
                    <String, Object?>{'id': 'fresh-svc', 'label': 'Fresh Service'},
                  ],
                };
              }
              return const <String, Object?>{};
            },
          );
          created.add(t);
          return t;
        },
        deviceBridge: FakeDeviceBridge(),
      );

      final firstConnect = store.connect();
      await Future<void>.delayed(const Duration(milliseconds: 10));
      // Second connect overlaps while first is stuck in initialize!
      final secondConnect = store.connect();

      await Future.wait(<Future<void>>[firstConnect, secondConnect]);
      expect(created, hasLength(2));
      expect(created[0].isClosed, isTrue);
      expect(created[1].isClosed, isFalse);
      expect(store.state.connectionPhase, ConnectionPhase.connected);
      expect(store.state.activeThreadId, 'thread-new');
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(store.services.map((ServiceView s) => s.id).toList(), <String>['fresh-svc']);

      // Newest transport still receives live notifications cleanly.
      created[1].emitNotification('item/started', <String, Object?>{
        'threadId': 'thread-new',
        'item': <String, Object?>{
          'type': 'message',
          'id': 77,
          'role': 'ASSISTANT',
          'content': 'Alive on gen 2',
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.items, hasLength(1));
      expect((store.state.items.single as MessageItem).content, 'Alive on gen 2');

      store.dispose();
    });

    test('8. delayed thread/select response cannot erase newer deltas or revert focus', () async {
      final select2Gate = Completer<Map<String, Object?>>();
      final select3Gate = Completer<Map<String, Object?>>();

      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(activeThreadId: 'thread-1');
          }
          if (method == 'thread/select') {
            if (params['threadId'] == 'thread-2') return select2Gate.future;
            if (params['threadId'] == 'thread-3') return select3Gate.future;
          }
          return const <String, Object?>{};
        },
      );

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Case A: server emits thread/selected + item/delta BEFORE stale thread/select response arrives.
      final select2Future = store.selectThread('thread-2');
      await Future<void>.delayed(const Duration(milliseconds: 10));
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 'thread-2',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          <String, Object?>{
            'type': 'message',
            'id': 1,
            'role': 'ASSISTANT',
            'content': 'Hello',
          },
        ],
      });
      transport.emitNotification('item/delta', <String, Object?>{
        'threadId': 'thread-2',
        'itemId': 1,
        'delta': ' world!',
      });
      await Future<void>.delayed(const Duration(milliseconds: 25));
      expect((store.state.items.single as MessageItem).content, 'Hello world!');

      // Stale RPC response arrives without the delta -> MUST NOT overwrite!
      select2Gate.complete(<String, Object?>{
        'threadId': 'thread-2',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          <String, Object?>{
            'type': 'message',
            'id': 1,
            'role': 'ASSISTANT',
            'content': 'Hello',
          },
        ],
      });
      await select2Future;
      expect((store.state.items.single as MessageItem).content, 'Hello world!');

      // Case B: overlapping selectThread('thread-2') then selectThread('thread-3') -> late thread-2 cannot revert focus!
      final lateSelect2 = Completer<Map<String, Object?>>();
      final transport2 = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(activeThreadId: 'thread-1');
          }
          if (method == 'thread/select') {
            if (params['threadId'] == 'thread-2') return lateSelect2.future;
            if (params['threadId'] == 'thread-3') return select3Gate.future;
          }
          return const <String, Object?>{};
        },
      );
      final store2 = BothyStore(
        transportFactory: () async => transport2,
        deviceBridge: FakeDeviceBridge(),
      );
      await store2.connect();

      final f2 = store2.selectThread('thread-2');
      final f3 = store2.selectThread('thread-3');
      select3Gate.complete(<String, Object?>{
        'threadId': 'thread-3',
        'hasOlder': false,
        'items': const <Object?>[],
      });
      await f3;
      expect(store2.state.activeThreadId, 'thread-3');

      lateSelect2.complete(<String, Object?>{
        'threadId': 'thread-2',
        'hasOlder': false,
        'items': const <Object?>[],
      });
      await f2;
      expect(store2.state.activeThreadId, 'thread-3');

      store.dispose();
      store2.dispose();
    });

    test('11. rapid stream-toggle taps converge to requested final state without blind retries', () async {
      var serverStream = false;
      var toggleCalls = 0;
      final firstGate = Completer<void>();

      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) async {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'stream': serverStream,
                },
              ],
            );
          }
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            if (toggleCalls == 1) await firstGate.future;
            serverStream = !serverStream;
            transport.emitNotification('state/changed', <String, Object?>{
              'section': <String, Object?>{
                'type': 'model',
                'stream': serverStream,
              },
            });
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      expect(store.state.stream, isFalse);

      // Rapid taps: ON -> OFF -> ON while first call is in flight -> only 1 RPC needed!
      final f1 = store.setStreamEnabled(true);
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(store.isStreamToggleInFlight, isTrue);
      await store.setStreamEnabled(false);
      await store.setStreamEnabled(true);

      firstGate.complete();
      expect(await f1, isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(toggleCalls, 1);
      expect(store.state.stream, isTrue);
      expect(store.isStreamToggleInFlight, isFalse);

      // Now request OFF then ON -> OFF while first OFF is in flight? Test direct ON -> OFF -> converges to false!
      expect(await store.setStreamEnabled(false), isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(toggleCalls, 2);
      expect(store.state.stream, isFalse);

      store.dispose();
    });

    test('12a. RpcPeer cleans up pending state on non-finite JSON encoding errors', () async {
      final transport = FixtureTransport();
      final peer = RpcPeer(transport: transport);

      await expectLater(
        peer.request('interaction/respond', <String, Object?>{
          'values': <String, Object?>{'amount': double.nan},
        }),
        throwsA(
          isA<JsonRpcException>().having(
            (JsonRpcException e) => e.code,
            'code',
            JsonRpcErrorCodes.invalidParams,
          ),
        ),
      );
      expect(peer.pendingRequestCount, 0);
      expect(transport.sentMessages, isEmpty);

      await expectLater(
        peer.request('interaction/respond', <String, Object?>{
          'values': <String, Object?>{'amount': double.infinity},
        }),
        throwsA(isA<JsonRpcException>()),
      );
      expect(peer.pendingRequestCount, 0);

      await peer.close();
    });

    test('P2-05 & P2-10: questionCards and activeOfferPictures scope strictly to active thread', () {
      final state = BothyState.fromInitialize(
        InitializeResult.fromJson(
          sampleInitializeResult(
            activeThreadId: 'thread-active',
            sections: <Map<String, Object?>>[
              <String, Object?>{
                'type': 'trajectory',
                'trajectory': <String, Object?>{
                  'sessionId': 'thread-other',
                  'runGroups': <Map<String, Object?>>[
                    <String, Object?>{
                      'sessionId': 'thread-other',
                      'runId': 'r1',
                      'startedAtEpochMillis': 1000,
                      'records': <Map<String, Object?>>[
                        <String, Object?>{
                          'id': 'rec1',
                          'sessionId': 'thread-other',
                          'runId': 'r1',
                          'sequence': 1,
                          'rich': <String, Object?>{
                            'question': <String, Object?>{
                              'questionId': 'q-other',
                              'kind': 'QUESTION',
                              'text': 'Wrong thread question',
                              'options': <String>['Yes'],
                              'state': 'PENDING',
                            },
                          },
                        },
                      ],
                    },
                  ],
                },
              },
              <String, Object?>{
                'type': 'run',
                'runningThreads': <String, String>{
                  'thread-active': 'req-active',
                },
              },
              <String, Object?>{
                'type': 'offers',
                'offers': <String, Object?>{
                  'thread-active': <String, Object?>{
                    'sessionId': 'thread-active',
                    'turnId': 'turn-active',
                  },
                },
                'pictures': <String, Object?>{
                  'a2a-unrelated-task': <String, Object?>{
                    'reference': 'generated-images/other/pic.png',
                    'prompt': 'Unrelated A2A picture',
                  },
                  'req-active': <String, Object?>{
                    'reference': 'generated-images/thread-active/hero.png',
                    'prompt': 'Active session picture',
                  },
                },
              },
            ],
          ),
        ),
      );

      expect(state.questionCards, isEmpty);
      expect(state.activeOfferPictures, hasLength(1));
      expect(state.activeOfferPictures.single.prompt, 'Active session picture');
    });
  });

  registerHardeningStoreR2ApprovalTests();
  registerHardeningStoreR2StateTests();
  registerHardeningStoreR3Tests();
  registerHardeningStoreR4ApprovalTests();
  registerHardeningStoreR4LifecycleTests();
  registerHardeningStoreR4RuntimeTests();
  registerHardeningStoreR5ApprovalTests();
  registerHardeningStoreR5AnchorTests();
  registerHardeningStoreR6ProvenanceTests();
  registerHardeningStoreR6ReconciliationTests();
  registerHardeningStoreR7IdentityTests();
  registerHardeningStoreR7ProvenanceTests();
  registerHardeningStoreR8ToolTests();
  registerHardeningStoreR8MoveTests();
  registerHardeningStoreR8RecoveryTests();
  registerHardeningStoreR9RecoveryTests();
}
