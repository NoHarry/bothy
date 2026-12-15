import 'dart:async';

import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/interactions/approval_sheet.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

Widget _wrapR3App(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

/// Registers Codex Round 3 widget hardening regressions (`R3-M01` & `R3-M06`).
void registerHardeningWidgetR3Tests() {
  group('R3-M01 — Paginated Refresh Preserves Approval Ambiguity (Widget)', () {
    testWidgets('nonOverlappingPagedRefreshCannotMakeAmbiguousApprovalApprovable', (WidgetTester tester) async {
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
                  argumentsJson: '{"path":"a.txt"}',
                ),
                toolCallItemJson(
                  id: 2,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"b.txt"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-ambig-w'),
              ],
            );
          }
          if (method == 'thread/read') {
            // Non-overlapping paginated refresh omits items 1..3.
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Newer page item',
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-ambig-widget',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-ambig-w',
          itemId: 3,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR3App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-ambig-w',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      // Initially ambiguous -> Approve disabled, warning shown, Deny enabled.
      final approveBefore = tester.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve'),
      );
      expect(approveBefore.onPressed, isNull);
      expect(
        find.textContaining('Tool details are still loading or unavailable.'),
        findsOneWidget,
      );

      // Tap Refresh inside ApprovalSheet -> triggers non-overlapping paginated thread/read!
      await tester.tap(find.text('Refresh'));
      await tester.pumpAndSettle();

      // Approve MUST STILL be disabled and warning MUST remain visible!
      final approveAfter = tester.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve'),
      );
      expect(approveAfter.onPressed, isNull);
      expect(
        find.textContaining('Tool details are still loading or unavailable.'),
        findsOneWidget,
      );

      // Deny MUST remain enabled and work cleanly!
      final denyButton = tester.widget<OutlinedButton>(
        find.widgetWithText(OutlinedButton, 'Deny'),
      );
      expect(denyButton.onPressed, isNotNull);
      await tester.tap(find.widgetWithText(OutlinedButton, 'Deny'));
      await tester.pumpAndSettle();
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });
  });

  group('R3-M06 — Route-Scoped Late Settings Failure & Native Device Feedback (Widget)', () {
    Future<void> openToolsSettings(WidgetTester tester) async {
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Tools, MCP & Skills'));
      await tester.pumpAndSettle();
    }

    Future<void> openDeviceControlSettings(WidgetTester tester) async {
      await tester.tap(find.byTooltip('Settings'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Device & Screen Control'));
      await tester.pumpAndSettle();
    }

    FixtureTransport buildDeviceSettingsTransport() {
      return FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'mcp',
                  'mcpProviders': <Map<String, Object?>>[
                    <String, Object?>{
                      'id': 'device.calendar',
                      'label': 'Calendar',
                      'enabled': true,
                    },
                    <String, Object?>{
                      'id': 'device.notifications',
                      'label': 'Notifications',
                      'enabled': true,
                    },
                    <String, Object?>{
                      'id': 'device.media',
                      'label': 'Media',
                      'enabled': true,
                    },
                  ],
                },
              ],
            );
          }
          if (method == 'mcp/status') {
            return const <String, Object?>{
              'titles': <String, String>{},
              'secrets': <String, Object?>{},
            };
          }
          return const <String, Object?>{};
        },
      );
    }

    testWidgets('lateSettingsMutationFailureDoesNotLeakAfterRoutePop', (WidgetTester tester) async {
      final toolToggleGate = Completer<Object?>();
      final transport = FixtureTransport(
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
              ],
            );
          }
          if (method == 'tools/setBasic') {
            return toolToggleGate.future;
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
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      await openToolsSettings(tester);

      // Start slow settings mutation, then pop all the way back to ChatScreen BEFORE it fails!
      await tester.tap(find.text('web_search'));
      await tester.pump();
      Navigator.of(tester.element(find.text('Tools, MCP & Skills'))).pop();
      await tester.pumpAndSettle();
      Navigator.of(tester.element(find.text('Settings'))).pop();
      await tester.pumpAndSettle();

      // Now fail the in-flight settings RPC after the initiating route is gone.
      toolToggleGate.complete(
        const FixtureRpcError(-32001, 'Late settings mutation failure'),
      );
      await tester.pumpAndSettle();

      // Global lastActionError MUST stay null and NOTHING may leak onto ChatScreen!
      expect(store.lastActionError, isNull);
      expect(find.text('Late settings mutation failure'), findsNothing);
      expect(find.byType(SnackBar), findsNothing);

      // Even subsequent ChatScreen store notifications MUST NOT display any leaked error!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': <String, Object?>{
          'type': 'message',
          'id': 91,
          'role': 'ASSISTANT',
          'content': 'Fresh chat update',
        },
      });
      await tester.pumpAndSettle();
      expect(find.text('Fresh chat update'), findsOneWidget);
      expect(find.text('Late settings mutation failure'), findsNothing);
      expect(find.byType(SnackBar), findsNothing);
      store.dispose();
    });

    testWidgets('failedAccessibilitySettingsIntentShowsLocalFeedback', (WidgetTester tester) async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      addTearDown(
        () => messenger.setMockMethodCallHandler(
          const MethodChannel(kDeviceChannelName),
          null,
        ),
      );
      messenger.setMockMethodCallHandler(
        const MethodChannel(kDeviceChannelName),
        (MethodCall call) async {
          if (call.method == 'getDeviceStatus') {
            return <String, Object?>{
              'platform': 'android',
              'androidUseSupported': true,
              'deviceToolsSupported': true,
              'accessibilityEnabled': false,
              'accessibilityConnected': false,
              'notificationListenerEnabled': false,
              'calendarPermissionGranted': false,
              'notificationPermissionGranted': true,
              'androidApiLevel': 35,
            };
          }
          if (call.method == 'openAccessibilitySettings') {
            throw PlatformException(
              code: 'SETTINGS_UNAVAILABLE',
              message: 'Settings activity unavailable.',
            );
          }
          return true;
        },
      );

      final store = BothyStore(
        transportFactory: () async => buildDeviceSettingsTransport(),
        deviceBridge: MethodChannelDeviceBridge(),
      );
      await store.connect();

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      await openDeviceControlSettings(tester);

      await tester.tap(find.text('Open Accessibility Settings'));
      await tester.pumpAndSettle();

      // Localized route-local feedback appears on DeviceControlScreen and NEVER leaks to ChatScreen.
      expect(
        find.text(
          'Unable to open Accessibility settings. Please open system settings manually.',
        ),
        findsOneWidget,
      );
      expect(store.lastActionError, isNull);

      Navigator.of(tester.element(find.text('Device & Screen Control'))).pop();
      await tester.pumpAndSettle();
      Navigator.of(tester.element(find.text('Settings'))).pop();
      await tester.pumpAndSettle();
      expect(find.byType(SnackBar), findsNothing);
      store.dispose();
    });

    testWidgets('failedNotificationListenerIntentShowsLocalFeedback', (WidgetTester tester) async {
      final bridge = FakeDeviceBridge(
        openNotificationListenerResult: false,
      );
      final store = BothyStore(
        transportFactory: () async => buildDeviceSettingsTransport(),
        deviceBridge: bridge,
      );
      await store.connect();

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: bridge,
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      await openDeviceControlSettings(tester);

      await tester.ensureVisible(find.text('Open Notification Access'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Open Notification Access'));
      await tester.pumpAndSettle();

      expect(
        find.text(
          'Unable to open Notification Access settings. Please open system settings manually.',
        ),
        findsOneWidget,
      );
      expect(store.lastActionError, isNull);

      // Ordinary calendar permission denial (returns false without throwing) shows NO error SnackBar!
      bridge.requestCalendarResult = false;
      await tester.ensureVisible(find.text('Grant Permission'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Grant Permission'));
      await tester.pumpAndSettle();
      expect(
        find.text('Unable to request system permission. Please try again.'),
        findsNothing,
      );

      Navigator.of(tester.element(find.text('Device & Screen Control'))).pop();
      await tester.pumpAndSettle();
      Navigator.of(tester.element(find.text('Settings'))).pop();
      await tester.pumpAndSettle();
      expect(find.byType(SnackBar), findsNothing);
      store.dispose();
    });
  });
}
