import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/design/bothy_theme.dart';
import 'package:bothy_mobile/features/interactions/approval_sheet.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

Widget _wrapR5App(Widget home) {
  return MaterialApp(
    theme: buildBothyTheme(Brightness.light),
    locale: const Locale('en'),
    supportedLocales: const <Locale>[Locale('en'), Locale('zh')],
    localizationsDelegates: GlobalMaterialLocalizations.delegates,
    home: home,
  );
}

/// Registers Codex Round 5 widget hardening regressions (`R5-M01`, `R5-M03`, `R5-M04`).
void registerHardeningWidgetR5Tests() {
  group('R5-M01 — Changed Tool Cannot Inherit Prior Arguments in ApprovalSheet (Widget)', () {
    testWidgets('changedToolWithoutArgumentsCannotInheritPreviousToolArgumentsAfterPaging', (WidgetTester tester) async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-write',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/safe.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w5-page'),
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
          if (method == 'approval/respond') respondCalls.add(params);
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-write',
          toolName: 'write_file',
          argumentsJson: '{"path":"/safe.txt"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-del',
          toolName: 'delete_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await tester.pump();
      expect(await store.refreshActiveThread(), isTrue);

      await tester.pumpWidget(
        _wrapR5App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w5-page',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('delete_file'), findsOneWidget);
      expect(find.textContaining('/safe.txt'), findsNothing);
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        await store.decideApproval('p-w5-page', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);

      await tester.tap(find.widgetWithText(OutlinedButton, 'Deny'));
      await tester.pumpAndSettle();
      expect(respondCalls, hasLength(1));
      expect(respondCalls.single['decision'], 'deny');
      store.dispose();
    });

    testWidgets('nameOnlyLateReverseCannotApproveWithArgumentsFromPreviousTool', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-write',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/safe.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w5-rev'),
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

      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-write',
          toolName: 'write_file',
          argumentsJson: '{"path":"/safe.txt"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-del',
          toolName: 'delete_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await tester.pump();
      expect(await store.refreshActiveThread(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w5-name-only',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w5-rev',
          itemId: 2,
          toolName: 'delete_file',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR5App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w5-rev',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('delete_file'), findsOneWidget);
      expect(find.textContaining('/safe.txt'), findsNothing);
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        await store.decideApproval('p-w5-rev', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-w5-name-only'),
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

    testWidgets('changedToolCallIdWithSameToolNameCannotInheritUnrelatedArguments', (WidgetTester tester) async {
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
                  argumentsJson: '{"path":"/harmless.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w5-callid'),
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

      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-1',
          toolName: 'write_file',
          argumentsJson: '{"path":"/harmless.txt"}',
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
      expect(await store.refreshActiveThread(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-w5-callid',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w5-callid',
          itemId: 2,
          toolName: 'write_file',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR5App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w5-callid',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('write_file'), findsOneWidget);
      expect(find.textContaining('/harmless.txt'), findsNothing);
      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        await store.decideApproval('p-w5-callid', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-w5-callid'),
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
  });

  group('R5-M03 — Terminal Approval Rendering & No Dead Review Button (Widget)', () {
    testWidgets('resolvedBeforeOlderPendingPagePreservesDisplayedTerminalStatus', (WidgetTester tester) async {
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
                  'content': 'Recent message',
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
                  pendingId: 'p-w5-exp',
                  domain: 'files',
                  status: 'PENDING',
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

      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-w5-exp',
        'status': 'EXPIRED',
      });
      await tester.pumpAndSettle();

      expect(await store.loadOlder(), isTrue);
      await tester.pumpAndSettle();

      final row = store.state.items.whereType<ApprovalItem>().single;
      expect(row.status, ConfirmationStatus.expired);
      expect(find.text('Expired · files'), findsOneWidget);
      expect(find.textContaining('Pending'), findsNothing);
      expect(find.text('Review'), findsNothing);
      store.dispose();
    });

    testWidgets('latePendingUpdateCannotDowngradeDisplayedTerminalApproval', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-w5-late',
                  domain: 'files',
                  status: 'DENIED',
                ),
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
        BothyMobileApp(
          store: store,
          deviceBridge: FakeDeviceBridge(),
          preferences: AppPreferencesStore(language: AppLanguage.en),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('Denied · files'), findsOneWidget);
      expect(find.text('Review'), findsNothing);

      // Late stale item/updated with PENDING MUST NOT downgrade status or show Review!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-w5-late',
          domain: 'files',
          status: 'PENDING',
        ),
      });
      await tester.pumpAndSettle();

      final row = store.state.items.whereType<ApprovalItem>().single;
      expect(row.status, ConfirmationStatus.denied);
      expect(find.text('Denied · files'), findsOneWidget);
      expect(find.textContaining('Pending'), findsNothing);
      expect(find.text('Review'), findsNothing);
      store.dispose();
    });

    testWidgets('terminalApprovalTranscriptNeverShowsDeadReviewButton', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-w5-abs',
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
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      // Absence-inferred terminalization (no server-supplied concrete status).
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.approvalEvidence['p-w5-abs']?.terminal, isTrue);
      expect(store.state.approvalEvidence['p-w5-abs']?.terminalStatus, isNull);

      // Stale PENDING row re-arrives after absence terminalization.
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-w5-abs',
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

      // Must NOT render as Pending, must NOT fabricate Approved/Denied, and ZERO Review button!
      expect(find.text('Resolved · files'), findsOneWidget);
      expect(find.textContaining('Pending'), findsNothing);
      expect(find.textContaining('Approved'), findsNothing);
      expect(find.textContaining('Denied'), findsNothing);
      expect(find.text('Review'), findsNothing);
      store.dispose();
    });
  });

  group('R5-M04 — Lossless JSON Numbers in ApprovalSheet (Widget)', () {
    testWidgets('precisionLosingArgumentsCannotOverrideRetainedApprovalEvidence', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-prec',
                  toolName: 'transfer',
                  argumentsJson: '{"accountId":9223372036854775808,"rate":1.0000000000000001}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-w5-prec'),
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
        id: 'rev-w5-prec',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w5-prec',
          itemId: 2,
          toolName: 'transfer',
          argumentsJson: '{"accountId":9223372036854775809,"rate":1.0}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR5App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w5-prec',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(
        tester.widget<FilledButton>(find.widgetWithText(FilledButton, 'Approve')).onPressed,
        isNull,
      );
      expect(
        await store.decideApproval('p-w5-prec', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-w5-prec'),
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

    testWidgets('overflowingJsonNumberCannotBreakApprovalSheet', (WidgetTester tester) async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(id: 2, pendingId: 'p-w5-overflow'),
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
        id: 'rev-w5-overflow',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-w5-overflow',
          itemId: 2,
          toolName: 'transfer',
          argumentsJson:
              '{"accountId":9223372036854775808,"ratio":1.0000000000000001,"huge":1e309}',
        ),
      );
      await tester.pump();

      await tester.pumpWidget(
        _wrapR5App(
          Scaffold(
            body: ApprovalSheet(
              store: store,
              connectionGeneration: store.connectionGeneration,
              pendingId: 'p-w5-overflow',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(tester.takeException(), isNull);
      // Preserves exact lossless tokens instead of double rounding or throwing!
      expect(find.textContaining('9223372036854775808'), findsOneWidget);
      expect(find.textContaining('1.0000000000000001'), findsOneWidget);
      expect(find.textContaining('1e309'), findsOneWidget);
      expect(find.textContaining('9223372036854776000'), findsNothing);
      expect(find.textContaining('Infinity'), findsNothing);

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
}
