import 'dart:async';

import 'package:bothy_mobile/protocol/json_rpc.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/protocol/settings_models.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

void main() {
  group('BothyState reducer golden tests', () {
    test('handles item/started, item/delta, item/moved (opaque order), and item/removed', () {
      var state = BothyState.fromInitialize(
        InitializeResult.fromJson(
          sampleInitializeResult(
            activeThreadId: 't1',
            items: <Map<String, Object?>>[
              <String, Object?>{
                'type': 'userMessage',
                'id': 100,
                'label': 'You',
                'preview': 'Hi',
                'fullText': 'Hi',
              },
              <String, Object?>{
                'type': 'message',
                'id': 50,
                'role': 'ASSISTANT',
                'content': 'Hel',
              },
            ],
          ),
        ),
      );

      // Server order is [100, 50] (NOT sorted numerically!).
      expect(state.items.map((ConversationItem e) => e.id).toList(), [100, 50]);

      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'item/delta',
          params: <String, Object?>{
            'threadId': 't1',
            'itemId': 50,
            'delta': 'lo!',
          },
        ),
      );
      expect((state.items[1] as MessageItem).content, 'Hello!');

      // Add a tool call (id 25) then move it BEFORE item 50.
      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'item/started',
          params: <String, Object?>{
            'threadId': 't1',
            'item': <String, Object?>{
              'type': 'toolCall',
              'id': 25,
              'toolName': 'web_search',
              'status': 'RUNNING',
              'startedAt': 1000,
            },
          },
        ),
      );
      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'item/moved',
          params: <String, Object?>{
            'threadId': 't1',
            'itemId': 25,
            'beforeItemId': 50,
          },
        ),
      );
      expect(
        state.items.map((ConversationItem e) => e.id).toList(),
        [100, 25, 50],
      );

      // Move 100 to end (beforeItemId: null).
      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'item/moved',
          params: <String, Object?>{
            'threadId': 't1',
            'itemId': 100,
            'beforeItemId': null,
          },
        ),
      );
      expect(
        state.items.map((ConversationItem e) => e.id).toList(),
        [25, 50, 100],
      );

      // Remove 25 clears its fold state too.
      state = state.copyWith(folded: const <int, bool>{25: false});
      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'item/removed',
          params: <String, Object?>{'threadId': 't1', 'itemId': 25},
        ),
      );
      expect(state.items.map((ConversationItem e) => e.id).toList(), [50, 100]);
      expect(state.folded.containsKey(25), isFalse);
    });

    test('single-flight loadOlder buffers concurrent events and replays cross-boundary item/moved', () async {
      final readOlderGate = Completer<Map<String, Object?>>();
      var readOlderCalls = 0;

      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) async {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 20,
                  'role': 'ASSISTANT',
                  'content': 'Newer',
                },
              ],
            );
          }
          if (method == 'thread/readOlder') {
            readOlderCalls++;
            expect(params['beforeItemId'], 20);
            return readOlderGate.future;
          }
          return const <String, Object?>{};
        },
      );

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Trigger two overlapping loadOlder calls; second must be rejected by single-flight guard.
      final first = store.loadOlder();
      final second = store.loadOlder();
      expect(await second, isFalse);
      expect(readOlderCalls, 1);

      // While readOlder is in flight, server sends a delta for older item 10 AND moves item 10 after item 20!
      transport.emitNotification('item/delta', <String, Object?>{
        'threadId': 't1',
        'itemId': 10,
        'delta': ' (updated)',
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 10,
        'beforeItemId': null,
      });

      readOlderGate.complete(<String, Object?>{
        'threadId': 't1',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          <String, Object?>{
            'type': 'message',
            'id': 5,
            'role': 'ASSISTANT',
            'content': 'Oldest',
          },
          <String, Object?>{
            'type': 'message',
            'id': 10,
            'role': 'ASSISTANT',
            'content': 'Older',
          },
        ],
      });

      expect(await first, isTrue);
      expect(store.state.hasOlderForActive, isFalse);
      // Cross-boundary move placed item 10 at end, and its buffered delta applied!
      expect(
        store.state.items.map((ConversationItem e) => e.id).toList(),
        [5, 20, 10],
      );
      expect(
        (store.state.items.last as MessageItem).content,
        'Older (updated)',
      );
      store.dispose();
    });

    test('parses preferences/androidUse, offers/Pair, trajectory QuestionCards, shownPage, and unknown sections safely', () {
      var state = BothyState.fromInitialize(
        InitializeResult.fromJson(
          sampleInitializeResult(
            activeThreadId: 't1',
            sections: <Map<String, Object?>>[
              <String, Object?>{
                'type': 'preferences',
                'preferences': <String, Object?>{
                  'androidUse': <String, Object?>{
                    'enabled': true,
                    'state': 'CONNECTED',
                  },
                  'basicTools': <Map<String, Object?>>[
                    <String, Object?>{
                      'name': 'web_search',
                      'description': 'Search web',
                      'enabled': true,
                    },
                  ],
                },
              },
              <String, Object?>{
                'type': 'offers',
                'offers': <String, Object?>{
                  't1': <String, Object?>{
                    'sessionId': 't1',
                    'turnId': 'turn-1',
                    'options': <Map<String, Object?>>[
                      <String, Object?>{'label': 'Coffee'},
                    ],
                    'cards': <Map<String, Object?>>[
                      <String, Object?>{
                        'title': 'Shanghai Weather',
                        'value': '24°C',
                        'fields': <Map<String, Object?>>[
                          <String, Object?>{'first': 'Humidity', 'second': '60%'},
                        ],
                        'items': <Map<String, Object?>>[
                          <String, Object?>{
                            'title': 'Tomorrow',
                            'fields': <Map<String, Object?>>[
                              <String, Object?>{'first': 'Wind', 'second': '3級'},
                            ],
                          },
                        ],
                      },
                    ],
                  },
                },
              },
              <String, Object?>{
                'type': 'trajectory',
                'trajectory': <String, Object?>{
                  'sessionId': 't1',
                  'revision': 3,
                  'runGroups': <Map<String, Object?>>[
                    <String, Object?>{
                      'sessionId': 't1',
                      'runId': 'run-old',
                      'startedAtEpochMillis': 1000,
                      'records': <Map<String, Object?>>[
                        <String, Object?>{
                          'id': 'rec-old',
                          'sessionId': 't1',
                          'runId': 'run-old',
                          'sequence': 1,
                          'rich': <String, Object?>{
                            'question': <String, Object?>{
                              'questionId': 'q-old',
                              'kind': 'QUESTION',
                              'text': 'Old question',
                              'options': <String>['A'],
                              'state': 'PENDING',
                            },
                          },
                        },
                      ],
                    },
                    <String, Object?>{
                      'sessionId': 't1',
                      'runId': 'run-latest',
                      'startedAtEpochMillis': 2000,
                      'records': <Map<String, Object?>>[
                        <String, Object?>{
                          'id': 'rec-1',
                          'sessionId': 't1',
                          'runId': 'run-latest',
                          'sequence': 1,
                          'rich': <String, Object?>{
                            'question': <String, Object?>{
                              'questionId': 'q-1',
                              'kind': 'QUESTION',
                              'text': 'Which size?',
                              'options': <String>['Tall', 'Grande'],
                              'state': 'PENDING',
                            },
                          },
                        },
                      ],
                    },
                  ],
                },
              },
              <String, Object?>{
                'type': 'futureExperimentalSection',
                'payload': 123,
              },
            ],
          ),
        ),
      );

      expect(state.preferences.androidUse.enabled, isTrue);
      expect(state.preferences.androidUse.state, AndroidUseState.connected);
      expect(state.preferences.basicTools.single.name, 'web_search');

      final offer = state.activeOffer!;
      expect(offer.cards.single.title, 'Shanghai Weather');
      expect(offer.cards.single.fields.single.first, 'Humidity');
      expect(offer.cards.single.fields.single.second, '60%');
      expect(offer.cards.single.items.single.fields.single.first, 'Wind');

      // Idle latest run question is LATE-answerable; older run question is hidden.
      final qCards = state.questionCards;
      expect(qCards, hasLength(1));
      expect(qCards.single.question.id, 'q-1');
      expect(qCards.single.mode, QuestionAnswerMode.late);

      // ToolCallItem.shownPage() enforces strict regex.
      const validTool = ToolCallItem(
        id: 1,
        toolName: 'mcp__pages__show_html',
        status: ToolCallStatus.done,
        startedAt: 1,
        resultJson: '{"page":"drawn-pages/s1/brief_1.html","title":"Trip"}',
      );
      expect(validTool.shownPage()?.reference, 'drawn-pages/s1/brief_1.html');
      const traversalTool = ToolCallItem(
        id: 2,
        toolName: 'show_html',
        status: ToolCallStatus.done,
        startedAt: 1,
        resultJson: '{"page":"drawn-pages/../etc/passwd.html","title":"Bad"}',
      );
      expect(traversalTool.shownPage(), isNull);

      // Interaction requested + resolved.
      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'interaction/requested',
          params: <String, Object?>{
            'request': <String, Object?>{
              'interactionId': 'int-1',
              'threadId': 't1',
              'mode': 'form',
              'message': 'Enter city',
              'fields': <Map<String, Object?>>[
                <String, Object?>{
                  'name': 'city',
                  'kind': 'string',
                  'required': true,
                },
              ],
            },
          },
        ),
      );
      expect(state.pendingInteractions, hasLength(1));
      state = state.applyNotification(
        const JsonRpcNotification(
          method: 'interaction/resolved',
          params: <String, Object?>{
            'interactionId': 'int-1',
            'threadId': 't1',
            'decision': 'accept',
          },
        ),
      );
      expect(state.pendingInteractions, isEmpty);
    });

    test('disconnect NEVER auto-approves waiting reverse-RPC approvals', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult();
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final replyFuture = transport.sendReverseRequest(
        id: 'rev-99',
        method: 'approval/request',
        params: <String, Object?>{
          'threadId': 'thread-1',
          'itemId': 5,
          'pendingId': 'pend-99',
          'mode': 'ASK_EVERY_TIME',
          'toolName': 'send_money',
          'alwaysAsk': true,
        },
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovals, hasLength(1));

      // Dismiss modal: still pending, no reply sent!
      store.dismissApprovalModal('pend-99');
      expect(store.state.pendingApprovals, hasLength(1));
      expect(store.state.nextApprovalModal, isNull);

      // Server resolves elsewhere -> client must reply error (-32001), NEVER approve!
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'pend-99',
        'status': 'DENIED',
      });
      final reply = await replyFuture;
      expect(reply['id'], 'rev-99');
      expect(reply['result'], isNull);
      expect((reply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovals, isEmpty);

      store.dispose();
    });
  });
}
