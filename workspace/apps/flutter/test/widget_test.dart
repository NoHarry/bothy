import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

void main() {
  FixtureTransport buildV3Transport({
    void Function(String method, Map<String, Object?> params)? onCall,
  }) {
    final now = DateTime.now().millisecondsSinceEpoch;
    final s1 = sampleSessionSummary(
      sessionId: 'session-1',
      title: 'Trip to Kyoto',
      updatedAtEpochMillis: now,
      headSeq: 2,
    );
    final s2 = sampleSessionSummary(
      sessionId: 'session-2',
      title: 'Weekly Groceries',
      updatedAtEpochMillis: now - 86400000,
      headSeq: 1,
    );
    var approvalMode = 'ASK';
    String? reasoningEffort;

    return FixtureTransport(
      onRequest: (String method, Map<String, Object?> params) {
        onCall?.call(method, params);
        switch (method) {
          case 'initialize':
            return sampleInitializeResult(approvalMode: approvalMode);
          case 'config/get':
            return sampleConfigSnapshot(
              approvalMode: approvalMode,
              reasoningEffort: reasoningEffort,
            );
          case 'config/setOption':
            if (params['key'] == 'approvalMode') {
              approvalMode = params['value']?.toString() ?? 'ASK';
            } else if (params['key'] == 'reasoningEffort') {
              reasoningEffort = params['value']?.toString();
            }
            return sampleConfigSnapshot(
              approvalMode: approvalMode,
              reasoningEffort: reasoningEffort,
            );
          case 'session/list':
            return <String, Object?>{'items': <Map<String, Object?>>[s1, s2]};
          case 'session/read':
            final sid = params['sessionId']?.toString() ?? 'session-1';
            return sampleSessionRead(
              summary: sid == 'session-2' ? s2 : s1,
              items: <Map<String, Object?>>[
                sampleSessionItem(
                  itemId: '$sid-u1',
                  kind: 'USER_MESSAGE',
                  text: sid == 'session-2' ? 'Buy milk' : 'Plan Kyoto',
                ),
              ],
            );
          case 'session/subscribe':
            return const <String, Object?>{'cursorSeq': 1};
          case 'services/list':
            return const <String, Object?>{'services': <Object?>[]};
          case 'memory/read':
            return const <String, Object?>{
              'enabled': true,
              'memories': <Object?>[],
            };
          default:
            return const <String, Object?>{};
        }
      },
    );
  }

  testWidgets('connects over Protocol v3, displays active model pill, and switches focusedSessionId', (
    WidgetTester tester,
  ) async {
    final calledMethods = <String>[];
    final transport = buildV3Transport(
      onCall: (String method, Map<String, Object?> _) =>
          calledMethods.add(method),
    );

    await tester.pumpWidget(
      BothyMobileApp(
        preferences: AppPreferencesStore(),
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      ),
    );
    await tester.pumpAndSettle();

    expect(find.text('deepseek-chat'), findsOneWidget);
    expect(find.text('Plan Kyoto'), findsOneWidget);
    expect(calledMethods, contains('initialize'));
    expect(calledMethods, contains('session/list'));
    expect(calledMethods, contains('session/read'));
    expect(calledMethods, contains('session/subscribe'));

    // Open drawer and switch to session-2.
    await tester.tap(find.byIcon(Icons.menu_rounded));
    await tester.pumpAndSettle();
    expect(find.text('Weekly Groceries'), findsOneWidget);

    await tester.tap(find.text('Weekly Groceries'));
    await tester.pumpAndSettle();
    expect(find.text('Buy milk'), findsOneWidget);
  });
}
