import 'dart:async';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

List<Map<String, Object?>> _r5TwoThreads() => <Map<String, Object?>>[
      <String, Object?>{
        'sessionId': 't1',
        'title': 'Thread 1',
        'updatedAtEpochMillis': 1000,
      },
      <String, Object?>{
        'sessionId': 't2',
        'title': 'Thread 2',
        'updatedAtEpochMillis': 2000,
      },
    ];

/// Registers Codex Round 5 live-anchor & historical-provenance regressions (`R5-M02`).
void registerHardeningStoreR5AnchorTests() {
  group('R5-M02 — Historical Confirmation Cannot Replace Live Anchor (Store)', () {
    test('historicalPendingBeforeRemovalCannotReplaceLiveApprovalAnchor', () async {
      for (final reverseBacked in <bool>[false, true]) {
        for (final historyFirst in <bool>[true, false]) {
          final pendingId =
              'p-r5-hist-${reverseBacked ? "rev" : "tx"}-${historyFirst ? "hf" : "rf"}';
          final respondCalls = <Map<String, Object?>>[];
          final transport = FixtureTransport(
            onRequest: (String method, Map<String, Object?> params) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  hasOlder: true,
                  items: <Map<String, Object?>>[
                    toolCallItemJson(
                      id: -2,
                      toolCallId: 'live-call',
                      toolName: 'delete_file',
                      argumentsJson: '{"path":"/live.txt"}',
                    ),
                    approvalItemJson(id: -3, pendingId: pendingId),
                    <String, Object?>{
                      'type': 'message',
                      'id': 50,
                      'role': 'ASSISTANT',
                      'content': 'Recent row',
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
                      turnId: 'turn-0',
                      toolName: 'read_file',
                      argumentsJson: '{"path":"/old.txt"}',
                    ),
                    approvalItemJson(
                      id: 10,
                      turnId: 'turn-0',
                      pendingId: pendingId,
                      status: 'PENDING',
                    ),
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

          if (reverseBacked) {
            unawaited(
              transport.sendReverseRequest(
                id: 'rev-$pendingId',
                method: 'approval/request',
                params: reverseApprovalParams(
                  pendingId: pendingId,
                  itemId: -3,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"/live.txt"}',
                ),
              ),
            );
            await Future<void>.delayed(const Duration(milliseconds: 10));
          }

          expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
          expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);

          if (historyFirst) {
            expect(await store.loadOlder(), isTrue);

            // Assert INTERMEDIATE state BEFORE removal: live anchor -3 stays authoritative!
            expect(store.state.isHistoricalItem('t1', 10), isTrue);
            expect(store.state.isHistoricalItem('t1', -3), isFalse);
            expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
            expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);
            final intermediate = store.state.pendingApprovalById(pendingId);
            expect(intermediate, isNotNull);
            expect(intermediate!.itemId, -3);
            expect(intermediate.toolName, 'delete_file');
            expect(intermediate.argumentsJson, '{"path":"/live.txt"}');
            expect(intermediate.contextAmbiguous, isFalse);

            // Removing live anchor -3 MUST suspend despite historical PENDING row 10!
            transport.emitNotification('item/removed', <String, Object?>{
              'threadId': 't1',
              'itemId': -3,
            });
            await Future<void>.delayed(const Duration(milliseconds: 10));
          } else {
            // Removal-first permutation: remove -3 first, then load historical row 10!
            transport.emitNotification('item/removed', <String, Object?>{
              'threadId': 't1',
              'itemId': -3,
            });
            await Future<void>.delayed(const Duration(milliseconds: 10));
            expect(store.state.suspendedApprovalIds, contains(pendingId));
            expect(store.state.pendingApprovalById(pendingId), isNull);

            expect(await store.loadOlder(), isTrue);
            expect(store.state.isHistoricalItem('t1', 10), isTrue);
            expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
            expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);
          }

          expect(store.state.suspendedApprovalIds, contains(pendingId));
          expect(store.state.pendingApprovalById(pendingId), isNull);
          expect(store.state.nextApprovalModal, isNull);
          expect(
            await store.decideApproval(pendingId, ApprovalDecision.approve),
            isFalse,
          );
          expect(
            await store.decideApproval(pendingId, ApprovalDecision.deny),
            isFalse,
          );
          expect(respondCalls, isEmpty);
          expect(
            transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
            isEmpty,
          );
          store.dispose();
        }
      }
    });

    test('historicalDuplicateCannotClearAmbiguousLiveApprovalAfterFocusRoundTrip', () async {
      for (final reverseBacked in <bool>[false, true]) {
        for (final liveOffWindow in <bool>[false, true]) {
          final pendingId =
              'p-r5-amb-${reverseBacked ? "rev" : "tx"}-${liveOffWindow ? "off" : "on"}';
          final respondCalls = <Map<String, Object?>>[];
          final transport = FixtureTransport(
            onRequest: (String method, Map<String, Object?> params) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  threads: _r5TwoThreads(),
                  hasOlder: false,
                  items: <Map<String, Object?>>[
                    toolCallItemJson(
                      id: 1,
                      toolCallId: 'c1',
                      toolName: 'write_file',
                      argumentsJson: '{"path":"a.txt"}',
                    ),
                    toolCallItemJson(
                      id: 2,
                      toolCallId: 'c2',
                      toolName: 'delete_file',
                      argumentsJson: '{"path":"b.txt"}',
                    ),
                    approvalItemJson(id: -3, pendingId: pendingId),
                  ],
                );
              }
              if (method == 'thread/readOlder') {
                return <String, Object?>{
                  'threadId': 't1',
                  'hasOlder': false,
                  'items': <Map<String, Object?>>[
                    <String, Object?>{
                      'type': 'userMessage',
                      'id': 8,
                      'turnId': 'old-turn',
                      'label': 'You',
                      'preview': 'Old turn',
                      'fullText': 'Old turn',
                    },
                    toolCallItemJson(
                      id: 9,
                      toolCallId: 'c-old',
                      turnId: 'old-turn',
                      toolName: 'delete_file',
                      argumentsJson: '{"path":"b.txt"}',
                    ),
                    approvalItemJson(
                      id: 10,
                      turnId: 'old-turn',
                      pendingId: pendingId,
                      status: 'PENDING',
                    ),
                    if (!liveOffWindow)
                      toolCallItemJson(
                        id: 1,
                        toolCallId: 'c1',
                        turnId: 'turn-1',
                        toolName: 'write_file',
                        argumentsJson: '{"path":"a.txt"}',
                      ),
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

          if (reverseBacked) {
            unawaited(
              transport.sendReverseRequest(
                id: 'rev-amb-1-$pendingId',
                method: 'approval/request',
                params: reverseApprovalParams(
                  pendingId: pendingId,
                  itemId: -3,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"b.txt"}',
                ),
              ),
            );
            await Future<void>.delayed(const Duration(milliseconds: 10));
          }
          expect(store.state.pendingApprovalById(pendingId)?.contextAmbiguous, isTrue);
          expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
          expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);

          // Focus switch away to t2.
          transport.emitNotification('thread/list/changed', <String, Object?>{
            'threads': _r5TwoThreads(),
            'activeThreadId': 't2',
          });
          transport.emitNotification('thread/selected', <String, Object?>{
            'threadId': 't2',
            'hasOlder': false,
            'items': const <Object?>[],
          });
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(store.state.approvalEvidence[pendingId]?.ambiguous, isTrue);

          // Focus switch back to t1 with partial snapshot (hasOlder == true).
          transport.emitNotification('thread/list/changed', <String, Object?>{
            'threads': _r5TwoThreads(),
            'activeThreadId': 't1',
          });
          transport.emitNotification('thread/selected', <String, Object?>{
            'threadId': 't1',
            'hasOlder': true,
            'items': liveOffWindow
                ? <Map<String, Object?>>[
                    <String, Object?>{
                      'type': 'message',
                      'id': 50,
                      'role': 'ASSISTANT',
                      'content': 'Newer window only',
                    },
                  ]
                : <Map<String, Object?>>[
                    toolCallItemJson(
                      id: 2,
                      toolCallId: 'c2',
                      toolName: 'delete_file',
                      argumentsJson: '{"path":"b.txt"}',
                    ),
                    approvalItemJson(id: -3, pendingId: pendingId),
                  ],
          });
          await Future<void>.delayed(const Duration(milliseconds: 10));

          Future<Map<String, Object?>>? rev2;
          if (reverseBacked) {
            rev2 = transport.sendReverseRequest(
              id: 'rev-amb-2-$pendingId',
              method: 'approval/request',
              params: reverseApprovalParams(
                pendingId: pendingId,
                itemId: -3,
                toolName: 'delete_file',
                argumentsJson: '{"path":"b.txt"}',
              ),
            );
            await Future<void>.delayed(const Duration(milliseconds: 10));
          }

          // Load older page introducing historical duplicate row 10 with clean prefix!
          expect(await store.loadOlder(), isTrue);
          expect(store.state.isHistoricalItem('t1', 10), isTrue);
          expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
          expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);
          expect(store.state.approvalEvidence[pendingId]?.ambiguous, isTrue);

          if (!liveOffWindow || reverseBacked) {
            final pending = store.state.pendingApprovalById(pendingId);
            expect(pending, isNotNull);
            expect(pending!.itemId, -3);
            expect(pending.contextAmbiguous, isTrue);
            expect(pending.hasEssentialContext, isFalse);

            expect(
              await store.decideApproval(pendingId, ApprovalDecision.approve),
              isFalse,
            );
            expect(respondCalls, isEmpty);

            expect(
              await store.decideApproval(pendingId, ApprovalDecision.deny),
              isTrue,
            );
            if (rev2 != null) {
              expect(
                (await rev2.timeout(const Duration(seconds: 1)))['result'],
                <String, Object?>{'decision': 'deny'},
              );
            } else {
              expect(respondCalls.single['decision'], 'deny');
            }
          } else {
            // Transcript-only off-window live anchor after focus round-trip:
            // historical duplicate 10 MUST NOT resurrect or clear ambiguity!
            expect(store.state.pendingApprovalById(pendingId), isNull);
            expect(
              await store.decideApproval(pendingId, ApprovalDecision.approve),
              isFalse,
            );
          }
          store.dispose();
        }
      }
    });

    test('offWindowRemovalAfterHistoricalDuplicateStillAdvancesApprovalRevision', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final pendingId = 'p-r5-offrev-${reverseBacked ? "rev" : "tx"}';
        final readGate = Completer<Map<String, Object?>>();
        var readCount = 0;
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> _) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: -2,
                    toolCallId: 'live-c',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a.txt"}',
                  ),
                  approvalItemJson(id: -3, pendingId: pendingId),
                  <String, Object?>{
                    'type': 'message',
                    'id': 50,
                    'role': 'ASSISTANT',
                    'content': 'Recent row',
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
                    pendingId: pendingId,
                    status: 'PENDING',
                  ),
                ],
              };
            }
            if (method == 'thread/read') {
              readCount++;
              if (readCount == 1) {
                return <String, Object?>{
                  'threadId': 't1',
                  'hasOlder': true,
                  'items': <Map<String, Object?>>[
                    <String, Object?>{
                      'type': 'message',
                      'id': 100,
                      'role': 'ASSISTANT',
                      'content': 'Newer page only',
                    },
                  ],
                };
              }
              return readGate.future;
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        if (reverseBacked) {
          unawaited(
            transport.sendReverseRequest(
              id: 'rev-$pendingId',
              method: 'approval/request',
              params: reverseApprovalParams(
                pendingId: pendingId,
                itemId: -3,
                toolName: 'write_file',
                argumentsJson: '{"path":"a.txt"}',
              ),
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        // Load historical duplicate 10 BEFORE scrolling live anchor -3 off-window.
        expect(await store.loadOlder(), isTrue);
        expect(store.state.isHistoricalItem('t1', 10), isTrue);
        expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
        expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);

        // Scroll live anchor -3 off-window via non-overlapping refresh.
        expect(await store.refreshActiveThread(), isTrue);
        expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[100]));
        expect(store.state.approvalEvidence[pendingId]?.anchorItemId, -3);
        expect(store.state.pendingApprovalById(pendingId), isNotNull);

        // Start in-flight refresh, then remove off-window live anchor -3!
        final revBefore = store.approvalRevision;
        final inFlight = store.refreshActiveThread();
        await Future<void>.delayed(const Duration(milliseconds: 5));

        transport.emitNotification('item/removed', <String, Object?>{
          'threadId': 't1',
          'itemId': -3,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, greaterThan(revBefore));
        expect(store.state.suspendedApprovalIds, contains(pendingId));
        expect(store.state.pendingApprovalById(pendingId), isNull);

        // Stale snapshot returning -3 as PENDING MUST NOT unsuspend!
        readGate.complete(<String, Object?>{
          'threadId': 't1',
          'hasOlder': false,
          'items': <Map<String, Object?>>[
            approvalItemJson(id: -3, pendingId: pendingId, status: 'PENDING'),
          ],
        });
        expect(await inFlight, isTrue);
        expect(store.state.suspendedApprovalIds, contains(pendingId));
        expect(store.state.pendingApprovalById(pendingId), isNull);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
        );
        store.dispose();
      }
    });

    test('historicalPendingCannotKeepRemovedDurableReplacementActionable', () async {
      for (final reverseBacked in <bool>[false, true]) {
        for (final historyFirst in <bool>[true, false]) {
          final pendingId =
              'p-r5-dur-${reverseBacked ? "rev" : "tx"}-${historyFirst ? "hf" : "rf"}';
          final respondCalls = <Map<String, Object?>>[];
          final transport = FixtureTransport(
            onRequest: (String method, Map<String, Object?> params) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  hasOlder: true,
                  items: <Map<String, Object?>>[
                    toolCallItemJson(
                      id: -2,
                      toolCallId: 'dur-call',
                      toolName: 'write_file',
                      argumentsJson: '{"path":"live.txt"}',
                    ),
                    approvalItemJson(id: -3, pendingId: pendingId),
                    <String, Object?>{
                      'type': 'message',
                      'id': 50,
                      'role': 'ASSISTANT',
                      'content': 'Recent row',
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
                      pendingId: pendingId,
                      status: 'PENDING',
                    ),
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

          if (reverseBacked) {
            unawaited(
              transport.sendReverseRequest(
                id: 'rev-$pendingId',
                method: 'approval/request',
                params: reverseApprovalParams(
                  pendingId: pendingId,
                  itemId: -3,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"live.txt"}',
                ),
              ),
            );
            await Future<void>.delayed(const Duration(milliseconds: 10));
          }

          // Genuine live durable replacement 20 arrives and supersedes -3!
          transport.emitNotification('item/started', <String, Object?>{
            'threadId': 't1',
            'item': approvalItemJson(id: 20, pendingId: pendingId),
          });
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(store.state.approvalEvidence[pendingId]?.anchorItemId, 20);
          expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);

          // Removing old ephemeral -3 keeps durable live anchor 20 actionable!
          transport.emitNotification('item/removed', <String, Object?>{
            'threadId': 't1',
            'itemId': -3,
          });
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(store.state.suspendedApprovalIds, isNot(contains(pendingId)));
          expect(store.state.pendingApprovalById(pendingId)?.itemId, 20);

          if (historyFirst) {
            expect(await store.loadOlder(), isTrue);

            // Assert INTERMEDIATE state BEFORE removing durable anchor 20!
            expect(store.state.isHistoricalItem('t1', 10), isTrue);
            expect(store.state.isHistoricalItem('t1', 20), isFalse);
            expect(store.state.approvalEvidence[pendingId]?.anchorItemId, 20);
            expect(store.state.approvalEvidence[pendingId]?.anchorIsLive, isTrue);
            expect(store.state.pendingApprovalById(pendingId)?.itemId, 20);

            // Remove durable replacement 20 -> historical PENDING row 10 MUST NOT keep it live!
            transport.emitNotification('item/removed', <String, Object?>{
              'threadId': 't1',
              'itemId': 20,
            });
            await Future<void>.delayed(const Duration(milliseconds: 10));
          } else {
            transport.emitNotification('item/removed', <String, Object?>{
              'threadId': 't1',
              'itemId': 20,
            });
            await Future<void>.delayed(const Duration(milliseconds: 10));
            expect(store.state.suspendedApprovalIds, contains(pendingId));

            expect(await store.loadOlder(), isTrue);
            expect(store.state.isHistoricalItem('t1', 10), isTrue);
            expect(store.state.approvalEvidence[pendingId]?.anchorItemId, 20);
          }

          expect(store.state.suspendedApprovalIds, contains(pendingId));
          expect(store.state.pendingApprovalById(pendingId), isNull);
          expect(store.state.nextApprovalModal, isNull);
          expect(
            await store.decideApproval(pendingId, ApprovalDecision.approve),
            isFalse,
          );
          expect(
            await store.decideApproval(pendingId, ApprovalDecision.deny),
            isFalse,
          );
          expect(respondCalls, isEmpty);
          expect(
            transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
            isEmpty,
          );
          store.dispose();
        }
      }
    });
  });
}
