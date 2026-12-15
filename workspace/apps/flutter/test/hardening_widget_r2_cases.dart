import 'dart:convert';

import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/chat/drawn_page_card.dart';
import 'package:bothy_mobile/features/chat/offer_cards_widget.dart';
import 'package:bothy_mobile/features/chat/saved_picture_card.dart';
import 'package:bothy_mobile/features/interactions/approval_sheet.dart';
import 'package:bothy_mobile/features/settings/memory_screen.dart';
import 'package:bothy_mobile/features/settings/usage_data_screen.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

final String _widgetTestPngBase64 = base64Encode(const <int>[
  137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1,
  0, 0, 0, 1, 8, 6, 0, 0, 0, 31, 21, 196, 137, 0, 0, 0, 13, 73, 68, 65, 84,
  120, 156, 99, 248, 207, 192, 240, 31, 0, 5, 0, 1, 255, 137, 153, 61, 29, 0,
  0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
]);

Widget _wrapR2App(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

/// Registers Phase 1 Round-2 widget hardening regression tests.
void registerHardeningWidgetR2Tests() {
  group('MOBILE-01 — Approval Context Guard (Widget)', () {
    testWidgets('ambiguousApprovalContextCannotBeApproved (Widget)', (WidgetTester tester) async {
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
                  'id': 1,
                  'turnId': 'turn-1',
                  'toolName': 'read_file',
                  'argumentsJson': '{"path":"safe.txt"}',
                  'status': 'RUNNING',
                  'startedAt': 1000,
                },
                <String, Object?>{
                  'type': 'toolCall',
                  'id': 2,
                  'turnId': 'turn-1',
                  'toolName': 'delete_file',
                  'argumentsJson': '{"path":"danger.txt"}',
                  'status': 'RUNNING',
                  'startedAt': 1001,
                },
                <String, Object?>{
                  'type': 'approval',
                  'id': 3,
                  'turnId': 'turn-1',
                  'pendingId': 'p-ambig-ui',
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

      await tester.pumpWidget(
        _wrapR2App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-ambig-ui',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      // Approve button MUST be disabled when attribution is ambiguous; Deny stays enabled!
      final approveBtn = tester.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve'),
      );
      final denyBtn = tester.widget<OutlinedButton>(
        find.widgetWithText(OutlinedButton, 'Deny'),
      );
      expect(approveBtn.onPressed, isNull);
      expect(denyBtn.onPressed, isNotNull);

      await tester.tap(find.text('Deny'));
      await tester.pumpAndSettle();
      expect(
        calls.any(((String, Map<String, Object?>) c) =>
            c.$1 == 'approval/respond' &&
            c.$2['pendingId'] == 'p-ambig-ui' &&
            c.$2['decision'] == 'deny'),
        isTrue,
      );
      store.dispose();
    });
  });

  group('MOBILE-07 — Media Card Invalidation on Clear (Widget)', () {
    testWidgets('sameReferenceAfterClearRequiresFreshServerRead', (WidgetTester tester) async {
      var dataClearedOnServer = false;
      var pageReads = 0;
      var pictureReads = 0;

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult();
          if (method == 'pages/read') {
            pageReads++;
            return dataClearedOnServer
                ? const <String, Object?>{}
                : const <String, Object?>{'html': '<h1>Before Clear HTML</h1>'};
          }
          if (method == 'pictures/read') {
            pictureReads++;
            return dataClearedOnServer
                ? const <String, Object?>{}
                : <String, Object?>{'base64': _widgetTestPngBase64};
          }
          if (method == 'data/clear') {
            dataClearedOnServer = true;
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

      await tester.pumpWidget(
        _wrapR2App(
          Scaffold(
            body: ListView(
              children: <Widget>[
                DrawnPageCard(
                  store: store,
                  page: const ShownPage(
                    reference: 'drawn-pages/s1/doc.html',
                    title: 'Trip Brief',
                  ),
                ),
                SavedPictureCard(
                  store: store,
                  reference: 'generated-images/s1/pic.png',
                  caption: 'Kyoto',
                ),
              ],
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(pageReads, 1);
      expect(pictureReads, 1);
      expect(find.text('Before Clear HTML'), findsOneWidget);
      expect(find.byType(Image), findsOneWidget);

      // Clear local data -> BOTH cards must react to dataEpoch, re-read from server, and drop old content!
      expect(await store.clearData(), isTrue);
      await tester.pumpAndSettle();

      expect(pageReads, 2);
      expect(pictureReads, 2);
      expect(find.text('Before Clear HTML'), findsNothing);
      expect(find.text('Page content unavailable'), findsOneWidget);
      expect(find.text('Image unavailable'), findsOneWidget);
      store.dispose();
    });
  });

  group('MOBILE-08 — Choice Identity & Dirty Reconciliation (Widget)', () {
    testWidgets('choiceReplacementPreservesSelectedOptionIdentityOrResetsSafely', (WidgetTester tester) async {
      final sent = <String>[];
      final store = BothyStore(
        transportFactory: () async => FixtureTransport(
          onRequest: (String m, Map<String, Object?> _) =>
              m == 'initialize' ? sampleInitializeResult() : const <String, Object?>{},
        ),
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      Widget buildOfferWidget(ChoiceControl choice) {
        return _wrapR2App(
          Scaffold(
            body: OfferCardsWidget(
              store: store,
              offer: Offer(
                sessionId: 't1',
                turnId: 'turn-choice',
                createdAtMillis: 99,
                controls: <OfferControl>[choice],
              ),
              onSendText: (String text) async {
                sent.add(text);
              },
            ),
          ),
        );
      }

      // 1. Initial [Auto, Fast] (default Auto=0). User picks Fast (index 1).
      await tester.pumpWidget(
        buildOfferWidget(
          const ChoiceControl(
            label: 'Mode',
            options: <ChoiceOption>[
              ChoiceOption(label: 'Auto'),
              ChoiceOption(label: 'Fast'),
            ],
            value: <int>[0],
            multiple: false,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Fast'));
      await tester.pumpAndSettle();

      // 2. Option reordering [Auto, Fast] -> [Fast, Auto] (server default Auto=1).
      // Must preserve user's selected identity 'Fast' (now index 0), NOT raw index 1!
      await tester.pumpWidget(
        buildOfferWidget(
          const ChoiceControl(
            label: 'Mode',
            options: <ChoiceOption>[
              ChoiceOption(label: 'Fast'),
              ChoiceOption(label: 'Auto'),
            ],
            value: <int>[1],
            multiple: false,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Fast');

      // 3. Option removal: [Fast, Auto] -> [Eco, Balanced] (default Balanced=1).
      // 'Fast' was removed -> must reset safely to server default 'Balanced'!
      await tester.pumpWidget(
        buildOfferWidget(
          const ChoiceControl(
            label: 'Mode',
            options: <ChoiceOption>[
              ChoiceOption(label: 'Eco'),
              ChoiceOption(label: 'Balanced'),
            ],
            value: <int>[1],
            multiple: false,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Balanced');

      // 4. Changed server default on UNEDITED control: [Eco, Balanced] default changes 1 -> 0 (Eco).
      // Because user has not edited after reset, control MUST adopt server's new default 'Eco'!
      await tester.pumpWidget(
        buildOfferWidget(
          const ChoiceControl(
            label: 'Mode',
            options: <ChoiceOption>[
              ChoiceOption(label: 'Eco'),
              ChoiceOption(label: 'Balanced'),
            ],
            value: <int>[0],
            multiple: false,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Eco');

      // 5. Duplicate labels in NEW list: user picks 'Eco', then server sends [Eco, Eco, Pro] default [2] (Pro).
      // Ambiguous duplicate 'Eco' -> must reset safely to server default 'Pro'!
      await tester.tap(find.text('Eco'));
      await tester.pumpAndSettle();
      await tester.pumpWidget(
        buildOfferWidget(
          const ChoiceControl(
            label: 'Mode',
            options: <ChoiceOption>[
              ChoiceOption(label: 'Eco'),
              ChoiceOption(label: 'Eco'),
              ChoiceOption(label: 'Pro'),
            ],
            value: <int>[2],
            multiple: false,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Pro');

      // 6. Duplicate labels in OLD list: user taps first 'Eco', then server changes to [Eco, Pro] default [1] (Pro).
      // Ambiguous in old list -> must reset safely to server default 'Pro'!
      await tester.tap(find.text('Eco').first);
      await tester.pumpAndSettle();
      await tester.pumpWidget(
        buildOfferWidget(
          const ChoiceControl(
            label: 'Mode',
            options: <ChoiceOption>[
              ChoiceOption(label: 'Eco'),
              ChoiceOption(label: 'Pro'),
            ],
            value: <int>[1],
            multiple: false,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Pro');

      store.dispose();
    });
  });

  group('MOBILE-09 — Negative Clear Results Show Failure UI (Widget)', () {
    testWidgets('negativeDataAndMemoryClearResultsDisplayFailureWithoutRpcException', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'memory',
                  'memory': <String, Object?>{
                    'enabled': true,
                    'memories': <Map<String, Object?>>[
                      <String, Object?>{
                        'id': 'm1',
                        'category': 'OTHER',
                        'content': 'Likes tea',
                      },
                    ],
                  },
                },
              ],
            );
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

      // 1. UsageDataScreen: data/clear returns {"cleared": false} -> displays failure SnackBar, NEVER success!
      await tester.pumpWidget(_wrapR2App(UsageDataScreen(store: store)));
      await tester.pumpAndSettle();
      await tester.scrollUntilVisible(
        find.text('Clear All Conversations'),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.tap(find.text('Clear All Conversations'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Confirm'));
      await tester.pumpAndSettle();

      expect(find.text('Failed to clear data. Please try again.'), findsOneWidget);
      expect(find.text('Selected data cleared'), findsNothing);

      // 2. MemoryScreen: memory/clear returns {"done": false} -> displays failure SnackBar!
      await tester.pumpWidget(
        KeyedSubtree(key: UniqueKey(), child: _wrapR2App(MemoryScreen(store: store))),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byTooltip('Clear All Memories'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();

      expect(find.text('Failed to clear memories. Please try again.'), findsOneWidget);
      store.dispose();
    });
  });

  group('MOBILE-10 — Modal Queue Advancement & Responding Exclusion (Widget)', () {
    testWidgets('queuedInteractionAdvancesWhenScheduledApprovalResolvesBeforeFirstFrame', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) =>
            method == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      final prefs = AppPreferencesStore(language: AppLanguage.en);

      await tester.pumpWidget(
        BothyMobileApp(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          preferences: prefs,
        ),
      );
      await tester.pumpAndSettle();

      // Synchronously enqueue approval p1 AND elicitation e2, then resolve p1 BEFORE pumping the next frame!
      final revFuture = transport.sendReverseRequest(
        id: 'rev-early-resolve',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 't1',
          'itemId': 7,
          'pendingId': 'p-vanishes',
          'domain': 'files',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'write_file',
          'argumentsJson': '{"path":"a.txt"}',
        },
      );
      transport.emitNotification('interaction/requested', <String, Object?>{
        'request': <String, Object?>{
          'interactionId': 'elic-next',
          'threadId': 't1',
          'mode': 'form',
          'title': 'Next Queued Elicitation',
          'message': 'Must appear automatically without another event',
          'fields': const <Object?>[],
        },
      });
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-vanishes',
        'status': 'EXPIRED',
      });

      // Pump with NO additional store events -> queued elicitation MUST appear automatically!
      await tester.pumpAndSettle();
      final revReply = await revFuture;
      expect((revReply['error'] as Map<String, Object?>)['code'], -32001);
      expect(find.text('Approval Required'), findsNothing);
      expect(find.text('Next Queued Elicitation'), findsOneWidget);
    });
  });

  group('MOBILE-13 — Transcript Starts at Latest & Respects Manual Scroll (Widget)', () {
    testWidgets('restoredLongTranscriptStartsAtLatestMessageAndRespectsManualScroll', (WidgetTester tester) async {
      List<Map<String, Object?>> buildMessages(String prefix, int count, int idOffset) {
        return List<Map<String, Object?>>.generate(
          count,
          (int i) => <String, Object?>{
            'type': 'message',
            'id': idOffset + i,
            'role': 'ASSISTANT',
            'content': '$prefix $i — detailed line to ensure vertical scrolling height.',
          },
        );
      }

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't-long-1',
              threads: <Map<String, Object?>>[
                <String, Object?>{
                  'sessionId': 't-long-1',
                  'title': 'Long Thread 1',
                  'updatedAtEpochMillis': 2000,
                },
                <String, Object?>{
                  'sessionId': 't-long-2',
                  'title': 'Long Thread 2',
                  'updatedAtEpochMillis': 1000,
                },
              ],
              items: buildMessages('Restored Msg', 40, 100),
            );
          }
          if (method == 'thread/select' && params['threadId'] == 't-long-2') {
            return <String, Object?>{
              'threadId': 't-long-2',
              'hasOlder': false,
              'items': buildMessages('Second Thread Msg', 40, 200),
            };
          }
          return const <String, Object?>{};
        },
      );
      final prefs = AppPreferencesStore(language: AppLanguage.en);

      await tester.pumpWidget(
        BothyMobileApp(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          preferences: prefs,
        ),
      );
      await tester.pumpAndSettle();

      // Restored long transcript MUST start at the latest message!
      expect(
        find.textContaining('Restored Msg 39'),
        findsOneWidget,
      );
      final scrollableState = tester.state<ScrollableState>(
        find.byType(Scrollable).first,
      );
      final initialPos = scrollableState.position;
      expect(initialPos.pixels, greaterThan(0));
      expect(initialPos.maxScrollExtent - initialPos.pixels, lessThan(40));

      // Simulate manual scroll UP away from bottom.
      await tester.drag(find.byType(ListView).first, const Offset(0, 800));
      await tester.pumpAndSettle();
      await tester.drag(find.byType(ListView).first, const Offset(0, 800));
      await tester.pumpAndSettle();
      final pixelsAfterManualScrollUp = scrollableState.position.pixels;
      expect(
        scrollableState.position.maxScrollExtent - pixelsAfterManualScrollUp,
        greaterThan(200),
      );

      // Stream a new message + delta -> MUST respect manual scroll-up and NOT jump back to bottom!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't-long-1',
        'item': <String, Object?>{
          'type': 'message',
          'id': 199,
          'role': 'ASSISTANT',
          'content': 'Streaming live message',
        },
      });
      transport.emitNotification('item/delta', <String, Object?>{
        'threadId': 't-long-1',
        'itemId': 199,
        'delta': ' more tokens',
      });
      await tester.pump(const Duration(milliseconds: 50));
      await tester.pumpAndSettle();
      expect(
        scrollableState.position.maxScrollExtent - scrollableState.position.pixels,
        greaterThan(200),
      );

      // Switching to a second long thread MUST start at its latest message!
      await tester.tap(find.byTooltip('Threads'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Long Thread 2'));
      await tester.pumpAndSettle();
      expect(
        find.textContaining('Second Thread Msg 39'),
        findsOneWidget,
      );
    });
  });
}
