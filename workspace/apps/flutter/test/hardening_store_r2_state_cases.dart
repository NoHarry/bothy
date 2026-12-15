import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/protocol/bothy_client.dart';
import 'package:bothy_mobile/protocol/json_rpc.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/protocol/rpc_peer.dart';
import 'package:bothy_mobile/protocol/settings_models.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

final String _tinyPngBase64 = base64Encode(const <int>[
  137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1,
  0, 0, 0, 1, 8, 6, 0, 0, 0, 31, 21, 196, 137, 0, 0, 0, 13, 73, 68, 65, 84,
  120, 156, 99, 248, 207, 192, 240, 31, 0, 5, 0, 1, 255, 137, 153, 61, 29, 0,
  0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
]);

/// Controlled [BothyClient] subclass allowing tests to prove delayed generation-1
/// read futures ACTUALLY execute and return stale values after reconnect.
class _DelayedReadBothyClient extends BothyClient {
  _DelayedReadBothyClient({
    required super.transport,
    super.onNotification,
    super.onClosed,
    super.onError,
    super.defaultTimeout,
  });

  final Completer<void> servicesStarted = Completer<void>();
  final Completer<List<ServiceView>> servicesGate =
      Completer<List<ServiceView>>();
  bool servicesCallbackReturned = false;

  final Completer<void> mcpStarted = Completer<void>();
  final Completer<McpStatusView> mcpGate = Completer<McpStatusView>();
  bool mcpCallbackReturned = false;

  final Completer<void> usageStarted = Completer<void>();
  final Completer<UsageData> usageGate = Completer<UsageData>();
  bool usageCallbackReturned = false;

  final Completer<void> pageStarted = Completer<void>();
  final Completer<PageReadResult> pageGate = Completer<PageReadResult>();
  bool pageCallbackReturned = false;

  final Completer<void> pictureStarted = Completer<void>();
  final Completer<PictureReadResult> pictureGate =
      Completer<PictureReadResult>();
  bool pictureCallbackReturned = false;

  @override
  Future<List<ServiceView>> listServices() async {
    if (!servicesStarted.isCompleted) servicesStarted.complete();
    final res = await servicesGate.future;
    servicesCallbackReturned = true;
    return res;
  }

  @override
  Future<McpStatusView> readMcpStatus() async {
    if (!mcpStarted.isCompleted) mcpStarted.complete();
    final res = await mcpGate.future;
    mcpCallbackReturned = true;
    return res;
  }

  @override
  Future<UsageData> readUsage() async {
    if (!usageStarted.isCompleted) usageStarted.complete();
    final res = await usageGate.future;
    usageCallbackReturned = true;
    return res;
  }

  @override
  Future<PageReadResult> readPage(String reference) async {
    if (!pageStarted.isCompleted) pageStarted.complete();
    final res = await pageGate.future;
    pageCallbackReturned = true;
    return res;
  }

  @override
  Future<PictureReadResult> readPicture(String reference) async {
    if (!pictureStarted.isCompleted) pictureStarted.complete();
    final res = await pictureGate.future;
    pictureCallbackReturned = true;
    return res;
  }
}

/// Registers Round-2 store hardening tests covering MOBILE-06, 07, 09, 10, 12, TEST-01, and TEST-02.
void registerHardeningStoreR2StateTests() {
  group('MOBILE-06 & TEST-02 — Stream Toggle Ordering & Confirmation (Store)', () {
    test('streamToggleReplyBeforeStateChangedDoesNotDoubleToggle', () async {
      var serverStream = false;
      var toggleCalls = 0;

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
            // Reply arrives BEFORE state/changed notification!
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

      final first = store.setStreamEnabled(true);
      await Future<void>.delayed(const Duration(milliseconds: 15));
      // RPC already replied, but state/changed has not arrived yet -> still busy & pending target=true!
      expect(toggleCalls, 1);
      expect(store.state.stream, isFalse);
      expect(store.isStreamToggleInFlight, isTrue);
      expect(store.effectiveStream, isTrue);

      // Repeated request for the same desired target MUST NOT send a second toggle!
      expect(await store.setStreamEnabled(true), isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(toggleCalls, 1);

      // Now authoritative state/changed arrives -> settles cleanly at true with 1 toggle!
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{'type': 'model', 'stream': true},
      });
      expect(await first, isTrue);
      expect(toggleCalls, 1);
      expect(store.state.stream, isTrue);
      expect(store.isStreamToggleInFlight, isFalse);
      store.dispose();
    });

    for (final replyBeforeNotification in <bool>[false, true]) {
      final modeLabel = replyBeforeNotification
          ? 'reply -> notification'
          : 'notification -> reply';
      test('stream toggle parameterized ($modeLabel): identical, opposite, timeout, reconnect', () async {
        var serverStream = false;
        var toggleCalls = 0;
        var emitNotificationOnToggle = true;
        Completer<void>? toggleGate;
        final created = <FixtureTransport>[];

        final store = BothyStore(
          transportFactory: () async {
            final idx = created.length;
            late FixtureTransport t;
            t = FixtureTransport(
              onRequest: (String method, Map<String, Object?> params) async {
                if (method == 'initialize') {
                  return sampleInitializeResult(
                    sections: <Map<String, Object?>>[
                      <String, Object?>{'type': 'model', 'stream': idx == 0 ? serverStream : false},
                    ],
                  );
                }
                if (method == 'run/set' && params['toggleStream'] == true) {
                  toggleCalls++;
                  final gate = toggleGate;
                  if (gate != null) {
                    toggleGate = null;
                    await gate.future;
                  }
                  serverStream = !serverStream;
                  final nextVal = serverStream;
                  if (emitNotificationOnToggle) {
                    if (replyBeforeNotification) {
                      unawaited(
                        Future<void>.delayed(const Duration(milliseconds: 15), () {
                          t.emitNotification('state/changed', <String, Object?>{
                            'section': <String, Object?>{'type': 'model', 'stream': nextVal},
                          });
                        }),
                      );
                    } else {
                      t.emitNotification('state/changed', <String, Object?>{
                        'section': <String, Object?>{'type': 'model', 'stream': nextVal},
                      });
                    }
                  }
                  return const <String, Object?>{};
                }
                return const <String, Object?>{};
              },
            );
            created.add(t);
            return t;
          },
          deviceBridge: FakeDeviceBridge(),
          streamConfirmTimeout: const Duration(milliseconds: 50),
        );
        await store.connect();

        // 1. Repeated identical desired value while in flight -> exactly 1 toggle.
        final gateIdentical = Completer<void>();
        toggleGate = gateIdentical;
        final fIdentical = store.setStreamEnabled(true);
        await Future<void>.delayed(const Duration(milliseconds: 5));
        expect(await store.setStreamEnabled(true), isTrue);
        gateIdentical.complete();
        expect(await fIdentical, isTrue);
        expect(toggleCalls, 1);
        expect(store.state.stream, isTrue);

        // 2. Opposite desired value requested while busy -> chains cleanly to final true (2 toggles).
        final gateOpposite = Completer<void>();
        toggleGate = gateOpposite;
        final fOpposite = store.setStreamEnabled(false);
        await Future<void>.delayed(const Duration(milliseconds: 5));
        expect(await store.setStreamEnabled(true), isTrue);
        gateOpposite.complete();
        expect(await fOpposite, isTrue);
        expect(toggleCalls, 3);
        expect(store.state.stream, isTrue);

        // 3. Timeout waiting for confirmation -> clears busy WITHOUT sending automatic second toggle!
        emitNotificationOnToggle = false;
        final callsBeforeTimeout = toggleCalls;
        final fTimeout = store.setStreamEnabled(false);
        expect(await fTimeout, isFalse);
        expect(toggleCalls, callsBeforeTimeout + 1);
        expect(store.isStreamToggleInFlight, isFalse);

        // 4. Reconnect while toggle waiting -> aborts old wait cleanly and new gen works!
        emitNotificationOnToggle = false;
        final fReconnect = store.setStreamEnabled(false);
        await Future<void>.delayed(const Duration(milliseconds: 5));
        await store.connect();
        expect(await fReconnect, isFalse);
        expect(store.isStreamToggleInFlight, isFalse);
        emitNotificationOnToggle = true;
        serverStream = false;
        expect(await store.setStreamEnabled(true), isTrue);
        expect(store.state.stream, isTrue);
        store.dispose();
      });
    }

    for (final replyBeforeNotification in <bool>[false, true]) {
      final modeLabel = replyBeforeNotification
          ? 'reply -> notification'
          : 'notification -> reply';
      test('sameTargetAfterAcceptedToggleTimeoutCannotReverseServerState ($modeLabel)', () async {
        var serverStream = false;
        var toggleCalls = 0;
        var emitNotificationOnToggle = false;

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
              final nextVal = serverStream;
              if (emitNotificationOnToggle) {
                if (replyBeforeNotification) {
                  unawaited(
                    Future<void>.delayed(const Duration(milliseconds: 10), () {
                      transport.emitNotification('state/changed', <String, Object?>{
                        'section': <String, Object?>{'type': 'model', 'stream': nextVal},
                      });
                    }),
                  );
                } else {
                  transport.emitNotification('state/changed', <String, Object?>{
                    'section': <String, Object?>{'type': 'model', 'stream': nextVal},
                  });
                }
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

        // 1. Accepted toggle RPC flips fake server false -> true, but confirmation times out!
        expect(await store.setStreamEnabled(true), isFalse);
        expect(toggleCalls, 1);
        expect(serverStream, isTrue);
        expect(store.state.streamStateUncertain, isTrue);
        expect(store.lastActionError, BothyStore.streamConfirmTimeoutError);
        expect(store.isStreamToggleInFlight, isFalse);

        // 2. Manual retry for the same target (keeping server state == true) MUST NOT
        // send a second toggle that would flip the server back to false!
        store.clearActionError();
        expect(await store.setStreamEnabled(true), isFalse);
        expect(toggleCalls, 1);
        expect(serverStream, isTrue);
        expect(store.state.streamStateUncertain, isTrue);
        expect(store.lastActionError, BothyStore.streamConfirmTimeoutError);

        // 3. Authoritative ModelSection arrives -> clears uncertainty without extra toggle.
        transport.emitNotification('state/changed', <String, Object?>{
          'section': <String, Object?>{'type': 'model', 'stream': serverStream},
        });
        await Future<void>.delayed(const Duration(milliseconds: 15));
        expect(store.state.stream, isTrue);
        expect(store.state.streamStateUncertain, isFalse);
        expect(toggleCalls, 1);
        expect(serverStream, isTrue);

        // 4. Subsequent toggle with notifications restored works cleanly in this ordering mode.
        emitNotificationOnToggle = true;
        expect(await store.setStreamEnabled(false), isTrue);
        expect(toggleCalls, 2);
        expect(serverStream, isFalse);
        expect(store.state.stream, isFalse);
        store.dispose();
      });
    }
  });

  group('MOBILE-07 & MOBILE-09 — Data Clear Invalidation & Negative Results (Store)', () {
    test('successfulDataClearDiscardsInflightPageAndPictureReads', () async {
      final pageGate = Completer<Map<String, Object?>>();
      final pictureGate = Completer<Map<String, Object?>>();
      var pageCalls = 0;
      var picCalls = 0;

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult();
          if (method == 'pages/read') {
            pageCalls++;
            if (pageCalls == 1) return pageGate.future;
            return const <String, Object?>{'html': '<h1>Fresh</h1>'};
          }
          if (method == 'pictures/read') {
            picCalls++;
            if (picCalls == 1) return pictureGate.future;
            return <String, Object?>{'base64': _tinyPngBase64};
          }
          if (method == 'data/clear') {
            return const <String, Object?>{'cleared': true};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final inFlightPage = store.loadPageHtml('drawn-pages/s1/p1.html');
      final inFlightPic = store.loadPictureBytes('generated-images/s1/i1.png');
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(pageCalls, 1);
      expect(picCalls, 1);

      expect(await store.clearData(), isTrue);

      // Late pre-clear reads resolve AFTER clearData() -> MUST be discarded!
      pageGate.complete(const <String, Object?>{'html': '<h1>Stale</h1>'});
      pictureGate.complete(<String, Object?>{'base64': _tinyPngBase64});
      expect(await inFlightPage, isNull);
      expect(await inFlightPic, isNull);

      // Next read MUST hit the server again instead of returning stale cached data.
      expect(await store.loadPageHtml('drawn-pages/s1/p1.html'), '<h1>Fresh</h1>');
      expect(await store.loadPictureBytes('generated-images/s1/i1.png'), isNotNull);
      expect(pageCalls, 2);
      expect(picCalls, 2);
      store.dispose();
    });

    test('successfulDataClearInvalidatesUsageSnapshot', () async {
      final usageGate = Completer<Map<String, Object?>>();
      var usageCalls = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult();
          if (method == 'usage/read') {
            usageCalls++;
            if (usageCalls == 1) {
              return <String, Object?>{
                'days': <String, Object?>{
                  '2026-12-15': <String, Object?>{
                    'gpt-4o': <String, Object?>{'requests': 3, 'inputTokens': 500, 'outputTokens': 200},
                  },
                },
              };
            }
            return usageGate.future;
          }
          if (method == 'data/clear') return const <String, Object?>{'cleared': true};
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      expect(await store.refreshUsage(), isTrue);
      expect(store.usageData, isNotNull);

      // Start an in-flight usage/read, then clearData() -> snapshot resets to null and late read is discarded!
      final inflightUsage = store.refreshUsage();
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(await store.clearData(), isTrue);
      expect(store.usageData, isNull);

      usageGate.complete(<String, Object?>{
        'days': <String, Object?>{
          '2026-12-15': <String, Object?>{
            'gpt-4o': <String, Object?>{'requests': 99, 'inputTokens': 9999, 'outputTokens': 1},
          },
        },
      });
      await inflightUsage;
      expect(store.usageData, isNull);
      store.dispose();
    });

    test('sameReferenceAfterClearRequiresFreshServerRead (Store)', () async {
      var pageCalls = 0;
      var picCalls = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult();
          if (method == 'pages/read') {
            pageCalls++;
            return pageCalls == 1
                ? const <String, Object?>{'html': '<h1>Before</h1>'}
                : const <String, Object?>{};
          }
          if (method == 'pictures/read') {
            picCalls++;
            return picCalls == 1
                ? <String, Object?>{'base64': _tinyPngBase64}
                : const <String, Object?>{};
          }
          if (method == 'data/clear') return const <String, Object?>{'cleared': true};
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      expect(await store.loadPageHtml('drawn-pages/s1/same.html'), '<h1>Before</h1>');
      expect(await store.loadPictureBytes('generated-images/s1/same.png'), isNotNull);
      expect(pageCalls, 1);
      expect(picCalls, 1);

      expect(await store.clearData(), isTrue);
      expect(await store.loadPageHtml('drawn-pages/s1/same.html'), isNull);
      expect(await store.loadPictureBytes('generated-images/s1/same.png'), isNull);
      expect(pageCalls, 2);
      expect(picCalls, 2);
      store.dispose();
    });

    test('negative data/clear and memory/clear set lastActionError without wiping caches, and responding approvals are excluded from nextApprovalModal', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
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
                  'pendingId': 'p-resp',
                  'domain': 'files',
                  'mode': 'ASK_EVERY_TIME',
                  'status': 'PENDING',
                  'createdAt': 1001,
                },
              ],
            );
          }
          if (method == 'pages/read') {
            return const <String, Object?>{'html': '<h1>Keep</h1>'};
          }
          if (method == 'data/clear') {
            return const <String, Object?>{'cleared': false};
          }
          if (method == 'memory/clear') {
            return const <String, Object?>{'done': false};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      expect(await store.loadPageHtml('drawn-pages/s1/keep.html'), '<h1>Keep</h1>');
      final epochBefore = store.dataEpoch;
      expect(await store.clearData(), isFalse);
      expect(store.lastActionError, BothyStore.clearDataFailedError);
      expect(store.dataEpoch, epochBefore);
      store.clearActionError();

      expect(await store.clearMemory(), isFalse);
      expect(store.lastActionError, BothyStore.clearMemoryFailedError);
      store.clearActionError();

      // MOBILE-10: once an approval enters respondingApprovalIds, nextApprovalModal excludes it!
      expect(store.state.nextApprovalModal?.pendingId, 'p-resp');
      expect(await store.decideApproval('p-resp', ApprovalDecision.approve), isTrue);
      expect(store.state.respondingApprovalIds, contains('p-resp'));
      expect(store.state.nextApprovalModal, isNull);
      store.dispose();
    });
  });

  group('MOBILE-12 — Authoritative Picture Ownership (Store)', () {
    test('pictureOwnershipDoesNotDependOnUnrelatedToolCallIdsOrPathSubstrings', () {
      final state = BothyState.fromInitialize(
        InitializeResult.fromJson(
          sampleInitializeResult(
            activeThreadId: 'thread-active',
            items: <Map<String, Object?>>[
              <String, Object?>{
                'type': 'toolCall',
                'id': 1,
                'turnId': 'turn-collide',
                'toolCallId': 'call-collide',
                'toolName': 'web_search',
                'status': 'DONE',
                'startedAt': 1000,
              },
            ],
            sections: <Map<String, Object?>>[
              <String, Object?>{
                'type': 'run',
                'runningThreads': <String, String>{
                  'thread-active': 'req-owned-done',
                  'thread-other': 'req-other-session',
                },
              },
              <String, Object?>{
                'type': 'trajectory',
                'trajectory': <String, Object?>{
                  'sessionId': 'thread-active',
                  'runGroups': <Map<String, Object?>>[
                    <String, Object?>{
                      'sessionId': 'thread-active',
                      'runId': 'req-owned-pending',
                      'startedAtEpochMillis': 1000,
                      'records': const <Object?>[],
                    },
                  ],
                },
              },
              <String, Object?>{
                'type': 'offers',
                'offers': <String, Object?>{
                  'thread-active': <String, Object?>{
                    'sessionId': 'thread-active',
                    'turnId': 'turn-collide',
                    'cards': <Map<String, Object?>>[
                      <String, Object?>{
                        'title': 'Card With Image',
                        'image': 'blob://sha256:card-attached',
                      },
                    ],
                  },
                },
                'pictures': <String, Object?>{
                  'call-collide': <String, Object?>{
                    'reference': 'blob://sha256:from-toolcall-collision',
                    'prompt': 'Wrong toolCallId collision',
                  },
                  'turn-collide': <String, Object?>{
                    'reference': 'generated-images/thread-active/turn-spoof.png',
                    'prompt': 'Wrong turnId collision',
                  },
                  'thread-active': <String, Object?>{
                    'reference': 'generated-images/thread-active/path-spoof.png',
                    'prompt': 'Wrong threadId/path substring',
                  },
                  'a2a-task-99': <String, Object?>{
                    'reference': null,
                    'prompt': 'Unrelated A2A pending',
                  },
                  'req-other-session': <String, Object?>{
                    'reference': 'generated-images/thread-active/other-session.png',
                    'prompt': 'Other session',
                  },
                  'req-owned-done': <String, Object?>{
                    'reference': 'blob://sha256:opaque-owned-1',
                    'prompt': 'Owned opaque picture',
                  },
                  'req-owned-pending': <String, Object?>{
                    'reference': null,
                    'prompt': 'Owned pending picture',
                  },
                },
              },
            ],
          ),
        ),
      );

      expect(state.activeOffer?.cards.single.image, 'blob://sha256:card-attached');
      final prompts = state.activeOfferPictures
          .map((GeneratedPicture p) => p.prompt)
          .toSet();
      expect(prompts, equals(<String>{'Owned opaque picture', 'Owned pending picture'}));
    });

    test('focusSwitchCompletionCannotReassignRunningThreadsPicture', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(activeThreadId: 'A');
          }
          if (method == 'thread/select') {
            return <String, Object?>{
              'threadId': params['threadId'],
              'hasOlder': false,
              'items': const <Object?>[],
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

      // 1. Thread A starts run rA and owns its generated picture; A remains running.
      transport.emitNotification('turn/started', <String, Object?>{
        'threadId': 'A',
        'requestId': 'rA',
        'startedAtEpochMillis': 1000,
      });
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{
          'type': 'run',
          'isRunning': true,
          'runningThreads': <String, String>{'A': 'rA'},
        },
      });
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{
          'type': 'offers',
          'offers': const <String, Object?>{},
          'pictures': <String, Object?>{
            'rA': <String, Object?>{
              'reference': 'blob://sha256:thread-a-pic',
              'prompt': 'Thread A Picture',
            },
          },
        },
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.activeOfferPictures.map((GeneratedPicture p) => p.prompt), <String>['Thread A Picture']);

      // 2. Switch focus to idle thread B while A remains running.
      expect(await store.selectThread('B'), isTrue);
      expect(store.state.activeThreadId, 'B');
      expect(store.state.activeOfferPictures, isEmpty);

      // 3. Receive SDK focus-switch completion turn/completed(B, rA)!
      transport.emitNotification('turn/completed', <String, Object?>{
        'threadId': 'B',
        'requestId': 'rA',
        'result': <String, Object?>{'outcome': 'COMPLETED'},
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // B MUST NOT gain ownership or display A's picture; A remains owner and still running!
      expect(store.state.activeOfferPictures, isEmpty);
      expect(store.state.requestOwners['rA'], 'A');
      expect(store.state.conflictedRequestIds, isNot(contains('rA')));
      expect(store.state.runningThreads['A'], 'rA');

      // 4. Switch back to A -> ONLY A displays the picture!
      expect(await store.selectThread('A'), isTrue);
      expect(store.state.activeOfferPictures.map((GeneratedPicture p) => p.prompt), <String>['Thread A Picture']);
      store.dispose();
    });
  });

  group('TEST-01 — Genuine Stale-Generation Cache Discard (Store)', () {
    test('staleGenerationInflightCacheReadsAreDiscardedAfterReconnect', () async {
      _DelayedReadBothyClient? gen1Client;
      var connectCount = 0;

      final store = BothyStore(
        transportFactory: () async {
          final gen = ++connectCount;
          return FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) {
              if (method == 'initialize') {
                return sampleInitializeResult(activeThreadId: 'thread-gen-$gen');
              }
              if (method == 'services/list') {
                return <String, Object?>{
                  'services': <Map<String, Object?>>[
                    <String, Object?>{'id': 'fresh-svc', 'label': 'Fresh Service'},
                  ],
                };
              }
              if (method == 'mcp/status') {
                return const <String, Object?>{
                  'titles': <String, String>{'m1': 'Fresh MCP'},
                  'secrets': <String, Object?>{},
                };
              }
              if (method == 'usage/read') {
                return <String, Object?>{
                  'days': <String, Object?>{
                    '2026-12-15': <String, Object?>{
                      'fresh-model': <String, Object?>{'requests': 1, 'inputTokens': 10, 'outputTokens': 5},
                    },
                  },
                };
              }
              if (method == 'pages/read') {
                return const <String, Object?>{'html': '<h1>Fresh Page</h1>'};
              }
              if (method == 'pictures/read') {
                return <String, Object?>{'base64': _tinyPngBase64};
              }
              return const <String, Object?>{};
            },
          );
        },
        clientFactory: ({
          required BothyTransport transport,
          required Duration defaultTimeout,
          required void Function(JsonRpcNotification notification) onNotification,
          required void Function() onClosed,
          required PeerErrorCallback onError,
        }) {
          if (connectCount == 1) {
            gen1Client = _DelayedReadBothyClient(
              transport: transport,
              defaultTimeout: defaultTimeout,
              onNotification: onNotification,
              onClosed: onClosed,
              onError: onError,
            );
            return gen1Client!;
          }
          return BothyClient(
            transport: transport,
            defaultTimeout: defaultTimeout,
            onNotification: onNotification,
            onClosed: onClosed,
            onError: onError,
          );
        },
        deviceBridge: FakeDeviceBridge(),
      );

      // Generation 1 completes initialize so services/list & mcp/status ACTUALLY start in-flight!
      await store.connect();
      expect(gen1Client, isNotNull);

      final gen1UsageFuture = store.refreshUsage();
      final gen1PageFuture = store.loadPageHtml('drawn-pages/s1/shared.html');
      final gen1PicFuture = store.loadPictureBytes('generated-images/s1/shared.png');

      // PROVE all 5 reads on generation 1 actually started in-flight before reconnect!
      await Future.wait(<Future<void>>[
        gen1Client!.servicesStarted.future,
        gen1Client!.mcpStarted.future,
        gen1Client!.usageStarted.future,
        gen1Client!.pageStarted.future,
        gen1Client!.pictureStarted.future,
      ]);

      // Reconnect to generation 2 and populate fresh generation-2 caches.
      await store.connect();
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect(await store.refreshUsage(), isTrue);
      expect(store.services.map((ServiceView s) => s.id).toList(), <String>['fresh-svc']);
      expect(store.mcpStatus.titles['m1'], 'Fresh MCP');
      expect(store.usageData?.days['2026-12-15']?.containsKey('fresh-model'), isTrue);

      // Deliver generation 1's delayed completions AFTER generation 2 is active!
      gen1Client!.servicesGate.complete(
        const <ServiceView>[ServiceView(id: 'stale-svc', label: 'Stale Service')],
      );
      gen1Client!.mcpGate.complete(
        const McpStatusView(titles: <String, String>{'m1': 'Stale MCP'}),
      );
      gen1Client!.usageGate.complete(
        const UsageData(
          days: <String, Map<String, ModelUsage>>{
            '2026-12-15': <String, ModelUsage>{
              'stale-model': ModelUsage(requests: 99, inputTokens: 9999),
            },
          },
        ),
      );
      gen1Client!.pageGate.complete(const PageReadResult(html: '<h1>Stale Page</h1>'));
      gen1Client!.pictureGate.complete(
        PictureReadResult(base64: base64Encode(const <int>[1, 2, 3, 4])),
      );

      await gen1UsageFuture;
      expect(await gen1PageFuture, isNull);
      expect(await gen1PicFuture, isNull);
      await Future<void>.delayed(const Duration(milliseconds: 20));

      // PROVE all 5 stale generation-1 callbacks ACTUALLY executed, yet gen 2 caches stayed pristine!
      expect(gen1Client!.servicesCallbackReturned, isTrue);
      expect(gen1Client!.mcpCallbackReturned, isTrue);
      expect(gen1Client!.usageCallbackReturned, isTrue);
      expect(gen1Client!.pageCallbackReturned, isTrue);
      expect(gen1Client!.pictureCallbackReturned, isTrue);

      expect(store.services.map((ServiceView s) => s.id).toList(), <String>['fresh-svc']);
      expect(store.mcpStatus.titles['m1'], 'Fresh MCP');
      expect(store.usageData?.days['2026-12-15']?.containsKey('fresh-model'), isTrue);
      expect(store.usageData?.days['2026-12-15']?.containsKey('stale-model'), isFalse);
      expect(await store.loadPageHtml('drawn-pages/s1/shared.html'), '<h1>Fresh Page</h1>');
      expect(
        await store.loadPictureBytes('generated-images/s1/shared.png'),
        base64Decode(_tinyPngBase64),
      );
      store.dispose();
    });
  });
}
