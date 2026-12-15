import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/interactions/approval_sheet.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

Widget _wrapR6App(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

/// Registers Codex Round 6 widget regressions for `R6-M01`, `R6-M02`, `R6-M04`, `R6-M05`, `R6-M06`.
void registerHardeningWidgetR6Tests() {
  group('R6-M01 & R6-M02 & R6-M04 — ApprovalSheet Context Safety (Widget)', () {
    testWidgets('earlyCompleteReverseCannotSupplyArgumentsToReplacementToolCall', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w6-m01'),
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w6-m01',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w6-m01',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
        ),
      );
      await tester.pump();

      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-1',
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-2',
          toolName: 'write_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await tester.pump();

      await tester.pumpWidget(
        _wrapR6App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w6-m01',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('write_file'), findsOneWidget);
      expect(find.textContaining('"a"'), findsNothing);
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-w6-m01'),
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

    testWidgets('sameIdHistoricalHydrationCannotOverwriteLiveApprovalArguments', (WidgetTester tester) async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 2,
                  toolCallId: 'call-live',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/live"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-w6-m04'),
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
          if (method == 'thread/readOlder') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'userMessage',
                  'id': 1,
                  'turnId': 'turn-1',
                  'label': 'You',
                  'preview': 'Write',
                  'fullText': 'Write',
                },
                toolCallItemJson(
                  id: 2,
                  toolCallId: 'call-live',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/old"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-w6-m04'),
              ],
            };
          }
          if (method == 'approval/respond') respondCalls.add(params);
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      expect(await store.refreshActiveThread(), isTrue);
      expect(await store.loadOlder(), isTrue);

      await tester.pumpWidget(
        _wrapR6App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w6-m04',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.textContaining('/old'), findsNothing);
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(respondCalls, isEmpty);

      await tester.tap(find.widgetWithText(OutlinedButton, 'Deny'));
      await tester.pumpAndSettle();
      expect(respondCalls.single['decision'], 'deny');
      store.dispose();
    });
  });

  group('R6-M05 — Unsolicited Disconnect Suppresses Review Controls (Widget)', () {
    testWidgets('unsolicitedDisconnectHidesApprovalReviewControls', (WidgetTester tester) async {
      var generation = 0;
      late FixtureTransport t1;
      final respondCalls = <Map<String, Object?>>[];
      final store = BothyStore(
        transportFactory: () async {
          generation++;
          final t = FixtureTransport(
            onRequest: (String method, Map<String, Object?> params) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  hasOlder: false,
                  items: <Map<String, Object?>>[
                    toolCallItemJson(
                      id: 1,
                      toolCallId: 'call-gen-$generation',
                      toolName: 'write_file',
                      argumentsJson: '{"gen":$generation}',
                    ),
                    approvalItemJson(
                      id: 2,
                      pendingId: 'p-w6-disc-$generation',
                      domain: 'files',
                      status: 'PENDING',
                    ),
                  ],
                );
              }
              if (method == 'approval/respond') respondCalls.add(params);
              return const <String, Object?>{};
            },
          );
          if (generation == 1) t1 = t;
          return t;
        },
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      store.dismissApprovalModal('p-w6-disc-1');

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();

      // While connected, both banner and transcript row show Review controls.
      expect(find.text('Review'), findsNWidgets(2));

      // Unsolicited transport close MUST hide ALL banners and Review buttons!
      await t1.close();
      await tester.pumpAndSettle();
      expect(store.state.connected, isFalse);
      expect(find.text('Review'), findsNothing);
      expect(find.textContaining('Approval required:'), findsNothing);

      // Genuine reconnect positive control: generation 2 restores actionable approval!
      await store.connect();
      store.dismissApprovalModal('p-w6-disc-2');
      await tester.pumpAndSettle();
      expect(store.state.connected, isTrue);
      expect(find.text('Review'), findsNWidgets(2));
      expect(
        await store.decideApproval('p-w6-disc-2', ApprovalDecision.approve),
        isTrue,
      );
      expect(respondCalls.single['pendingId'], 'p-w6-disc-2');
      expect(respondCalls.single['decision'], 'approve');
      store.dispose();
    });

    testWidgets('disconnectCannotReopenAbsenceInferredTerminalApproval', (WidgetTester tester) async {
      var generation = 0;
      late FixtureTransport t1;
      final store = BothyStore(
        transportFactory: () async {
          generation++;
          final t = FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  hasOlder: false,
                  items: <Map<String, Object?>>[
                    if (generation == 2)
                      toolCallItemJson(
                        id: 1,
                        toolCallId: 'call-g2',
                        toolName: 'write_file',
                        argumentsJson: '{"path":"/g2"}',
                      ),
                    approvalItemJson(
                      id: 10,
                      pendingId: 'p-w6-abs',
                      domain: 'files',
                      status: 'PENDING',
                    ),
                  ],
                );
              }
              if (method == 'thread/read') {
                return <String, Object?>{
                  'threadId': 't1',
                  'hasOlder': false,
                  'items': <Map<String, Object?>>[
                    <String, Object?>{
                      'type': 'message',
                      'id': 50,
                      'role': 'ASSISTANT',
                      'content': 'Done',
                    },
                  ],
                };
              }
              return const <String, Object?>{};
            },
          );
          if (generation == 1) t1 = t;
          return t;
        },
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      expect(await store.refreshActiveThread(), isTrue);
      t1.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-w6-abs',
          domain: 'files',
          status: 'PENDING',
        ),
      });
      await tester.pump();

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Resolved · files'), findsOneWidget);
      expect(find.text('Review'), findsNothing);

      // Unsolicited disconnect MUST NOT reopen Review or flip back to Pending!
      await t1.close();
      await tester.pumpAndSettle();
      expect(find.text('Resolved · files'), findsOneWidget);
      expect(find.textContaining('Pending'), findsNothing);
      expect(find.text('Review'), findsNothing);

      // Reconnect on generation 2 accepts fresh authoritative approval cleanly.
      await store.connect();
      store.dismissApprovalModal('p-w6-abs');
      await tester.pumpAndSettle();
      expect(find.text('Review'), findsNWidgets(2));
      store.dispose();
    });

    testWidgets('disconnectCannotResurrectSuspendedHistoricalApproval', (WidgetTester tester) async {
      var generation = 0;
      late FixtureTransport t1;
      final store = BothyStore(
        transportFactory: () async {
          generation++;
          final t = FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  hasOlder: generation == 1,
                  items: generation == 1
                      ? <Map<String, Object?>>[
                          approvalItemJson(
                            id: -3,
                            pendingId: 'p-w6-susp',
                            domain: 'files',
                            status: 'PENDING',
                          ),
                          <String, Object?>{
                            'type': 'message',
                            'id': 50,
                            'role': 'ASSISTANT',
                            'content': 'Latest',
                          },
                        ]
                      : <Map<String, Object?>>[
                          toolCallItemJson(
                            id: 1,
                            toolCallId: 'call-g2',
                            toolName: 'write_file',
                            argumentsJson: '{"path":"/g2"}',
                          ),
                          approvalItemJson(
                            id: 2,
                            pendingId: 'p-w6-susp',
                            domain: 'files',
                            status: 'PENDING',
                          ),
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
                      pendingId: 'p-w6-susp',
                      domain: 'files',
                      status: 'PENDING',
                    ),
                  ],
                };
              }
              return const <String, Object?>{};
            },
          );
          if (generation == 1) t1 = t;
          return t;
        },
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      expect(await store.loadOlder(), isTrue);
      t1.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -3,
      });
      await tester.pump();

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Review'), findsNothing);

      // Unsolicited disconnect MUST NOT resurrect suspended historical row 10!
      await t1.close();
      await tester.pumpAndSettle();
      expect(store.state.isApprovalSuspended('p-w6-susp'), isTrue);
      expect(find.text('Review'), findsNothing);

      // Reconnect on generation 2 cleanly restores fresh approval controls.
      await store.connect();
      store.dismissApprovalModal('p-w6-susp');
      await tester.pumpAndSettle();
      expect(find.text('Review'), findsNWidgets(2));
      store.dispose();
    });
  });

  group('R6-M06 — Canonical Terminal-Status Precedence in Transcript UI (Widget)', () {
    testWidgets('historicalConflictingTerminalCannotOverrideExplicitApprovalResolution', (WidgetTester tester) async {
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
                  'content': 'Latest message',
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
                  pendingId: 'p-w6-m06',
                  domain: 'files',
                  status: 'APPROVED',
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

      await tester.pumpWidget(
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();

      // Authoritative approval/resolved(EXPIRED) arrives first while item 10 is off-window.
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-w6-m06',
        'status': 'EXPIRED',
      });
      await tester.pumpAndSettle();

      // Load older page containing conflicting APPROVED row 10!
      expect(await store.loadOlder(), isTrue);
      await tester.pumpAndSettle();

      // Immediately after historical response: displayed status MUST be Expired (never Approved)!
      expect(find.text('Expired · files'), findsOneWidget);
      expect(find.textContaining('Approved'), findsNothing);
      expect(find.text('Review'), findsNothing);

      // Subsequent stale PENDING update MUST keep displayed status as Expired (no oscillation)!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-w6-m06',
          domain: 'files',
          status: 'PENDING',
        ),
      });
      await tester.pumpAndSettle();

      expect(find.text('Expired · files'), findsOneWidget);
      expect(find.textContaining('Pending'), findsNothing);
      expect(find.textContaining('Approved'), findsNothing);
      expect(find.text('Review'), findsNothing);
      store.dispose();
    });
  });
}
