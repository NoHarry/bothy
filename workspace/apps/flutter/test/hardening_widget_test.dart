import 'dart:async';

import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/chat/offer_cards_widget.dart';
import 'package:bothy_mobile/features/chat/question_card_widget.dart';
import 'package:bothy_mobile/features/interactions/elicitation_sheet.dart';
import 'package:bothy_mobile/features/settings/device_control_screen.dart';
import 'package:bothy_mobile/features/settings/memory_screen.dart';
import 'package:bothy_mobile/features/settings/model_settings_screen.dart';
import 'package:bothy_mobile/features/settings/provider_editor_dialog.dart';
import 'package:bothy_mobile/features/settings/tools_mcp_skills_screen.dart';
import 'package:bothy_mobile/features/settings/usage_data_screen.dart';
import 'package:bothy_mobile/protocol/interaction_models.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';
import 'hardening_widget_r2_cases.dart';
import 'hardening_widget_r3_cases.dart';
import 'hardening_widget_r4_cases.dart';
import 'hardening_widget_r5_cases.dart';
import 'hardening_widget_r6_cases.dart';
import 'hardening_widget_r7_cases.dart';

Widget _wrapTestApp(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

void main() {
  group('Codex Section 7 — Credential Origin & Form Preservation (Widget)', () {
    testWidgets('1. ProviderEditorDialog blocks blank key on origin/provider change and allows same-origin edit', (WidgetTester tester) async {
      final saveCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'providerLabel': 'OpenAI',
                  'configEditor': <String, Object?>{
                    'profileId': 'prof-1',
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
          if (method == 'provider/save') {
            saveCalls.add(params);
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
        _wrapTestApp(
          Scaffold(
            body: ProviderEditorDialog(store: store, isCreate: false),
          ),
        ),
      );
      await tester.pumpAndSettle();

      // Change Base URL to different origin while leaving API key blank -> MUST NOT submit!
      await tester.enterText(
        find.widgetWithText(TextField, 'Base URL'),
        'https://evil.example.com/v1',
      );
      await tester.pump();
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();

      expect(saveCalls, isEmpty);
      expect(
        find.text('Base URL origin or provider changed. Enter a new API key.'),
        findsWidgets,
      );
      // Dialog remains open with user's edited URL preserved.
      expect(find.text('Edit Current Profile'), findsOneWidget);

      // Revert URL to same origin, then switch provider type OpenAI -> Anthropic with blank key -> MUST NOT submit!
      await tester.enterText(
        find.widgetWithText(TextField, 'Base URL'),
        'https://api.openai.com/v1',
      );
      await tester.pump();
      await tester.tap(find.text('OpenAI'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Anthropic').last);
      await tester.pumpAndSettle();
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();
      expect(saveCalls, isEmpty);
      expect(
        find.text('Base URL origin or provider changed. Enter a new API key.'),
        findsWidgets,
      );

      // Switch back to OpenAI on same origin (different path) with blank key -> allowed!
      await tester.tap(find.text('Anthropic'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('OpenAI').last);
      await tester.pumpAndSettle();
      await tester.enterText(
        find.widgetWithText(TextField, 'Base URL'),
        'https://api.openai.com/v2',
      );
      await tester.pump();
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();

      expect(saveCalls, hasLength(1));
      expect(saveCalls.single['baseUrl'], 'https://api.openai.com/v2');
      expect(saveCalls.single['apiKey'], '');

      store.dispose();
    });

    testWidgets('2. MCP editor blocks cross-origin blank credentials unless clearSecrets is checked and stays open on server Finding', (WidgetTester tester) async {
      final saveCalls = <Map<String, Object?>>[];
      var returnServerFinding = false;

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'mcp',
                  'mcpProviders': <Map<String, Object?>>[
                    <String, Object?>{
                      'id': 'mcp-docs',
                      'label': 'Docs MCP',
                      'enabled': true,
                      'server': <String, Object?>{
                        'id': 'mcp-docs',
                        'label': 'Docs MCP',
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
          if (method == 'mcp/status') {
            return const <String, Object?>{
              'titles': <String, String>{},
              'secrets': <String, Object?>{
                'mcp-docs': <String, Object?>{'token': true, 'headers': 1, 'query': false},
              },
              'mediaProviderId': 'device_media',
              'mediaAccess': false,
            };
          }
          if (method == 'mcp/save') {
            saveCalls.add(params);
            if (returnServerFinding) {
              return const <String, Object?>{
                'error': <String, Object?>{
                  'code': 'TEXT',
                  'args': <String>['Server rejected MCP URL'],
                },
              };
            }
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
      await tester.pumpWidget(_wrapTestApp(ToolsMcpSkillsScreen(store: store)));
      await tester.pumpAndSettle();

      await tester.tap(find.text('Edit'));
      await tester.pumpAndSettle();

      // Change URL across origin without checking clearSecrets and without replacement credentials -> blocked!
      await tester.enterText(
        find.widgetWithText(TextField, 'Server URL'),
        'https://other.example.org/mcp',
      );
      await tester.pump();
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();

      expect(saveCalls, isEmpty);
      expect(find.byType(AlertDialog), findsOneWidget);

      // Check "Clear saved credentials", trigger server Finding -> dialog stays open with error!
      returnServerFinding = true;
      await tester.tap(find.text('Clear saved credentials'));
      await tester.pump();
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();

      expect(saveCalls, hasLength(1));
      expect(saveCalls.single['clearSecrets'], isTrue);
      expect(find.text('Server rejected MCP URL'), findsOneWidget);
      expect(find.byType(AlertDialog), findsOneWidget);

      // Clear server finding -> succeeds and closes dialog!
      returnServerFinding = false;
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();
      expect(saveCalls, hasLength(2));
      expect(find.byType(AlertDialog), findsNothing);

      store.dispose();
    });
  });

  group('Codex Section 7 — Reactive Approval Context, Auto-Close & Modals (Widget)', () {
    testWidgets('4 & 5. missing context disables Approve, live reverse context enables it, remote resolve auto-closes, and modals serialize', (WidgetTester tester) async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 'thread-1',
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'approval',
                  'id': 9,
                  'pendingId': 'pend-1',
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
      final prefs = AppPreferencesStore(language: AppLanguage.en);

      await tester.pumpWidget(
        BothyMobileApp(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
          preferences: prefs,
        ),
      );
      await tester.pumpAndSettle();

      // Transcript-first approval with missing toolName -> Approve button is DISABLED!
      expect(find.text('Approval Required'), findsOneWidget);
      final approveBtnBefore = tester.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve'),
      );
      expect(approveBtnBefore.onPressed, isNull);
      expect(find.text('Refresh'), findsOneWidget);

      // Enqueue an elicitation while approval sheet is open -> MUST NOT stack on top!
      transport.emitNotification('interaction/requested', <String, Object?>{
        'request': <String, Object?>{
          'interactionId': 'elic-queued',
          'threadId': 'thread-1',
          'mode': 'form',
          'title': 'Queued Form',
          'message': 'Wait until approval closes',
          'fields': const <Object?>[],
        },
      });
      await tester.pumpAndSettle();
      expect(find.text('Approval Required'), findsOneWidget);
      expect(find.text('Queued Form'), findsNothing);

      // Richer reverse approval/request arrives -> updates open sheet live and enables Approve!
      unawaited(
        transport.sendReverseRequest(
          id: 'rev-live',
          method: 'approval/request',
          params: <String, Object?>{
            'threadId': 'thread-1',
            'itemId': 9,
            'pendingId': 'pend-1',
            'domain': 'files',
            'mode': 'ASK_EVERY_TIME',
            'toolName': 'delete_file',
            'argumentsJson': '{"path":"/tmp/x"}',
          },
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('delete_file'), findsOneWidget);
      final approveBtnAfter = tester.widget<FilledButton>(
        find.widgetWithText(FilledButton, 'Approve'),
      );
      expect(approveBtnAfter.onPressed, isNotNull);

      // Remote expiry/resolution auto-closes ApprovalSheet immediately and advances to queued ElicitationSheet!
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'pend-1',
        'status': 'EXPIRED',
      });
      await tester.pumpAndSettle();

      expect(find.text('Approval Required'), findsNothing);
      expect(find.text('Queued Form'), findsOneWidget);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond'), isEmpty);
    });
  });

  group('Codex Section 7 — A2UI Dynamic Reconciliation & Step Snapping (Widget)', () {
    testWidgets('9. OfferCardsWidget handles append, replace, reorder, removal and snaps slider replies to step', (WidgetTester tester) async {
      final sent = <String>[];
      final store = BothyStore(
        transportFactory: () async => FixtureTransport(
          onRequest: (String m, Map<String, Object?> _) =>
              m == 'initialize' ? sampleInitializeResult() : const <String, Object?>{},
        ),
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      Offer buildOffer(List<OfferControl> controls) => Offer(
            sessionId: 't1',
            turnId: 'turn-same',
            createdAtMillis: 12345,
            controls: controls,
          );

      // Step 1: initial single slider (step 5, min 10, max 30, value 15)
      await tester.pumpWidget(
        _wrapTestApp(
          Scaffold(
            body: OfferCardsWidget(
              store: store,
              offer: buildOffer(const <OfferControl>[
                SliderControl(
                  label: 'Temp',
                  min: 10,
                  max: 30,
                  step: 5,
                  value: 15,
                  unit: 'C',
                  integer: true,
                ),
              ]),
              onSendText: (String t) async {
                sent.add(t);
              },
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Temp'), findsOneWidget);

      // Verify SliderControl.snapValue snaps off-grid values cleanly to step grid!
      const stepSlider = SliderControl(
        label: 'Temp',
        min: 10,
        max: 30,
        step: 5,
        value: 15,
        unit: 'C',
        integer: true,
      );
      expect(stepSlider.snapValue(17.4), 15);
      expect(stepSlider.snapValue(17.6), 20);
      expect(
        OfferReplyFormatter.formatControlPanel(
          controls: const <OfferControl>[stepSlider],
          values: const <Object>[17.6],
          chinese: false,
        ),
        'Temp to 20C',
      );

      // Step 2: append switch + choice within the SAME turn (same ValueKey!)
      await tester.pumpWidget(
        _wrapTestApp(
          Scaffold(
            body: OfferCardsWidget(
              store: store,
              offer: buildOffer(const <OfferControl>[
                SliderControl(
                  label: 'Temp',
                  min: 10,
                  max: 30,
                  step: 5,
                  value: 15,
                  unit: 'C',
                  integer: true,
                ),
                SwitchControl(label: 'Eco', value: false),
                ChoiceControl(
                  label: 'Mode',
                  options: <ChoiceOption>[
                    ChoiceOption(label: 'Auto'),
                    ChoiceOption(label: 'Fast'),
                  ],
                  value: <int>[0],
                  multiple: false,
                ),
              ]),
              onSendText: (String t) async {
                sent.add(t);
              },
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      expect(find.text('Eco'), findsOneWidget);
      expect(find.text('Fast'), findsOneWidget);

      // Toggle Eco switch to true and pick Fast choice
      await tester.tap(find.text('Eco'));
      await tester.tap(find.text('Fast'));
      await tester.pumpAndSettle();

      // Step 3: reorder controls AND replace 'Temp' slider with a Switch of the SAME label!
      await tester.pumpWidget(
        _wrapTestApp(
          Scaffold(
            body: OfferCardsWidget(
              store: store,
              offer: buildOffer(const <OfferControl>[
                ChoiceControl(
                  label: 'Mode',
                  options: <ChoiceOption>[
                    ChoiceOption(label: 'Auto'),
                    ChoiceOption(label: 'Fast'),
                  ],
                  value: <int>[0],
                  multiple: false,
                ),
                SwitchControl(label: 'Temp', value: true),
                SwitchControl(label: 'Eco', value: false),
              ]),
              onSendText: (String t) async {
                sent.add(t);
              },
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      // Step 4: remove controls down to 1 -> must retain user's 'Eco' = true state!
      await tester.pumpWidget(
        _wrapTestApp(
          Scaffold(
            body: OfferCardsWidget(
              store: store,
              offer: buildOffer(const <OfferControl>[
                SwitchControl(label: 'Eco', value: false),
              ]),
              onSendText: (String t) async {
                sent.add(t);
              },
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await tester.tap(find.text('Apply changes'));
      await tester.pumpAndSettle();
      expect(sent, equals(<String>['Eco on']));

      store.dispose();
    });
  });

  group('Codex Section 7 — Draft Preservation, Validation, Resume & Polish (Widget)', () {
    testWidgets('10. failed sends/saves preserve user input, context window validates positive int, elicitation rejects NaN', (WidgetTester tester) async {
      var failTurnStart = true;
      const failMemoryWrite = true;
      final modelSettingSaves = <Map<String, Object?>>[];

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 'thread-1',
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'configEditor': <String, Object?>{
                    'profileId': 'p1',
                    'model': 'gpt-4o',
                    'hasApiKey': true,
                    'modelOptions': <String>['gpt-4o'],
                  },
                },
                <String, Object?>{
                  'type': 'memory',
                  'memory': <String, Object?>{
                    'enabled': true,
                    'memories': const <Object?>[],
                  },
                },
              ],
            );
          }
          if (method == 'turn/start' && failTurnStart) {
            return const FixtureRpcError(-32603, 'Temporary network failure');
          }
          if (method == 'memory/write' && failMemoryWrite) {
            return const FixtureRpcError(-32603, 'Memory storage error');
          }
          if (method == 'modelSettings/read') {
            return <String, Object?>{
              'models': <Map<String, Object?>>[
                <String, Object?>{
                  'model': 'gpt-4o',
                  'windowOverride': 128000,
                  'defaultWindow': 128000,
                  'imageInput': true,
                },
              ],
            };
          }
          if (method == 'modelSettings/save') {
            modelSettingSaves.add(params);
            return const <String, Object?>{};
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

      // Failed turn/start preserves composer text!
      await tester.enterText(find.byType(TextField).last, 'Important unsent draft');
      await tester.pump();
      await tester.tap(find.byTooltip('Send'));
      await tester.pumpAndSettle();
      expect(find.text('Important unsent draft'), findsOneWidget);

      // Dismiss error SnackBar before retrying, then verify retry clears composer!
      ScaffoldMessenger.of(tester.element(find.byType(Scaffold))).clearSnackBars();
      await tester.pumpAndSettle();
      failTurnStart = false;
      await tester.tap(find.byTooltip('Send'));
      await tester.pumpAndSettle();
      expect(find.text('Important unsent draft'), findsNothing);

      // Failed memory/write keeps dialog open and preserves draft!
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      await tester.pumpWidget(
        KeyedSubtree(key: UniqueKey(), child: _wrapTestApp(MemoryScreen(store: store))),
      );
      await tester.pumpAndSettle();

      await tester.tap(find.byTooltip('Add Memory'));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), 'Prefers dark roast coffee');
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();
      expect(find.byType(AlertDialog), findsOneWidget);
      expect(find.text('Prefers dark roast coffee'), findsOneWidget);
      expect(find.text('Memory storage error'), findsOneWidget);
      await tester.tap(find.text('Cancel'));
      await tester.pumpAndSettle();

      // ModelParametersSheet rejects invalid context window without silently clearing override!
      await tester.pumpWidget(
        KeyedSubtree(
          key: UniqueKey(),
          child: _wrapTestApp(Scaffold(body: ModelParametersSheet(store: store))),
        ),
      );
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), 'not-a-number');
      await tester.tap(find.text('Save'));
      await tester.pumpAndSettle();
      expect(modelSettingSaves, isEmpty);
      expect(
        find.text('Context window must be a positive whole number (or blank for default).'),
        findsWidgets,
      );

      // ElicitationSheet rejects non-finite double 'NaN' and 'Infinity'!
      var responded = false;
      await tester.pumpWidget(
        KeyedSubtree(
          key: UniqueKey(),
          child: _wrapTestApp(
            Scaffold(
              body: ElicitationSheet(
                request: const InteractionRequest(
                  interactionId: 'int-num',
                  threadId: 'thread-1',
                  message: 'Enter ratio',
                  fields: <InteractionFieldSpec>[
                    InteractionFieldSpec(
                      name: 'ratio',
                      kind: InteractionFieldKind.number,
                      required: true,
                    ),
                  ],
                ),
                onRespond: (InteractionResponse _) async {
                  responded = true;
                  return true;
                },
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextFormField), 'NaN');
      await tester.tap(find.text('Submit'));
      await tester.pumpAndSettle();
      expect(responded, isFalse);
      expect(find.text('Enter a valid number'), findsOneWidget);

      // QuestionCardsWidget preserves typed answer draft when onAnswer returns false!
      var questionAttempts = 0;
      await tester.pumpWidget(
        KeyedSubtree(
          key: UniqueKey(),
          child: _wrapTestApp(
            Scaffold(
              body: QuestionCardsWidget(
                entries: const <QuestionCardEntry>[
                  QuestionCardEntry(
                    question: UserQuestion(
                      id: 'q-draft',
                      runId: 'run-1',
                      sessionId: 'thread-1',
                      title: 'Choose destination',
                      options: <String>[],
                      state: 'PENDING',
                    ),
                    mode: QuestionAnswerMode.active,
                  ),
                ],
                onAnswer: (UserQuestion _, String _) async {
                  questionAttempts++;
                  return false;
                },
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), 'Kyoto Station');
      await tester.tap(find.text('Submit'));
      await tester.pumpAndSettle();
      expect(questionAttempts, 1);
      expect(find.text('Kyoto Station'), findsOneWidget);

      store.dispose();
    });

    testWidgets('12b. permission revocation becomes visible immediately on resume using native status', (WidgetTester tester) async {
      var mcpStatusCalls = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'mcp',
                  'mcpProviders': <Map<String, Object?>>[
                    <String, Object?>{
                      'id': 'device_media',
                      'label': 'Device Media',
                      'enabled': true,
                    },
                  ],
                },
              ],
            );
          }
          if (method == 'mcp/status') {
            mcpStatusCalls++;
            // Even if server cache still claims mediaAccess=true, Android native status is authoritative!
            return const <String, Object?>{
              'titles': <String, String>{},
              'secrets': <String, Object?>{},
              'mediaProviderId': 'device_media',
              'mediaAccess': true,
            };
          }
          return const <String, Object?>{};
        },
      );

      final bridge = FakeDeviceBridge(
        status: const DeviceStatus(
          platform: 'android',
          androidUseSupported: true,
          deviceToolsSupported: true,
          notificationListenerEnabled: true,
          calendarPermissionGranted: true,
          notificationPermissionGranted: true,
        ),
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: bridge,
      );
      await store.connect();

      await tester.pumpWidget(_wrapTestApp(DeviceControlScreen(store: store)));
      await tester.pumpAndSettle();
      expect(find.text('Granted'), findsNWidgets(3));
      expect(find.text('Permission needed'), findsNothing);

      // Revoke notification listener permission while app is backgrounded, then resume!
      final callsBeforeResume = mcpStatusCalls;
      bridge.status = const DeviceStatus(
        platform: 'android',
        androidUseSupported: true,
        deviceToolsSupported: true,
        notificationListenerEnabled: false,
        calendarPermissionGranted: true,
        notificationPermissionGranted: true,
      );
      await store.setAppInFront(true);
      await tester.pumpAndSettle();

      expect(mcpStatusCalls, greaterThan(callsBeforeResume));
      expect(find.text('Permission needed'), findsOneWidget);
      expect(find.text('Open Notification Access'), findsOneWidget);

      store.dispose();
    });

    testWidgets('P2-10: ALLOW_ALL_SESSION requires explicit confirmation and UsageDataScreen marks partial cost', (WidgetTester tester) async {
      final runSetCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'confirmationMode': 'ASK_EVERY_TIME',
                },
              ],
            );
          }
          if (method == 'run/set') {
            runSetCalls.add(params);
            return const <String, Object?>{};
          }
          if (method == 'usage/read') {
            return <String, Object?>{
              'days': <String, Object?>{
                '2026-12-15': <String, Object?>{
                  'priced-model': <String, Object?>{
                    'requests': 2,
                    'inputTokens': 1000,
                    'outputTokens': 500,
                  },
                  'custom-unpriced-model': <String, Object?>{
                    'requests': 1,
                    'inputTokens': 2000,
                    'outputTokens': 1000,
                  },
                },
              },
              'prices': <String, Object?>{
                'prices': <String, Object?>{
                  'priced-model': <String, Object?>{
                    'input': 1.0,
                    'output': 2.0,
                    'currency': 'USD',
                  },
                },
              },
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

      await tester.pumpWidget(_wrapTestApp(ModelSettingsScreen(store: store)));
      await tester.pumpAndSettle();

      await tester.scrollUntilVisible(
        find.text('Allow all'),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.tap(find.text('Allow all'));
      await tester.pumpAndSettle();

      // Confirmation dialog shown; Cancel does NOT send run/set!
      expect(find.text('Enable "Allow all"?'), findsOneWidget);
      await tester.tap(find.text('Cancel'));
      await tester.pumpAndSettle();
      expect(runSetCalls, isEmpty);

      // Re-tap and Confirm -> sends ALLOW_ALL_SESSION!
      await tester.tap(find.text('Allow all'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Confirm'));
      await tester.pumpAndSettle();
      expect(
        runSetCalls.any((Map<String, Object?> p) =>
            p['confirmationMode'] == 'ALLOW_ALL_SESSION'),
        isTrue,
      );

      // UsageDataScreen marks partial cost estimate when unpriced models exist!
      await tester.pumpWidget(_wrapTestApp(UsageDataScreen(store: store)));
      await tester.pumpAndSettle();
      expect(find.text('Est. Cost (partial)'), findsOneWidget);
      expect(
        find.text(
          'Some models lack pricing data; estimate covers priced models only.',
        ),
        findsOneWidget,
      );

      store.dispose();
    });
  });

  registerHardeningWidgetR2Tests();
  registerHardeningWidgetR3Tests();
  registerHardeningWidgetR4Tests();
  registerHardeningWidgetR5Tests();
  registerHardeningWidgetR6Tests();
  registerHardeningWidgetR7Tests();
}
