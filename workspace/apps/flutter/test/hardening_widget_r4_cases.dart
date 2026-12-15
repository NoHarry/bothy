import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/interactions/approval_sheet.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

Widget _wrapR4App(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

/// Registers Codex Round 4 widget hardening regressions (`R4-M01`, `R4-M02`, `R4-M07`).
void registerHardeningWidgetR4Tests() {
  group('R4-M01 — Late Reverse Conflict Blocks Approve in ApprovalSheet (Widget)', () {
    testWidgets('lateReverseToolConflictCannotOverrideRetainedTranscriptApproval', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"/important.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w-tool-conflict'),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Latest window',
                },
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
      expect(await store.refreshActiveThread(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w-tool-conflict',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w-tool-conflict',
          itemId: 2,
          toolName: 'read_file',
          argumentsJson: '{"path":"/important.txt"}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR4App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w-tool-conflict',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      // Store decision MUST reject approve AND widget Approve button MUST be disabled!
      expect(
        await store.decideApproval('p-w-tool-conflict', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-w-tool-conflict'),
        isEmpty,
      );

      // Deny stays enabled and delivers deny!
      expect(
        tester.widget<OutlinedButton>(find.widgetWithText(OutlinedButton, 'Deny')).onPressed,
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

    testWidgets('lateReverseArgumentConflictCannotOverrideRetainedTranscriptApproval', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/etc/hosts","mode":"overwrite"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w-arg-conflict'),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Latest window',
                },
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
      expect(await store.refreshActiveThread(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w-arg-conflict',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w-arg-conflict',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"/tmp/harmless.txt","mode":"append"}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR4App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w-arg-conflict',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(
        await store.decideApproval('p-w-arg-conflict', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-w-arg-conflict'),
        isEmpty,
      );

      await tester.tap(find.widgetWithText(OutlinedButton, 'Deny'));
      await tester.pumpAndSettle();
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    testWidgets('compatibleLateReversePreservesRetainedEssentialContext', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/notes.md","append":true}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w-compat', domain: 'files'),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Latest window',
                },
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
      expect(await store.refreshActiveThread(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w-compat',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w-compat',
          itemId: 2,
          toolName: '',
          argumentsJson: '{"append": true, "path": "/notes.md"}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR4App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w-compat',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('write_file'), findsOneWidget);
      final approveBtn = tester.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve'),
      );
      expect(approveBtn.onPressed, isNotNull);
      await tester.tap(find.widgetWithText(FilledButton, 'Approve'));
      await tester.pumpAndSettle();
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });
  });

  group('R4-M07 — Contradictory Model Update After Toggle Timeout Leaks Nothing to Chat (Widget)', () {
    testWidgets('contradictoryModelAfterTimeoutDoesNotLeakSettingsErrorToChat', (WidgetTester tester) async {
      var toggleCalls = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'stream': false,
                  'configEditor': <String, Object?>{
                    'profileId': 'p1',
                    'profileLabel': 'OpenAI',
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
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            // Accepted without emitting ModelSection -> triggers confirmation timeout.
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        streamConfirmTimeout: const Duration(milliseconds: 50),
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

      // Navigate Settings -> Models & Services and toggle Stream Responses!
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Models & Services'));
      await tester.pumpAndSettle();

      await tester.ensureVisible(find.text('Stream Responses'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Stream Responses'));
      await tester.pump(const Duration(milliseconds: 80));
      await tester.pumpAndSettle();

      expect(toggleCalls, 1);
      expect(store.state.streamStateUncertain, isTrue);

      // Navigate back to ChatScreen!
      Navigator.of(tester.element(find.text('Models & Services'))).pop();
      await tester.pumpAndSettle();
      Navigator.of(tester.element(find.text('Settings'))).pop();
      await tester.pumpAndSettle();

      // Contradictory stale ModelSection(stream: false) arrives while on ChatScreen!
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{'type': 'model', 'stream': false},
      });
      await tester.pump(const Duration(milliseconds: 100));
      await tester.pumpAndSettle();

      // ZERO automatic replay, streamStateUncertain stays true, ZERO SnackBar on ChatScreen!
      expect(toggleCalls, 1);
      expect(store.state.streamStateUncertain, isTrue);
      expect(store.lastActionError, isNull);
      expect(find.byType(SnackBar), findsNothing);

      // Even a subsequent chat update MUST NOT surface any leaked error!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': <String, Object?>{
          'type': 'message',
          'id': 95,
          'role': 'ASSISTANT',
          'content': 'No leaked stream error',
        },
      });
      await tester.pumpAndSettle();
      expect(find.text('No leaked stream error'), findsOneWidget);
      expect(find.byType(SnackBar), findsNothing);
      store.dispose();
    });
  });
}
