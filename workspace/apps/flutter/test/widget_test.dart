import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/main.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  tearDown(() {
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMessageHandler(kProtocolChannelName, null);
    messenger.setMockMethodCallHandler(
      const MethodChannel(kDeviceChannelName),
      null,
    );
  });

  testWidgets('Phase 0 smoke performs handshake and displays capabilities',
      (WidgetTester tester) async {
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const codec = StringCodec();
    final receivedMethods = <String>[];

    messenger.setMockMessageHandler(kProtocolChannelName, (ByteData? raw) async {
      final frame = codec.decodeMessage(raw);
      final decoded = jsonDecode(frame!) as Map<String, Object?>;
      final method = decoded['method'] as String;
      final id = decoded['id'];
      receivedMethods.add(method);

      if (id != null) {
        final result = switch (method) {
          'initialize' => <String, Object?>{
              'protocolVersion': 2,
              'serverInfo': <String, Object?>{
                'name': 'bothy-mobile',
                'version': '1.0.0',
                'features': <String>[
                  'androidUse',
                  'cards',
                  'deviceMedia',
                  'fileWriting',
                  'memory',
                  'web',
                ],
              },
              'snapshot': const <String, Object?>{},
            },
          'app/inFront' => const <String, Object?>{},
          'services/list' => <String, Object?>{
              'services': <Map<String, Object?>>[
                {'id': 'deepseek', 'label': 'DeepSeek'},
                {'id': 'openai', 'label': 'OpenAI'},
              ],
            },
          _ => const <String, Object?>{},
        };
        final replyFrame = jsonEncode(<String, Object?>{
          'id': id,
          'result': result,
        });
        scheduleMicrotask(() {
          messenger.handlePlatformMessage(
            kProtocolChannelName,
            codec.encodeMessage(replyFrame),
            (ByteData? ack) {},
          );
        });
      }
      return codec.encodeMessage('ok');
    });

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
        return true;
      },
    );

    await tester.pumpWidget(const BothyMobileApp());
    await tester.pumpAndSettle();

    expect(
      receivedMethods,
      equals(['initialize', 'initialized', 'app/inFront', 'services/list']),
    );
    expect(find.text('Server: bothy-mobile'), findsOneWidget);
    expect(find.text('Protocol: v2'), findsOneWidget);
    expect(find.text('Model services: 2'), findsOneWidget);
    expect(find.text('androidUse'), findsOneWidget);
    expect(find.text('deviceMedia'), findsOneWidget);
    expect(find.text('cards'), findsOneWidget);
    expect(find.text('memory'), findsOneWidget);
    expect(find.text('platform: android'), findsOneWidget);
  });
}
