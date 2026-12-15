part of 'hardening_store_r2_approvals_cases.dart';

void _registerHardeningStoreR2TransportAndPagingTests() {
  group('MOBILE-04 — Connect-Time Disconnect Buffering (Transport)', () {
    test('oldDisconnectDuringPendingConnectCannotCloseNewGeneration', () async {
      final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      const codec = StringCodec();
      const methodCodec = StandardMethodCodec();
      final connectGate = Completer<int>();
      var connectCalled = false;

      addTearDown(() {
        messenger.setMockMessageHandler(kProtocolChannelName, null);
        messenger.setMockMethodCallHandler(const MethodChannel(kProtocolControlChannelName), null);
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
                codec.encodeMessage(jsonEncode(<String, Object?>{'id': decoded['id'], 'result': <String, Object?>{'pong': true}})),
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

      await messenger.handlePlatformMessage(
        kProtocolControlChannelName,
        methodCodec.encodeMethodCall(const MethodCall('onDisconnected', <String, Object?>{'generation': 1, 'reason': 'stale gen 1 closed'})),
        (_) {},
      );

      connectGate.complete(2);
      final transport = await openFuture;
      expect(transport.generation, 2);
      expect(transport.isClosed, isFalse);

      final peer = RpcPeer(transport: transport);
      expect(await peer.request('ping'), <String, Object?>{'pong': true});
      await peer.close();

      final connectGate3 = Completer<int>();
      messenger.setMockMethodCallHandler(
        const MethodChannel(kProtocolControlChannelName),
        (MethodCall call) async => call.method == 'connect' ? connectGate3.future : true,
      );
      final openGen3 = PlatformChannelTransport.open();
      await Future<void>.delayed(Duration.zero);
      await messenger.handlePlatformMessage(
        kProtocolControlChannelName,
        methodCodec.encodeMethodCall(const MethodCall('onDisconnected', <String, Object?>{'generation': 3, 'reason': 'gen 3 died during connect'})),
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

      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final staleFuture = store.loadOlder();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      expect(await store.selectThread('B'), isTrue);
      expect(await store.selectThread('A'), isTrue);
      expect(store.state.items.map((ConversationItem e) => e.id).toList(), <int>[21, 22]);
      expect(store.state.hasOlderForActive, isTrue);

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

      expect(await store.loadOlder(), isTrue);
      expect(store.state.items.map((ConversationItem e) => e.id).toList(), <int>[19, 20, 21, 22]);
      expect(store.state.hasOlderForActive, isFalse);
      store.dispose();
    });
  });
}
