import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/platform_channel_transport.dart';
import 'package:bothy_mobile/transport/tcp_line_transport.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

/// Registers Codex Round 4 transport-timeout & stream-toggle regressions (`R4-M06`..`R4-M07`).
void registerHardeningStoreR4RuntimeTests() {
  group('R4-M06 — Non-Blocking Reverse-Send Timeout Teardown (Store & Transport)', () {
    test('reverseSendTimeoutSettlesDecisionEvenWhenTransportCloseStalls', () async {
      final sendGate = Completer<void>();
      final sendEntered = Completer<void>();
      final closeGate = Completer<void>();
      final closeEntered = Completer<void>();
      var interceptedFirstSend = false;

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) =>
            method == 'initialize'
                ? sampleInitializeResult(activeThreadId: 't1')
                : const <String, Object?>{},
      );
      transport.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (decoded['id'] == 'rev-close-stall' && !interceptedFirstSend) {
          interceptedFirstSend = true;
          if (!sendEntered.isCompleted) sendEntered.complete();
          await sendGate.future;
        }
      };
      transport.closeHook = () async {
        if (!closeEntered.isCompleted) closeEntered.complete();
        await closeGate.future;
      };

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        requestTimeout: const Duration(milliseconds: 45),
      );
      await store.connect();

      unawaited(
        transport.sendReverseRequest(
          id: 'rev-close-stall',
          method: 'approval/request',
          params: reverseApprovalParams(
            pendingId: 'p-close-stall',
            itemId: 12,
            toolName: 'write_file',
            argumentsJson: '{"path":"a.txt"}',
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final decideFuture = store.decideApproval(
        'p-close-stall',
        ApprovalDecision.approve,
      );
      await sendEntered.future.timeout(const Duration(seconds: 1));

      // MUST settle within bounded time even while BOTH sendGate AND closeGate stay held!
      final decided =
          await decideFuture.timeout(const Duration(milliseconds: 500));
      expect(decided, isFalse);
      expect(closeEntered.isCompleted, isTrue);
      expect(closeGate.isCompleted, isFalse);
      expect(store.state.connected, isFalse);
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(store.pendingApprovalHandleCount, 0);

      // Release independent send and close gates ONLY AFTER asserting bounded decision completion!
      sendGate.complete();
      closeGate.complete();
      await Future<void>.delayed(const Duration(milliseconds: 40));

      expect(transport.isClosed, isTrue);
      final framesForId = transport.sentMessages
          .where((Map<String, Object?> m) => m['id'] == 'rev-close-stall')
          .toList();
      expect(framesForId.length, lessThanOrEqualTo(1));
      expect(
        framesForId.where((Map<String, Object?> m) => m.containsKey('error')),
        isEmpty,
      );
      store.dispose();
    });

    test('platformChannelTransportCloseBoundsStalledNativeDisconnect', () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final disconnectGate = Completer<Object?>();
      addTearDown(() {
        if (!disconnectGate.isCompleted) disconnectGate.complete(true);
        messenger.setMockMessageHandler(kProtocolChannelName, null);
        messenger.setMockMethodCallHandler(
          const MethodChannel(kProtocolControlChannelName),
          null,
        );
      });
      messenger.setMockMethodCallHandler(
        const MethodChannel(kProtocolControlChannelName),
        (MethodCall call) async {
          if (call.method == 'connect') return 7;
          if (call.method == 'disconnect') return disconnectGate.future;
          return true;
        },
      );
      messenger.setMockMessageHandler(
        kProtocolChannelName,
        (ByteData? _) async => const StringCodec().encodeMessage('ok'),
      );

      final transport = await PlatformChannelTransport.open();
      // close() MUST complete within bounded deadline even while native disconnect stalls!
      await transport.close().timeout(const Duration(milliseconds: 800));
      expect(transport.isClosed, isTrue);
      expect(disconnectGate.isCompleted, isFalse);
      disconnectGate.complete(true);
    });

    test('tcpLineTransportCloseCompletesBoundedlyAndSignalsDone', () async {
      final server = await ServerSocket.bind(InternetAddress.loopbackIPv4, 0);
      Socket? accepted;
      final sub = server.listen((Socket s) {
        accepted = s;
      });
      try {
        final transport = await TcpLineTransport.connect(
          host: InternetAddress.loopbackIPv4.address,
          port: server.port,
        );
        await transport.close().timeout(const Duration(milliseconds: 800));
        expect(transport.isClosed, isTrue);
        await transport.done.timeout(const Duration(milliseconds: 200));
      } finally {
        accepted?.destroy();
        await sub.cancel();
        await server.close();
      }
    });
  });

  group('R4-M07 — No Automatic Replay of Non-Idempotent Stream Toggle (Store)', () {
    test('staleOppositeModelAfterToggleTimeoutCannotTriggerAutomaticRetry', () async {
      var serverStream = false;
      var toggleCalls = 0;
      final delayedReplyGate = Completer<void>();

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) async {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{'type': 'model', 'stream': serverStream},
              ],
            );
          }
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            serverStream = !serverStream;
            await delayedReplyGate.future;
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        requestTimeout: const Duration(milliseconds: 45),
      );
      await store.connect();

      // 1. Toggle times out -> streamStateUncertain becomes true.
      expect(await store.setStreamEnabled(true), isFalse);
      expect(toggleCalls, 1);
      expect(serverStream, isTrue);
      expect(store.state.streamStateUncertain, isTrue);
      expect(store.lastActionError, BothyStore.streamConfirmTimeoutError);
      store.clearActionError();

      // 2. Stale opposite ModelSection(stream: false) arrives!
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{'type': 'model', 'stream': false},
      });
      await Future<void>.delayed(const Duration(milliseconds: 40));

      // MUST NOT automatically replay run/set, MUST keep streamStateUncertain == true,
      // and MUST emit ZERO errors!
      expect(toggleCalls, 1);
      expect(serverStream, isTrue);
      expect(store.state.streamStateUncertain, isTrue);
      expect(store.lastActionError, isNull);

      delayedReplyGate.complete();
      await Future<void>.delayed(const Duration(milliseconds: 15));
      expect(toggleCalls, 1);
      store.dispose();
    });

    test('contradictoryModelAfterTimeoutDoesNotLeakSettingsErrorToChat', () async {
      var toggleCalls = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{'type': 'model', 'stream': false},
              ],
            );
          }
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            // Accepted without emitting confirmation -> confirm timeout.
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        streamConfirmTimeout: const Duration(milliseconds: 40),
      );
      await store.connect();

      // Initiate toggle inside scoped settings action (just like ModelSettingsScreen).
      final scoped = await store.runScopedAction<bool>(
        () => store.setStreamEnabled(true),
      );
      expect(scoped.value, isFalse);
      expect(scoped.error, BothyStore.streamConfirmTimeoutError);
      expect(store.lastActionError, isNull);
      expect(store.state.streamStateUncertain, isTrue);
      expect(toggleCalls, 1);

      // Contradictory ModelSection(stream: false) arrives after user returns to Chat!
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{'type': 'model', 'stream': false},
      });
      await Future<void>.delayed(const Duration(milliseconds: 60));

      // ZERO automatic retry and ZERO error leaked to global lastActionError!
      expect(toggleCalls, 1);
      expect(store.state.streamStateUncertain, isTrue);
      expect(store.lastActionError, isNull);
      store.dispose();
    });

    test('matchingModelAfterTimeoutClearsUncertaintyWithoutRetry', () async {
      var serverStream = false;
      var toggleCalls = 0;
      var emitOnToggle = false;
      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{'type': 'model', 'stream': serverStream},
              ],
            );
          }
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            serverStream = !serverStream;
            if (emitOnToggle) {
              transport.emitNotification('state/changed', <String, Object?>{
                'section': <String, Object?>{'type': 'model', 'stream': serverStream},
              });
            }
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        streamConfirmTimeout: const Duration(milliseconds: 40),
      );
      await store.connect();

      expect(await store.setStreamEnabled(true), isFalse);
      expect(toggleCalls, 1);
      expect(store.state.streamStateUncertain, isTrue);
      store.clearActionError();

      // Matching authoritative ModelSection(stream: true) clears uncertainty with ZERO RPC!
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{'type': 'model', 'stream': true},
      });
      await Future<void>.delayed(const Duration(milliseconds: 20));

      expect(toggleCalls, 1);
      expect(store.state.stream, isTrue);
      expect(store.state.streamStateUncertain, isFalse);
      expect(store.lastActionError, isNull);

      // Subsequent normal user toggle works cleanly!
      emitOnToggle = true;
      expect(await store.setStreamEnabled(false), isTrue);
      expect(toggleCalls, 2);
      expect(store.state.stream, isFalse);
      store.dispose();
    });
  });
}
