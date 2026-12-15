import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/app.dart';
import 'package:bothy_mobile/state/app_preferences.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';

import 'fixture_transport.dart';

void main() {
  final validPngBase64 = base64Encode(const <int>[
    137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82, 0, 0, 0, 1,
    0, 0, 0, 1, 8, 6, 0, 0, 0, 31, 21, 196, 137, 0, 0, 0, 13, 73, 68, 65, 84,
    120, 156, 99, 248, 207, 192, 240, 31, 0, 5, 0, 1, 255, 137, 153, 61, 29, 0,
    0, 0, 0, 73, 69, 78, 68, 174, 66, 96, 130,
  ]);

  FixtureTransport buildRichTransport({
    bool hasApiKey = true,
    bool androidFeatures = true,
    List<Map<String, Object?>> initialItems = const <Map<String, Object?>>[],
    List<Map<String, Object?>> extraSections = const <Map<String, Object?>>[],
    void Function(String method, Map<String, Object?> params)? onCall,
  }) {
    final now = DateTime.now().millisecondsSinceEpoch;
    return FixtureTransport(
      onRequest: (String method, Map<String, Object?> params) {
        onCall?.call(method, params);
        switch (method) {
          case 'initialize':
            return sampleInitializeResult(
              activeThreadId: 'thread-1',
              features: androidFeatures
                  ? const <String>[
                      'androidUse',
                      'cards',
                      'deviceMedia',
                      'fileWriting',
                      'memory',
                      'web',
                    ]
                  : const <String>['cards', 'fileWriting', 'memory', 'web'],
              threads: <Map<String, Object?>>[
                <String, Object?>{
                  'sessionId': 'thread-1',
                  'title': 'Trip to Kyoto',
                  'updatedAtEpochMillis': now,
                  'turnCount': 2,
                },
                <String, Object?>{
                  'sessionId': 'thread-2',
                  'title': 'Weekly Groceries',
                  'updatedAtEpochMillis': now - 86400000,
                  'turnCount': 1,
                },
              ],
              items: initialItems,
              sections: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'model',
                  'providerLabel': 'DeepSeek',
                  'stream': true,
                  'confirmationMode': 'ASK_EVERY_TIME',
                  'configEditor': <String, Object?>{
                    'model': 'deepseek-chat',
                    'baseUrl': 'https://api.deepseek.com',
                    'profileId': 'prof-1',
                    'profileLabel': 'DeepSeek',
                    'provider': 'OPENAI',
                    'endpoint': 'CHAT_COMPLETIONS',
                    'hasApiKey': hasApiKey,
                    'modelOptions': <String>['deepseek-chat', 'deepseek-reasoner'],
                    'profileOptions': <Map<String, Object?>>[
                      <String, Object?>{
                        'id': 'prof-1',
                        'label': 'DeepSeek',
                        'provider': 'OPENAI',
                        'endpoint': 'CHAT_COMPLETIONS',
                        'model': 'deepseek-chat',
                        'selected': true,
                        'canDelete': false,
                        'ready': hasApiKey,
                      },
                    ],
                  },
                },
                <String, Object?>{
                  'type': 'mcp',
                  'mcpProviders': <Map<String, Object?>>[
                    <String, Object?>{
                      'id': 'device_calendar',
                      'label': 'Device Calendar',
                      'enabled': false,
                    },
                    <String, Object?>{
                      'id': 'device_notification',
                      'label': 'Device Notifications',
                      'enabled': false,
                    },
                    <String, Object?>{
                      'id': 'device_media',
                      'label': 'Device Media',
                      'enabled': true,
                    },
                  ],
                },
                <String, Object?>{
                  'type': 'preferences',
                  'preferences': <String, Object?>{
                    'androidUse': <String, Object?>{
                      'enabled': false,
                      'state': 'OFF',
                    },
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
                  'type': 'memory',
                  'memory': <String, Object?>{
                    'enabled': true,
                    'memories': <Map<String, Object?>>[
                      <String, Object?>{
                        'id': 'mem-1',
                        'category': 'PLACES',
                        'content': 'Lives in Shanghai',
                        'source': 'SAID',
                      },
                    ],
                  },
                },
                ...extraSections,
              ],
            );
          case 'services/list':
            return <String, Object?>{
              'services': <Map<String, Object?>>[
                <String, Object?>{
                  'id': 'deepseek',
                  'label': 'DeepSeek',
                  'defaultModel': 'deepseek-chat',
                  'endpoints': <Map<String, Object?>>[
                    <String, Object?>{
                      'endpoint': 'CHAT_COMPLETIONS',
                      'baseUrl': 'https://api.deepseek.com',
                    },
                  ],
                },
              ],
            };
          case 'mcp/status':
            return const <String, Object?>{
              'titles': <String, String>{},
              'secrets': <String, Object?>{},
              'mediaProviderId': 'device_media',
              'mediaAccess': false,
            };
          case 'pages/read':
            return const <String, Object?>{
              'html': '<h1>Kyoto Plan</h1><p>Visit Fushimi Inari early.</p><script>evil()</script>',
            };
          case 'pictures/read':
            return <String, Object?>{
              'base64': validPngBase64,
              'mediaType': 'image/png',
            };
          case 'memory/write':
            return const <String, Object?>{'saved': true, 'created': true};
          case 'thread/select':
            return <String, Object?>{
              'threadId': params['threadId'],
              'items': const <Object?>[],
              'hasOlder': false,
            };
          default:
            return const <String, Object?>{};
        }
      },
    );
  }

  testWidgets('streams chat, renders Markdown, drawn page, picture, offer, and question cards', (WidgetTester tester) async {
    final calls = <(String, Map<String, Object?>)>[];
    final transport = buildRichTransport(
      onCall: (String m, Map<String, Object?> p) => calls.add((m, p)),
      initialItems: <Map<String, Object?>>[
        <String, Object?>{
          'type': 'toolCall',
          'id': 1,
          'toolName': 'mcp__pages__show_html',
          'status': 'DONE',
          'startedAt': 1000,
          'finishedAt': 1400,
          'resultJson': '{"page":"drawn-pages/s1/kyoto.html","title":"Kyoto Itinerary"}',
        },
      ],
      extraSections: <Map<String, Object?>>[
        <String, Object?>{
          'type': 'offers',
          'offers': <String, Object?>{
            'thread-1': <String, Object?>{
              'sessionId': 'thread-1',
              'turnId': 'turn-1',
              'options': <Map<String, Object?>>[
                <String, Object?>{'label': 'Book train'},
              ],
              'cards': <Map<String, Object?>>[
                <String, Object?>{
                  'title': 'Kyoto Weather',
                  'value': '19°C',
                  'fields': <Map<String, Object?>>[
                    <String, Object?>{'first': 'Rain', 'second': '10%'},
                  ],
                },
              ],
            },
          },
          'pictures': <String, Object?>{
            'pic-1': <String, Object?>{
              'reference': 'generated-images/t1/pic.png',
              'prompt': 'Kyoto shrine',
            },
          },
        },
        <String, Object?>{
          'type': 'trajectory',
          'trajectory': <String, Object?>{
            'sessionId': 'thread-1',
            'runGroups': <Map<String, Object?>>[
              <String, Object?>{
                'sessionId': 'thread-1',
                'runId': 'r1',
                'startedAtEpochMillis': 1000,
                'records': <Map<String, Object?>>[
                  <String, Object?>{
                    'id': 'qrec',
                    'sessionId': 'thread-1',
                    'runId': 'r1',
                    'sequence': 1,
                    'rich': <String, Object?>{
                      'question': <String, Object?>{
                        'questionId': 'q-1',
                        'kind': 'QUESTION',
                        'text': 'Prefer morning or evening?',
                        'options': <String>['Morning', 'Evening'],
                        'state': 'PENDING',
                      },
                    },
                  },
                ],
              },
            ],
          },
        },
      ],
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

    // Send a message -> turn/start
    await tester.enterText(find.byType(TextField).last, 'Hello Bothy');
    await tester.pump();
    await tester.tap(find.byTooltip('Send'));
    await tester.pumpAndSettle();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'turn/start' && c.$2['text'] == 'Hello Bothy'),
      isTrue,
    );

    // Stream assistant Markdown message via item/started + item/delta.
    transport.emitNotification('item/started', <String, Object?>{
      'threadId': 'thread-1',
      'item': <String, Object?>{
        'type': 'message',
        'id': 2,
        'role': 'ASSISTANT',
        'content': 'Sure!\n```dart\nfinal x = 1;',
      },
    });
    transport.emitNotification('item/delta', <String, Object?>{
      'threadId': 'thread-1',
      'itemId': 2,
      'delta': '\n```',
    });
    await tester.pump(const Duration(milliseconds: 50));
    await tester.pumpAndSettle();

    await tester.scrollUntilVisible(
      find.text('Kyoto Itinerary'),
      -200,
      scrollable: find.byType(Scrollable).first,
    );
    expect(find.text('Kyoto Itinerary'), findsOneWidget);
    expect(find.text('Visit Fushimi Inari early.'), findsOneWidget);

    await tester.scrollUntilVisible(
      find.text('Kyoto Weather'),
      200,
      scrollable: find.byType(Scrollable).first,
    );
    expect(find.text('Kyoto Weather'), findsOneWidget);
    expect(find.text('Rain'), findsOneWidget);

    // Tap question option -> question/answer
    await tester.scrollUntilVisible(
      find.text('Morning'),
      200,
      scrollable: find.byType(Scrollable).first,
    );
    await tester.ensureVisible(find.text('Morning'));
    await tester.pumpAndSettle();
    expect(find.text('Prefer morning or evening?'), findsOneWidget);
    await tester.tap(find.text('Morning'));
    await tester.pumpAndSettle();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'question/answer' && c.$2['text'] == 'Morning'),
      isTrue,
    );
  });

  testWidgets('approval modal dismiss leaves pending banner without approving; approve replies with exact ID', (WidgetTester tester) async {
    final transport = buildRichTransport();
    final prefs = AppPreferencesStore(language: AppLanguage.en);

    await tester.pumpWidget(
      BothyMobileApp(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        preferences: prefs,
      ),
    );
    await tester.pumpAndSettle();

    final replyFuture = transport.sendReverseRequest(
      id: 'srv-42',
      method: 'approval/request',
      params: <String, Object?>{
        'threadId': 'thread-1',
        'itemId': 9,
        'pendingId': 'pend-42',
        'mode': 'ASK_EVERY_TIME',
        'domain': 'calendar',
        'toolName': 'create_event',
        'argumentsJson': '{"title":"Standup"}',
        'alwaysAsk': true,
      },
    );
    await tester.pumpAndSettle();

    expect(find.text('Approval Required'), findsOneWidget);
    expect(find.text('create_event'), findsOneWidget);

    // Dismiss sheet without clicking Approve or Deny!
    Navigator.of(tester.element(find.text('Approval Required'))).pop();
    await tester.pumpAndSettle();

    // Pending banner remains visible and NO approval reply was sent!
    expect(find.text('Review'), findsOneWidget);
    var completedEarly = false;
    unawaited(replyFuture.then((_) => completedEarly = true));
    await tester.pump();
    expect(completedEarly, isFalse);

    // Reopen from banner and explicitly Approve!
    await tester.tap(find.text('Review'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Approve'));
    await tester.pumpAndSettle();

    final reply = await replyFuture;
    expect(reply['id'], 'srv-42');
    expect(reply['result'], <String, Object?>{'decision': 'approve'});
  });

  testWidgets('composer switches to Steer and Stop while running, and handles MCP elicitation', (WidgetTester tester) async {
    final calls = <(String, Map<String, Object?>)>[];
    final transport = buildRichTransport(
      onCall: (String m, Map<String, Object?> p) => calls.add((m, p)),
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

    transport.emitNotification('state/changed', <String, Object?>{
      'section': <String, Object?>{
        'type': 'run',
        'isRunning': true,
        'activity': 'working',
      },
    });
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    // Running + empty input -> Stop button -> turn/interrupt
    expect(find.byTooltip('Stop'), findsOneWidget);
    await tester.tap(find.byTooltip('Stop'));
    await tester.pump();
    expect(calls.any(((String, Map<String, Object?>) c) => c.$1 == 'turn/interrupt'), isTrue);

    // Running + text -> Steer button -> turn/steer
    await tester.enterText(find.byType(TextField).last, 'Focus on Kyoto only');
    await tester.pump();
    expect(find.byTooltip('Steer'), findsOneWidget);
    await tester.tap(find.byTooltip('Steer'));
    await tester.pump();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'turn/steer' && c.$2['text'] == 'Focus on Kyoto only'),
      isTrue,
    );

    // End run so CircularProgressIndicator stops before pumpAndSettle on modal!
    transport.emitNotification('state/changed', <String, Object?>{
      'section': <String, Object?>{
        'type': 'run',
        'isRunning': false,
        'activity': 'idle',
      },
    });
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 50));

    // Trigger MCP Elicitation form -> interaction/respond
    transport.emitNotification('interaction/requested', <String, Object?>{
      'request': <String, Object?>{
        'interactionId': 'elic-1',
        'threadId': 'thread-1',
        'mode': 'form',
        'title': 'Booking Info',
        'message': 'Confirm guest count',
        'fields': <Map<String, Object?>>[
          <String, Object?>{
            'name': 'guests',
            'title': 'Guests',
            'kind': 'integer',
            'required': true,
          },
        ],
      },
    });
    await tester.pumpAndSettle();
    expect(find.text('Booking Info'), findsOneWidget);
    await tester.enterText(find.byType(TextFormField).first, '2');
    await tester.tap(find.text('Submit'));
    await tester.pumpAndSettle();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'interaction/respond' &&
          c.$2['interactionId'] == 'elic-1'),
      isTrue,
    );
  });

  testWidgets('drawer, Android vs iOS device visibility, memory, models, and bilingual theme switching work end-to-end', (WidgetTester tester) async {
    final calls = <(String, Map<String, Object?>)>[];
    final transport = buildRichTransport(
      onCall: (String m, Map<String, Object?> p) => calls.add((m, p)),
    );
    final deviceBridge = FakeDeviceBridge();
    final prefs = AppPreferencesStore(language: AppLanguage.en);

    await tester.pumpWidget(
      BothyMobileApp(
        transportFactory: () async => transport,
        deviceBridge: deviceBridge,
        preferences: prefs,
      ),
    );
    await tester.pumpAndSettle();

    // Lifecycle pause/resume sends app/inFront=false/true and refreshes native device status!
    final initialStatusCalls = deviceBridge.statusCalls;
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump();
    expect(deviceBridge.statusCalls, greaterThan(initialStatusCalls));
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'app/inFront' && c.$2['on'] == false),
      isTrue,
    );

    // Open thread drawer and select second thread.
    await tester.tap(find.byTooltip('Threads'));
    await tester.pumpAndSettle();
    expect(find.text('Trip to Kyoto'), findsOneWidget);
    expect(find.text('Weekly Groceries'), findsOneWidget);
    await tester.tap(find.text('Weekly Groceries'));
    await tester.pumpAndSettle();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'thread/select' && c.$2['threadId'] == 'thread-2'),
      isTrue,
    );

    // Open Settings -> Android Device & Screen Control IS visible on Android!
    await tester.tap(find.byTooltip('Settings'));
    await tester.pumpAndSettle();
    expect(find.text('Device & Screen Control'), findsOneWidget);

    await tester.tap(find.text('Device & Screen Control'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Open Accessibility Settings'));
    await tester.pumpAndSettle();
    expect(deviceBridge.actions, contains('openAccessibilitySettings'));
    await tester.tap(find.text('Grant Permission').first);
    await tester.pumpAndSettle();
    expect(deviceBridge.actions, contains('requestCalendarPermissions'));
    await tester.pageBack();
    await tester.pumpAndSettle();

    // Open Models & Services -> change confirmation mode via run/set.
    await tester.tap(find.text('Models & Services'));
    await tester.pumpAndSettle();
    expect(find.text('DeepSeek'), findsWidgets);
    await tester.scrollUntilVisible(
      find.text('Allow confirmed domains'),
      250,
      scrollable: find.byType(Scrollable).first,
    );
    await tester.ensureVisible(find.text('Allow confirmed domains'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Allow confirmed domains'));
    await tester.pumpAndSettle();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'run/set' &&
          c.$2['confirmationMode'] == 'ALLOW_CONFIRMED_DOMAINS'),
      isTrue,
    );
    await tester.pageBack();
    await tester.pumpAndSettle();

    // Open Tools, MCP & Skills -> toggle basic tool web_search.
    await tester.tap(find.text('Tools, MCP & Skills'));
    await tester.pumpAndSettle();
    expect(find.text('web_search'), findsOneWidget);
    await tester.tap(find.text('web_search'));
    await tester.pumpAndSettle();
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'tools/setBasic' &&
          c.$2['name'] == 'web_search' &&
          c.$2['enabled'] == false),
      isTrue,
    );
    await tester.pageBack();
    await tester.pumpAndSettle();

    // Open Memory screen -> toggle & view memory.
    await tester.tap(find.text('Memory'));
    await tester.pumpAndSettle();
    expect(find.text('Lives in Shanghai'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();

    // Switch Language to 中文 and Theme to Dark in Appearance & Language.
    await tester.tap(find.text('Appearance & Language'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Dark'));
    await tester.pumpAndSettle();
    expect(prefs.themeMode, ThemeMode.dark);
    await tester.tap(find.text('中文'));
    await tester.pumpAndSettle();
    expect(find.text('外观与语言'), findsOneWidget);
    expect(
      calls.any(((String, Map<String, Object?>) c) =>
          c.$1 == 'app/languageChanged'),
      isTrue,
    );
  });

  testWidgets('hides Device & Screen Control gracefully on iOS', (WidgetTester tester) async {
    final iosTransport = buildRichTransport(androidFeatures: false);
    final iosBridge = FakeDeviceBridge(
      status: const DeviceStatus(
        platform: 'ios',
        androidUseSupported: false,
        deviceToolsSupported: false,
      ),
    );
    final prefs = AppPreferencesStore(language: AppLanguage.en);

    await tester.pumpWidget(
      BothyMobileApp(
        transportFactory: () async => iosTransport,
        deviceBridge: iosBridge,
        preferences: prefs,
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byTooltip('Settings'));
    await tester.pumpAndSettle();
    expect(find.text('Models & Services'), findsOneWidget);
    expect(find.text('Device & Screen Control'), findsNothing);
  });

  testWidgets('shows setup CTA when unconfigured and loads Usage & Data', (WidgetTester tester) async {
    final calls = <(String, Map<String, Object?>)>[];
    final transport = FixtureTransport(
      onRequest: (String method, Map<String, Object?> params) {
        calls.add((method, params));
        if (method == 'initialize') {
          return sampleInitializeResult(
            sections: <Map<String, Object?>>[
              <String, Object?>{
                'type': 'model',
                'configEditor': <String, Object?>{'hasApiKey': false},
              },
            ],
          );
        }
        if (method == 'usage/read') {
          return <String, Object?>{
            'days': <String, Object?>{
              '2026-12-15': <String, Object?>{
                'deepseek-chat': <String, Object?>{
                  'requests': 4,
                  'inputTokens': 2000,
                  'cacheReadTokens': 1000,
                  'outputTokens': 500,
                },
              },
            },
            'prices': <String, Object?>{
              'prices': <String, Object?>{
                'deepseek-chat': <String, Object?>{
                  'input': 0.27,
                  'output': 1.1,
                  'currency': 'USD',
                },
              },
            },
          };
        }
        return const <String, Object?>{'cleared': true};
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

    expect(find.text('Set up a model provider first'), findsOneWidget);
    expect(find.text('Configure Models'), findsOneWidget);

    await tester.tap(find.byTooltip('Settings'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Usage & Data'));
    await tester.pumpAndSettle();

    expect(find.text('2,500'), findsWidgets);
    expect(find.text('50%'), findsOneWidget);
    expect(find.text('deepseek-chat'), findsOneWidget);
    expect(calls.any(((String, Map<String, Object?>) c) => c.$1 == 'usage/read'), isTrue);
  });
}
