import 'dart:async';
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
  group('MOBILE-01 & R2-M01 — Approval Context Guard (Widget)', () {
    Future<void> pumpApprovalSheet(
      WidgetTester tester,
      BothyStore store,
      String pendingId,
    ) async {
      await tester.pumpWidget(
        _wrapR2App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: pendingId,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
    }

    testWidgets('ambiguousApprovalContextCannotBeApproved (Widget)', (WidgetTester tester) async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          return method == 'initialize'
              ? sampleInitializeResult(
                  activeThreadId: 't1',
                  items: <Map<String, Object?>>[
                    toolCallItemJson(id: 1, toolName: 'read_file', argumentsJson: '{"path":"safe.txt"}'),
                    toolCallItemJson(id: 2, toolName: 'delete_file', argumentsJson: '{"path":"danger.txt"}', startedAt: 1001),
                    approvalItemJson(id: 3, pendingId: 'p-ambig-ui', createdAt: 1002),
                  ],
                )
              : const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();
      await pumpApprovalSheet(tester, store, 'p-ambig-ui');

      expect(tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed, isNull);
      expect(tester.widget<OutlinedButton>(find.widgetWithText(OutlinedButton, 'Deny')).onPressed, isNotNull);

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

    testWidgets('completeReverseRpcCannotOverrideAmbiguousTranscript', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 1, toolName: 'read_file', argumentsJson: '{"path":"a.txt"}'),
                  toolCallItemJson(id: 2, toolName: 'delete_file', argumentsJson: '{"path":"b.txt"}'),
                  approvalItemJson(id: 3, pendingId: 'p-rev-ambig-ui'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();
      final replyFuture = transport.sendReverseRequest(
        id: 'rev-ui-ambig',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-rev-ambig-ui',
          itemId: 3,
          toolName: 'read_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await pumpApprovalSheet(tester, store, 'p-rev-ambig-ui');

      expect(tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed, isNull);
      expect(tester.widget<OutlinedButton>(find.widgetWithText(OutlinedButton, 'Deny')).onPressed, isNotNull);
      await tester.tap(find.text('Deny'));
      await tester.pumpAndSettle();
      expect((await replyFuture)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    testWidgets('nameOnlySensitiveReverseRequestCannotBeApproved', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();
      final replyFuture = transport.sendReverseRequest(
        id: 'rev-ui-nameonly',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-nameonly-ui', toolName: 'write_file'),
      );
      await pumpApprovalSheet(tester, store, 'p-nameonly-ui');

      expect(tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed, isNull);
      expect(tester.widget<OutlinedButton>(find.widgetWithText(OutlinedButton, 'Deny')).onPressed, isNotNull);
      await tester.tap(find.text('Deny'));
      await tester.pumpAndSettle();
      expect((await replyFuture)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    testWidgets('matchingToolWithoutArgumentsStillRequiresEssentialContext', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 1, toolName: 'write_file'),
                  approvalItemJson(id: 2, pendingId: 'p-noargs-ui'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();
      final replyFuture = transport.sendReverseRequest(
        id: 'rev-ui-noargs',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-noargs-ui', itemId: 2, toolName: 'write_file', argumentsJson: '   '),
      );
      await pumpApprovalSheet(tester, store, 'p-noargs-ui');

      expect(tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed, isNull);
      expect(tester.widget<OutlinedButton>(find.widgetWithText(OutlinedButton, 'Deny')).onPressed, isNotNull);
      await tester.tap(find.text('Deny'));
      await tester.pumpAndSettle();
      expect((await replyFuture)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    testWidgets('explicitNoArgumentToolRemainsApprovable', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 1, toolName: 'get_battery', argumentsJson: '{}'),
                  approvalItemJson(id: 2, pendingId: 'p-zeroarg-ui'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();
      final replyFuture = transport.sendReverseRequest(
        id: 'rev-ui-zeroarg',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-zeroarg-ui', itemId: 2, toolName: 'get_battery', argumentsJson: '{}'),
      );
      await pumpApprovalSheet(tester, store, 'p-zeroarg-ui');

      expect(tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed, isNotNull);
      await tester.tap(find.text('Approve'));
      await tester.pumpAndSettle();
      expect((await replyFuture)['result'], <String, Object?>{'decision': 'approve'});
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

    testWidgets('retainedPageAndPictureCardsReloadAfterReconnect', (WidgetTester tester) async {
      var gen = 0;
      var pageReads = 0;
      var picReads = 0;
      Completer<void>? gen2InitStarted;
      Completer<Map<String, Object?>>? gen2InitGate;

      final store = BothyStore(
        transportFactory: () async {
          final currentGen = ++gen;
          return FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) {
              if (method == 'initialize') {
                if (currentGen == 1) return sampleInitializeResult();
                if (gen2InitStarted != null && !gen2InitStarted!.isCompleted) {
                  gen2InitStarted!.complete();
                }
                return gen2InitGate!.future;
              }
              if (method == 'pages/read') {
                pageReads++;
                return <String, Object?>{'html': '<h1>Gen $currentGen Page</h1>'};
              }
              if (method == 'pictures/read') {
                picReads++;
                return <String, Object?>{'base64': _widgetTestPngBase64};
              }
              return const <String, Object?>{};
            },
          );
        },
        deviceBridge: FakeDeviceBridge(),
      );
      await tester.runAsync(() => store.connect());

      await tester.pumpWidget(
        _wrapR2App(
          Scaffold(
            body: ListView(
              children: <Widget>[
                DrawnPageCard(store: store, page: const ShownPage(reference: 'drawn-pages/s1/r.html', title: 'Reconnect Page')),
                SavedPictureCard(store: store, reference: 'generated-images/s1/r.png', caption: 'Reconnect Pic'),
              ],
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(pageReads, 1);
      expect(picReads, 1);
      expect(find.text('Gen 1 Page'), findsOneWidget);

      // Start reconnect: cards observe generation 2 while connected == false!
      late Future<void> reconnectFuture;
      await tester.runAsync(() async {
        gen2InitStarted = Completer<void>();
        gen2InitGate = Completer<Map<String, Object?>>();
        reconnectFuture = store.connect();
        await gen2InitStarted!.future;
      });
      await tester.pump();
      expect(store.state.connected, isFalse);
      expect(find.text('Gen 1 Page'), findsNothing);

      // Finish handshake (connected false -> true) -> BOTH cards MUST reload on gen 2!
      await tester.runAsync(() async {
        gen2InitGate!.complete(sampleInitializeResult());
        await reconnectFuture;
      });
      await tester.pump();
      await tester.runAsync(
        () => Future<void>.delayed(const Duration(milliseconds: 10)),
      );
      await tester.pumpAndSettle();

      expect(pageReads, 2);
      expect(picReads, 2);
      expect(find.text('Gen 2 Page'), findsOneWidget);
      expect(find.byType(Image), findsOneWidget);
      store.dispose();
    });

    testWidgets('delayedPostClearPageReadCannotExposePreviousHtml', (WidgetTester tester) async {
      var cleared = false;
      final postClearGate = Completer<Map<String, Object?>>();
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult();
          if (method == 'pages/read') {
            return cleared ? postClearGate.future : const <String, Object?>{'html': '<h1>Secret Before Clear</h1>'};
          }
          if (method == 'data/clear') {
            cleared = true;
            return const <String, Object?>{'cleared': true};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      await tester.pumpWidget(
        _wrapR2App(
          Scaffold(
            body: DrawnPageCard(store: store, page: const ShownPage(reference: 'drawn-pages/s1/secret.html', title: 'Secret')),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Secret Before Clear'), findsOneWidget);
      expect(find.byTooltip('Open Full View'), findsOneWidget);

      // Clear data while post-clear pages/read is STILL in flight; inspect intermediate frame BEFORE pumpAndSettle!
      expect(await store.clearData(), isTrue);
      await tester.pump();

      expect(find.text('Secret Before Clear'), findsNothing);
      expect(find.byTooltip('Open Full View'), findsNothing);
      expect(find.text('Loading…'), findsOneWidget);

      postClearGate.complete(const <String, Object?>{});
      await tester.pumpAndSettle();
      expect(find.text('Page content unavailable'), findsOneWidget);
      expect(find.byTooltip('Open Full View'), findsNothing);
      store.dispose();
    });

    testWidgets('sameReferenceChangedGenerationDropsPriorSnapshotImmediately', (WidgetTester tester) async {
      var gen = 0;
      final gen2PageGate = Completer<Map<String, Object?>>();
      final gen2PicGate = Completer<Map<String, Object?>>();

      final store = BothyStore(
        transportFactory: () async {
          final currentGen = ++gen;
          return FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) {
              if (method == 'initialize') return sampleInitializeResult();
              if (method == 'pages/read') {
                return currentGen == 1
                    ? const <String, Object?>{'html': '<h1>Old Gen 1 HTML</h1>'}
                    : gen2PageGate.future;
              }
              if (method == 'pictures/read') {
                return currentGen == 1
                    ? <String, Object?>{'base64': _widgetTestPngBase64}
                    : gen2PicGate.future;
              }
              return const <String, Object?>{};
            },
          );
        },
        deviceBridge: FakeDeviceBridge(),
      );
      await tester.runAsync(() => store.connect());

      await tester.pumpWidget(
        _wrapR2App(
          Scaffold(
            body: ListView(
              children: <Widget>[
                DrawnPageCard(store: store, page: const ShownPage(reference: 'drawn-pages/s1/same.html', title: 'Same Ref')),
                SavedPictureCard(store: store, reference: 'generated-images/s1/same.png', caption: 'Same Pic'),
              ],
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Old Gen 1 HTML'), findsOneWidget);
      expect(find.byTooltip('Open Full View'), findsOneWidget);
      expect(find.byType(Image), findsOneWidget);

      // Reconnect to gen 2 while gen 2 reads remain pending; inspect intermediate frame BEFORE pumpAndSettle!
      await tester.runAsync(() => store.connect());
      await tester.pump();

      expect(find.text('Old Gen 1 HTML'), findsNothing);
      expect(find.byTooltip('Open Full View'), findsNothing);
      expect(find.byType(Image), findsNothing);
      expect(find.text('Loading…'), findsOneWidget);
      expect(find.text('Loading image…'), findsOneWidget);

      await tester.runAsync(() async {
        gen2PageGate.complete(const <String, Object?>{'html': '<h1>Fresh Gen 2 HTML</h1>'});
        gen2PicGate.complete(<String, Object?>{'base64': _widgetTestPngBase64});
        await Future<void>.delayed(const Duration(milliseconds: 10));
      });
      await tester.pumpAndSettle();
      expect(find.text('Fresh Gen 2 HTML'), findsOneWidget);
      expect(find.byType(Image), findsOneWidget);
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

      ChoiceControl choiceOf(List<String> labels, List<int> value) => ChoiceControl(
            label: 'Mode',
            options: labels.map((String l) => ChoiceOption(label: l)).toList(),
            value: value,
            multiple: false,
          );

      // 1. Initial [Auto, Fast] (default Auto=0). User picks Fast (index 1).
      await tester.pumpWidget(buildOfferWidget(choiceOf(const <String>['Auto', 'Fast'], const <int>[0])));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Fast'));
      await tester.pumpAndSettle();

      // 2. Option reordering [Auto, Fast] -> [Fast, Auto] (server default Auto=1).
      await tester.pumpWidget(buildOfferWidget(choiceOf(const <String>['Fast', 'Auto'], const <int>[1])));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Fast');

      // 3. Option removal: [Fast, Auto] -> [Eco, Balanced] (default Balanced=1).
      await tester.pumpWidget(buildOfferWidget(choiceOf(const <String>['Eco', 'Balanced'], const <int>[1])));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Balanced');

      // 4. Changed server default on UNEDITED control: [Eco, Balanced] default changes 1 -> 0 (Eco).
      await tester.pumpWidget(buildOfferWidget(choiceOf(const <String>['Eco', 'Balanced'], const <int>[0])));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Eco');

      // 5. Duplicate labels in NEW list: user picks 'Eco', then server sends [Eco, Eco, Pro] default [2] (Pro).
      await tester.tap(find.text('Eco'));
      await tester.pumpAndSettle();
      await tester.pumpWidget(buildOfferWidget(choiceOf(const <String>['Eco', 'Eco', 'Pro'], const <int>[2])));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent.last, 'Mode to Pro');

      // 6. Duplicate labels in OLD list: user taps first 'Eco', then server changes to [Eco, Pro] default [1] (Pro).
      await tester.tap(find.text('Eco').first);
      await tester.pumpAndSettle();
      await tester.pumpWidget(buildOfferWidget(choiceOf(const <String>['Eco', 'Pro'], const <int>[1])));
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

  group('R2-M08 — Route-Aware Settings Failure Feedback (Widget)', () {
    FixtureTransport buildSettingsErrorTransport({
      FixtureRpcError? mcpDeleteError,
      FixtureRpcError? basicToolError,
    }) {
      return FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'preferences',
                  'preferences': <String, Object?>{
                    'basicTools': <Map<String, Object?>>[
                      <String, Object?>{
                        'name': 'web_search',
                        'description': 'Search the web',
                        'enabled': true,
                      },
                    ],
                  },
                },
                <String, Object?>{
                  'type': 'mcp',
                  'mcpProviders': <Map<String, Object?>>[
                    <String, Object?>{
                      'id': 'mcp-1',
                      'label': 'Docs MCP',
                      'enabled': true,
                      'server': <String, Object?>{
                        'id': 'mcp-1',
                        'label': 'Docs MCP',
                        'url': 'https://mcp.example.com',
                        'enabled': true,
                      },
                    },
                  ],
                },
              ],
            );
          }
          if (method == 'mcp/status') {
            return const <String, Object?>{
              'titles': <String, String>{'mcp-1': 'Docs MCP'},
              'secrets': <String, Object?>{},
            };
          }
          if (method == 'mcp/delete' && mcpDeleteError != null) {
            return mcpDeleteError;
          }
          if (method == 'tools/setBasic' && basicToolError != null) {
            return basicToolError;
          }
          return const <String, Object?>{};
        },
      );
    }

    Future<void> navigateChatToToolsSettings(WidgetTester tester) async {
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Tools, MCP & Skills'));
      await tester.pumpAndSettle();
    }

    testWidgets('failedMcpDeletionShowsErrorOnSettingsRoute', (WidgetTester tester) async {
      final transport = buildSettingsErrorTransport(
        mcpDeleteError: const FixtureRpcError(-32001, 'Cannot delete active MCP server'),
      );
      await tester.pumpWidget(
        BothyMobileApp(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      await navigateChatToToolsSettings(tester);

      await tester.tap(find.text('Delete'));
      await tester.pumpAndSettle();
      await tester.tap(find.widgetWithText(FilledButton, 'Delete'));
      await tester.pumpAndSettle();

      // Failure MUST appear immediately on the Settings route!
      expect(find.text('Cannot delete active MCP server'), findsOneWidget);
      expect(find.text('Tools, MCP & Skills'), findsOneWidget);
    });

    testWidgets('failedToolToggleShowsErrorWithoutReturningToChat', (WidgetTester tester) async {
      final transport = buildSettingsErrorTransport(
        basicToolError: const FixtureRpcError(-32001, 'Tool toggle rejected by policy'),
      );
      await tester.pumpWidget(
        BothyMobileApp(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      await navigateChatToToolsSettings(tester);

      await tester.tap(find.text('web_search'));
      await tester.pumpAndSettle();

      // Failure MUST surface right on Tools, MCP & Skills without popping back to Chat!
      expect(find.text('Tool toggle rejected by policy'), findsOneWidget);
      expect(find.text('Tools, MCP & Skills'), findsOneWidget);
    });

    testWidgets('consumedSettingsErrorDoesNotReappearOnChat', (WidgetTester tester) async {
      final transport = buildSettingsErrorTransport(
        basicToolError: const FixtureRpcError(-32001, 'Settings error shown once'),
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      await navigateChatToToolsSettings(tester);

      await tester.tap(find.text('web_search'));
      await tester.pumpAndSettle();
      expect(find.text('Settings error shown once'), findsOneWidget);
      expect(store.lastActionError, isNull);

      // Pop back to SettingsHome -> pop back to ChatScreen.
      Navigator.of(tester.element(find.text('Tools, MCP & Skills'))).pop();
      await tester.pumpAndSettle();
      Navigator.of(tester.element(find.text('Settings'))).pop();
      await tester.pumpAndSettle();

      // Trigger store activity on ChatScreen -> consumed settings error MUST NOT reappear!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': <String, Object?>{
          'type': 'message',
          'id': 88,
          'role': 'ASSISTANT',
          'content': 'Back on chat',
        },
      });
      await tester.pumpAndSettle();
      expect(find.text('Back on chat'), findsOneWidget);
      expect(find.text('Settings error shown once'), findsNothing);
      expect(find.byType(SnackBar), findsNothing);
      store.dispose();
    });
  });
}
