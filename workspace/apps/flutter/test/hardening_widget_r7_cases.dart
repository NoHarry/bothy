import 'dart:async';

import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/chat/chat_banners.dart';
import 'package:bothy_mobile/features/chat/transcript_item_widgets.dart';
import 'package:bothy_mobile/features/interactions/approval_sheet.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

Widget _wrapR7App(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

/// Registers Codex Round 7 widget regressions for `R7-M01`..`R7-M06`.
void registerHardeningWidgetR7Tests() {
  group('R7-M05 — Historical Duplicate Review & Domain Isolation (Widget)', () {
    testWidgets('historicalDuplicateCannotDisplayReviewForDifferentReverseAnchor', (WidgetTester tester) async {
      for (final historyFirst in <bool>[true, false]) {
        final pendingId = 'p-w7-m05-${historyFirst ? "hf" : "rf"}';
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> _) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  <String, Object?>{
                    'type': 'message',
                    'id': 50,
                    'role': 'ASSISTANT',
                    'content': 'Latest assistant message',
                  },
                ],
              );
            }
            if (method == 'thread/readOlder') {
              return <String, Object?>{
                'threadId': 't1',
                'hasOlder': false,
                'items': <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 9,
                    toolCallId: 'hist-call',
                    toolName: 'delete_file',
                    argumentsJson: '{"path":"/old"}',
                  ),
                  approvalItemJson(
                    id: 10,
                    pendingId: pendingId,
                    domain: 'filesystem',
                  ),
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
        final prefs = AppPreferencesStore(language: AppLanguage.en);
        await store.connect();

        late Future<Map<String, Object?>> revFuture;
        if (historyFirst) {
          expect(await store.loadOlder(), isTrue);
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: -3,
              domain: '',
              toolName: 'read_clipboard',
              argumentsJson: '{}',
            ),
          );
          await tester.pump();
        } else {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: -3,
              domain: '',
              toolName: 'read_clipboard',
              argumentsJson: '{}',
            ),
          );
          await tester.pump();
          expect(await store.loadOlder(), isTrue);
        }

        // Dismiss auto-presented modal so we inspect the full ChatScreen (banner + transcript).
        store.dismissApprovalModal(pendingId);

        await tester.pumpWidget(
          BothyMobileApp(
            store: store,
            deviceBridge: FakeDeviceBridge(),
            preferences: prefs,
          ),
        );
        await tester.pumpAndSettle();

        // Top approval banner MUST remain available for legitimate reverse-only request!
        final bannerReview = find.descendant(
          of: find.byType(ChatPendingBanners),
          matching: find.text('Review'),
        );
        expect(bannerReview, findsOneWidget);

        // Historical duplicate TranscriptItemTile (id 10) MUST NOT show a Review button!
        final transcriptReview = find.descendant(
          of: find.byType(TranscriptItemTile),
          matching: find.text('Review'),
        );
        expect(transcriptReview, findsNothing);

        // Open ApprovalSheet from banner -> MUST NOT show unrelated historical domain 'filesystem'!
        await tester.tap(bannerReview);
        await tester.pumpAndSettle();
        final sheetFinder = find.byType(ApprovalSheet);
        expect(sheetFinder, findsOneWidget);
        expect(
          find.descendant(of: sheetFinder, matching: find.text('read_clipboard')),
          findsOneWidget,
        );
        expect(
          find.descendant(of: sheetFinder, matching: find.text('filesystem')),
          findsNothing,
        );

        // Deny cleanly from sheet.
        await tester.tap(
          find.descendant(
            of: sheetFinder,
            matching: find.widgetWithText(OutlinedButton, 'Deny'),
          ),
        );
        await tester.pumpAndSettle();
        expect(
          (await revFuture.timeout(const Duration(seconds: 1)))['result'],
          <String, Object?>{'decision': 'deny'},
        );

        await tester.pumpWidget(const SizedBox.shrink());
        await tester.pump();
        store.dispose();
        prefs.dispose();
      }

      // Positive control: matching live anchor row DOES display Review in TranscriptItemTile!
      final matchTransport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c-match',
                  toolName: 'read_clipboard',
                  argumentsJson: '{}',
                ),
                approvalItemJson(
                  id: 2,
                  pendingId: 'p-w7-m05-match',
                  domain: 'clipboard',
                ),
              ],
            );
          }
          return const <String, Object?>{};
        },
      );
      final matchStore = BothyStore(
        transportFactory: () async => matchTransport,
        deviceBridge: FakeDeviceBridge(),
      );
      final matchPrefs = AppPreferencesStore(language: AppLanguage.en);
      await matchStore.connect();
      matchStore.dismissApprovalModal('p-w7-m05-match');
      await tester.pumpWidget(
        BothyMobileApp(
          store: matchStore,
          deviceBridge: FakeDeviceBridge(),
          preferences: matchPrefs,
        ),
      );
      await tester.pumpAndSettle();
      expect(
        find.descendant(
          of: find.byType(TranscriptItemTile),
          matching: find.text('Review'),
        ),
        findsOneWidget,
      );
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump();
      matchStore.dispose();
      matchPrefs.dispose();
    });

    testWidgets('reverseOnlyApprovalDoesNotInheritDifferentHistoricalDomain', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Latest',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-w7-m05-dom',
                  domain: 'filesystem',
                ),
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
      expect(await store.loadOlder(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w7-m05-dom',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w7-m05-dom',
          itemId: -3,
          domain: '',
          toolName: 'read_clipboard',
          argumentsJson: '{}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR7App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w7-m05-dom',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('read_clipboard'), findsOneWidget);
      expect(find.text('filesystem'), findsNothing);
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNotNull,
      );

      await tester.tap(find.widgetWithText(OutlinedButton, 'Deny'));
      await tester.pumpAndSettle();
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });
  });

  group('R7-M06 — Disconnect Clears Pagination Loading Indicator (Widget)', () {
    testWidgets('disconnectDuringOlderReadClearsLoadingIndicator', (WidgetTester tester) async {
      final olderCompleter = Completer<Object?>();
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 20,
                  'role': 'ASSISTANT',
                  'content': 'Recent message',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') {
            return olderCompleter.future;
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      final prefs = AppPreferencesStore(language: AppLanguage.en);
      await store.connect();

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: prefs,
        ),
      );
      await tester.pumpAndSettle();

      // Connected: Load earlier messages button is enabled.
      final loadBtn = find.widgetWithText(OutlinedButton, 'Load earlier messages');
      expect(loadBtn, findsOneWidget);
      expect(tester.widget<OutlinedButton>(loadBtn).onPressed, isNotNull);

      // Tap Load earlier messages -> transitions to Loading earlier messages... (disabled).
      await tester.tap(loadBtn);
      await tester.pump();
      final loadingBtn =
          find.widgetWithText(OutlinedButton, 'Loading earlier messages…');
      expect(loadingBtn, findsOneWidget);
      expect(tester.widget<OutlinedButton>(loadingBtn).onPressed, isNull);

      // Unsolicited disconnect while readOlder is still in flight!
      await transport.close();
      await tester.pumpAndSettle();

      // Loading label cleared AND pagination control disabled while disconnected!
      expect(
        find.widgetWithText(OutlinedButton, 'Loading earlier messages…'),
        findsNothing,
      );
      final disconnectedBtn =
          find.widgetWithText(OutlinedButton, 'Load earlier messages');
      expect(disconnectedBtn, findsOneWidget);
      expect(tester.widget<OutlinedButton>(disconnectedBtn).onPressed, isNull);
      expect(store.state.isLoadingOlderForActive, isFalse);

      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pump();
      store.dispose();
      prefs.dispose();
    });
  });

  group('R7-M02 & R7-M04 — ApprovalSheet Revocation & Recovery (Widget)', () {
    testWidgets('completeLiveRefreshRestoringOriginalCallClearsInvalidatedReverseAmbiguity', (WidgetTester tester) async {
      var readStage = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w7-m04'),
              ],
            );
          }
          if (method == 'thread/read') {
            readStage++;
            if (readStage == 1) {
              return <String, Object?>{
                'threadId': 't1',
                'hasOlder': true,
                'items': <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 3,
                    toolCallId: 'c2',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"b"}',
                  ),
                  approvalItemJson(id: 2, pendingId: 'p-w7-m04'),
                ],
              };
            }
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'userMessage',
                  'id': 0,
                  'turnId': 'turn-1',
                  'label': 'You',
                  'preview': 'Write',
                  'fullText': 'Write',
                },
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w7-m04'),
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w7-m04',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w7-m04',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
        ),
      );
      await tester.pump();

      // Conflict invalidates reverse & latches ambiguity -> Approve disabled!
      expect(await store.refreshActiveThread(), isTrue);

      await tester.pumpWidget(
        _wrapR7App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w7-m04',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );

      // Tap Refresh button in ApprovalSheet -> complete live refresh restores Approve!
      await tester.tap(find.text('Refresh'));
      await tester.pumpAndSettle();
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNotNull,
      );
      await tester.tap(find.widgetWithText(FilledButton, 'Approve'));
      await tester.pumpAndSettle();
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });
  });
}
