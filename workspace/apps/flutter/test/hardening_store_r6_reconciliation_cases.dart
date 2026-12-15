import 'dart:async';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

Map<String, Object?> _msgItem(int id, String content) => <String, Object?>{
      'type': 'message',
      'id': id,
      'role': 'ASSISTANT',
      'content': content,
    };

Map<String, Object?> _userItem(int id, {String turnId = 'turn-1'}) =>
    <String, Object?>{
      'type': 'userMessage',
      'id': id,
      'turnId': turnId,
      'label': 'You',
      'preview': 'Write',
      'fullText': 'Write',
    };

Map<String, Object?> _page(
  List<Map<String, Object?>> items, {
  bool hasOlder = false,
}) =>
    <String, Object?>{'threadId': 't1', 'hasOlder': hasOlder, 'items': items};

/// Registers Codex Round 6 store regressions for `R6-M03`..`R6-M06`.
void registerHardeningStoreR6ReconciliationTests() {
  group('R6-M03 — Reverse-Only Confirmation Identity Isolation (Store)', () {
    test('reverseOnlyApprovalCannotBorrowDifferentHistoricalConfirmationArguments', () async {
      for (final historyFirst in <bool>[false, true]) {
        final pendingId = 'p-r6-m03-borrow-${historyFirst ? "hf" : "rf"}';
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> _) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[_msgItem(50, 'Latest message')],
              );
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: 9,
                  toolCallId: 'hist-call',
                  turnId: 'turn-0',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/old-historical.txt"}',
                ),
                approvalItemJson(id: 10, turnId: 'turn-0', pendingId: pendingId),
              ]);
            }
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        late Future<Map<String, Object?>> revFuture;
        if (historyFirst) {
          expect(await store.loadOlder(), isTrue);
          expect(store.state.isHistoricalItem('t1', 10), isTrue);
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: -3,
              toolName: 'write_file',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        } else {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: -3,
              toolName: 'write_file',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(await store.loadOlder(), isTrue);
          expect(store.state.isHistoricalItem('t1', 10), isTrue);
        }

        // Intermediate state: reverseItemId = -3 MUST NOT borrow row 10's args!
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.reverseItemId, -3);
        expect(ev?.anchorItemId, -3);
        expect(ev?.anchorIsLive, isFalse);
        expect(ev?.observedArguments, isNull);

        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending, isNotNull);
        expect(pending!.itemId, -3);
        expect(pending.toolName, 'write_file');
        expect(pending.argumentsJson, isNull);
        expect(pending.hasEssentialContext, isFalse);

        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
        );
        expect(
          transport.sentMessages.where((Map<String, Object?> m) =>
              m['id'] == 'rev-$pendingId' || m['method'] == 'approval/respond'),
          isEmpty,
        );

        // Deny still works over the reverse responder.
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
        );
        expect(
          (await revFuture.timeout(const Duration(seconds: 1)))['result'],
          <String, Object?>{'decision': 'deny'},
        );
        store.dispose();
      }
    });

    test('historicalFirstCannotOverrideIncomingReverseRequestItemId', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[_msgItem(50, 'Latest row')],
            );
          }
          if (method == 'thread/readOlder') {
            return _page(<Map<String, Object?>>[
              toolCallItemJson(
                id: 9,
                toolCallId: 'hist-call',
                turnId: 'turn-0',
                toolName: 'delete_file',
                argumentsJson: '{"path":"/old.txt"}',
              ),
              approvalItemJson(id: 10, turnId: 'turn-0', pendingId: 'p-r6-m03-hf'),
            ]);
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // History arrives first -> establishes non-live historical anchor 10.
      expect(await store.loadOlder(), isTrue);
      expect(store.state.isHistoricalItem('t1', 10), isTrue);
      expect(store.state.approvalEvidence['p-r6-m03-hf']?.anchorItemId, 10);
      expect(store.state.approvalEvidence['p-r6-m03-hf']?.anchorIsLive, isFalse);

      // Incoming reverse-only request arrives with explicit itemId -3!
      unawaited(
        transport.sendReverseRequest(
          id: 'rev-r6-m03-hf',
          method: 'approval/request',
          params: reverseApprovalParams(
            pendingId: 'p-r6-m03-hf',
            itemId: -3,
            toolName: 'delete_file',
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Historical row 10 MUST NOT keep anchorItemId = 10 or supply its args!
      final ev = store.state.approvalEvidence['p-r6-m03-hf'];
      expect(ev?.reverseItemId, -3);
      expect(ev?.anchorItemId, -3);
      expect(ev?.anchorIsLive, isFalse);
      expect(ev?.observedArguments, isNull);
      final intermediate = store.state.pendingApprovalById('p-r6-m03-hf');
      expect(intermediate?.itemId, -3);
      expect(intermediate?.argumentsJson, isNull);
      expect(intermediate?.hasEssentialContext, isFalse);

      // Removing -3 suspends despite historical row 10 remaining in transcript!
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -3,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, contains('p-r6-m03-hf'));
      expect(store.state.pendingApprovalById('p-r6-m03-hf'), isNull);
      store.dispose();
    });

    test('removingReverseOnlyAnchorAfterHistoricalDuplicateSuspendsAndBumpsRevision', () async {
      for (final historyFirst in <bool>[false, true]) {
        final pendingId = 'p-r6-m03-rem-${historyFirst ? "hf" : "rf"}';
        final readGate = Completer<Map<String, Object?>>();
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> _) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[_msgItem(50, 'Latest row')],
              );
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: 9,
                  toolCallId: 'hist-call',
                  turnId: 'turn-0',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/old.txt"}',
                ),
                approvalItemJson(id: 10, turnId: 'turn-0', pendingId: pendingId),
              ]);
            }
            if (method == 'thread/read') return readGate.future;
            return const <String, Object?>{};
          },
        );
        final store = BothyStore(
          transportFactory: () async => transport,
          deviceBridge: FakeDeviceBridge(),
        );
        await store.connect();

        if (historyFirst) {
          expect(await store.loadOlder(), isTrue);
          unawaited(
            transport.sendReverseRequest(
              id: 'rev-1-$pendingId',
              method: 'approval/request',
              params: reverseApprovalParams(
                pendingId: pendingId,
                itemId: -3,
                toolName: 'write_file',
                argumentsJson: '{"path":"/live.txt"}',
              ),
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        } else {
          unawaited(
            transport.sendReverseRequest(
              id: 'rev-1-$pendingId',
              method: 'approval/request',
              params: reverseApprovalParams(
                pendingId: pendingId,
                itemId: -3,
                toolName: 'write_file',
                argumentsJson: '{"path":"/live.txt"}',
              ),
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(await store.loadOlder(), isTrue);
        }

        // Verify intermediate state BEFORE removal!
        expect(store.state.isHistoricalItem('t1', 10), isTrue);
        expect(store.state.approvalEvidence[pendingId]?.reverseItemId, -3);
        expect(store.state.pendingApprovalById(pendingId)?.itemId, -3);
        expect(store.state.suspendedApprovalIds, isNot(contains(pendingId)));

        // Start in-flight thread/read, then emit item/removed(-3)!
        final revBefore = store.approvalRevision;
        final inFlightRead = store.refreshActiveThread();
        await Future<void>.delayed(const Duration(milliseconds: 5));

        transport.emitNotification('item/removed', <String, Object?>{
          'threadId': 't1',
          'itemId': -3,
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));

        expect(store.approvalRevision, greaterThan(revBefore));
        expect(store.state.suspendedApprovalIds, contains(pendingId));
        expect(store.state.pendingApprovalById(pendingId), isNull);

        // Stale snapshot returning -3 PENDING MUST NOT unsuspend!
        readGate.complete(<String, Object?>{
          'threadId': 't1',
          'hasOlder': false,
          'items': <Map<String, Object?>>[
            approvalItemJson(id: -3, pendingId: pendingId, status: 'PENDING'),
          ],
        });
        expect(await inFlightRead, isTrue);
        expect(store.state.suspendedApprovalIds, contains(pendingId));
        expect(store.state.pendingApprovalById(pendingId), isNull);

        // Another reverse RPC alone MUST NOT unsuspend!
        unawaited(
          transport.sendReverseRequest(
            id: 'rev-2-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: -3,
              toolName: 'write_file',
              argumentsJson: '{"path":"/live.txt"}',
            ),
          ),
        );
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(store.state.suspendedApprovalIds, contains(pendingId));
        expect(store.state.pendingApprovalById(pendingId), isNull);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
        );
        store.dispose();
      }
    });
  });

  group('R6-M04 — Same-ID Historical Hydration Reconciles Against Live Evidence (Store)', () {
    test('sameIdHistoricalHydrationCannotOverwriteLiveApprovalArguments', () async {
      for (final reverseBacked in <bool>[false, true]) {
        final pendingId = 'p-r6-m04-args-${reverseBacked ? "rev" : "tx"}';
        final respondCalls = <Map<String, Object?>>[];
        var readCount = 0;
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
                    argumentsJson: '{"path":"/live","id":9223372036854775808}',
                  ),
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readCount++;
              if (readCount == 1) {
                return _page(<Map<String, Object?>>[_msgItem(100, 'Latest window')], hasOlder: true);
              }
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: 2,
                  toolCallId: 'call-live',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/live","id":9223372036854775808}',
                ),
                approvalItemJson(id: 3, pendingId: pendingId),
              ]);
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                _userItem(1),
                toolCallItemJson(
                  id: 2,
                  toolCallId: 'call-live',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/old","id":9223372036854775809}',
                ),
                approvalItemJson(id: 3, pendingId: pendingId),
              ]);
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

        Future<Map<String, Object?>>? revFuture;
        if (reverseBacked) {
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: 3,
              toolName: 'write_file',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
        }

        expect(store.state.approvalEvidence[pendingId]?.observedToolFromLive, isTrue);

        // Scroll item 3 off-window, then re-hydrate same ID 3 via thread/readOlder
        // with a complete historical prefix carrying conflicting arguments!
        expect(await store.refreshActiveThread(), isTrue);
        expect(await store.loadOlder(), isTrue);
        expect(store.state.isHistoricalItem('t1', 3), isTrue);

        // Live evidence MUST NOT be overwritten; ambiguity MUST latch!
        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.ambiguous, isTrue);
        expect(ev?.observedToolFromLive, isTrue);
        expect(ev?.observedArguments, '{"path":"/live","id":9223372036854775808}');

        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending?.contextAmbiguous, isTrue);
        expect(pending?.hasEssentialContext, isFalse);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
        );
        expect(respondCalls, isEmpty);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
        );

        // Fresh live snapshot resolves ambiguity and re-enables Approve!
        expect(await store.refreshActiveThread(), isTrue);
        expect(store.state.isHistoricalItem('t1', 3), isFalse);
        final resolved = store.state.pendingApprovalById(pendingId);
        expect(resolved?.contextAmbiguous, isFalse);
        expect(resolved?.hasEssentialContext, isTrue);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isTrue,
        );
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
          );
        } else {
          expect(respondCalls.single['decision'], 'approve');
        }
        store.dispose();
      }
    });

    test('sameIdHistoricalHydrationCannotChangeObservedToolIdentity', () async {
      final variants = <(String label, String histCallId, String histTool)>[
        ('diff-tool', 'call-live', 'delete_file'),
        ('diff-callid', 'call-old', 'write_file'),
        ('ws-callid', 'call-live ', 'write_file'),
      ];
      for (final (label, histCallId, histTool) in variants) {
        final pendingId = 'p-r6-m04-id-$label';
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
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              return _page(<Map<String, Object?>>[_msgItem(100, 'Latest window')], hasOlder: true);
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                _userItem(1),
                toolCallItemJson(
                  id: 2,
                  toolCallId: histCallId,
                  toolName: histTool,
                  argumentsJson: '{"path":"/live"}',
                ),
                approvalItemJson(id: 3, pendingId: pendingId),
              ]);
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

        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(await store.loadOlder(), isTrue, reason: label);

        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.ambiguous, isTrue, reason: label);
        expect(ev?.observedToolCallId, 'call-live', reason: label);
        expect(ev?.observedToolName, 'write_file', reason: label);
        expect(ev?.observedToolFromLive, isTrue, reason: label);

        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending?.contextAmbiguous, isTrue, reason: label);
        expect(pending?.hasEssentialContext, isFalse, reason: label);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.approve),
          isFalse,
          reason: label,
        );
        expect(respondCalls, isEmpty, reason: label);
        expect(
          await store.decideApproval(pendingId, ApprovalDecision.deny),
          isTrue,
          reason: label,
        );
        expect(respondCalls.single['decision'], 'deny', reason: label);
        store.dispose();
      }
    });

    test('compatibleSameIdHistoricalHydrationPreservesApprovalContext', () async {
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
                  argumentsJson: '{"a":1,"path":"/live"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-r6-m04-compat'),
              ],
            );
          }
          if (method == 'thread/read') {
            return _page(<Map<String, Object?>>[_msgItem(100, 'Latest window')], hasOlder: true);
          }
          if (method == 'thread/readOlder') {
            return _page(<Map<String, Object?>>[
              _userItem(1),
              toolCallItemJson(
                id: 2,
                toolCallId: 'call-live',
                toolName: 'write_file',
                // Semantically identical lossless JSON with reordered keys & 1.0 == 1.
                argumentsJson: '{ "path" : "/live", "a" : 1.0 }',
              ),
              approvalItemJson(id: 3, pendingId: 'p-r6-m04-compat'),
            ]);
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

      final ev = store.state.approvalEvidence['p-r6-m04-compat'];
      expect(ev?.ambiguous, isFalse);
      expect(ev?.observedToolFromLive, isTrue);

      final pending = store.state.pendingApprovalById('p-r6-m04-compat');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isFalse);
      expect(pending.toolCallId, 'call-live');
      expect(pending.toolName, 'write_file');
      expect(pending.hasEssentialContext, isTrue);
      expect(
        await store.decideApproval('p-r6-m04-compat', ApprovalDecision.approve),
        isTrue,
      );
      expect(respondCalls.single['decision'], 'approve');
      store.dispose();
    });
  });

  group('R6-M05 & R6-M06 — Disconnect Evidence & Canonical Terminal Precedence (Store)', () {
    test('unsolicitedDisconnectHidesApprovalReviewControls', () async {
      var generation = 0;
      late FixtureTransport t1;
      late FixtureTransport t2;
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
                      pendingId: 'p-gen-$generation',
                    ),
                  ],
                );
              }
              if (method == 'approval/respond') respondCalls.add(params);
              return const <String, Object?>{};
            },
          );
          if (generation == 1) {
            t1 = t;
          } else {
            t2 = t;
          }
          return t;
        },
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      expect(store.state.connected, isTrue);
      expect(store.state.pendingApprovals, hasLength(1));

      // Unsolicited transport close -> transcript retained, ALL actionable approvals hidden!
      await t1.close();
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.connected, isFalse);
      expect(store.state.items, isNotEmpty);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.pendingApprovalById('p-gen-1'), isNull);
      expect(store.state.nextApprovalModal, isNull);
      expect(
        await store.decideApproval('p-gen-1', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);

      // Genuine reconnect positive control: generation 2 accepts fresh approval!
      await store.connect();
      expect(store.state.connected, isTrue);
      expect(store.connectionGeneration, 2);
      final gen2 = store.state.pendingApprovalById('p-gen-2');
      expect(gen2, isNotNull);
      expect(gen2!.hasEssentialContext, isTrue);
      expect(
        await store.decideApproval('p-gen-2', ApprovalDecision.approve),
        isTrue,
      );
      expect(respondCalls.single['pendingId'], 'p-gen-2');
      expect(respondCalls.single['decision'], 'approve');
      expect(t2.isClosed, isFalse);
      store.dispose();
    });

    test('disconnectCannotReopenAbsenceInferredTerminalApproval', () async {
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
                        toolCallId: 'call-fresh',
                        toolName: 'write_file',
                        argumentsJson: '{"path":"/fresh"}',
                      ),
                    approvalItemJson(
                      id: 10,
                      pendingId: 'p-r6-abs',
                      status: 'PENDING',
                    ),
                  ],
                );
              }
              if (method == 'thread/read') {
                return _page(<Map<String, Object?>>[_msgItem(50, 'Done')]);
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
      expect(store.state.approvalEvidence['p-r6-abs']?.terminal, isTrue);
      expect(store.state.approvalEvidence['p-r6-abs']?.terminalStatus, isNull);

      // Stale PENDING row arrives in visible transcript.
      t1.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 10, pendingId: 'p-r6-abs', status: 'PENDING'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Unsolicited disconnect MUST preserve terminal evidence for retained transcript!
      await t1.close();
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.connected, isFalse);
      expect(store.state.approvalEvidence['p-r6-abs']?.terminal, isTrue);
      expect(store.state.approvalEvidence['p-r6-abs']?.terminalStatus, isNull);
      expect(store.state.isApprovalTerminal('p-r6-abs'), isTrue);
      expect(store.state.pendingApprovals, isEmpty);

      // Reconnect on generation 2 resets evidence and accepts fresh authoritative approval!
      await store.connect();
      expect(store.state.connected, isTrue);
      expect(store.state.isApprovalTerminal('p-r6-abs'), isFalse);
      expect(store.state.pendingApprovalById('p-r6-abs')?.hasEssentialContext, isTrue);
      store.dispose();
    });

    test('disconnectCannotResurrectSuspendedHistoricalApproval', () async {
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
                          approvalItemJson(id: -3, pendingId: 'p-r6-susp'),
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
                          approvalItemJson(id: 2, pendingId: 'p-r6-susp'),
                        ],
                );
              }
              if (method == 'thread/readOlder') {
                return <String, Object?>{
                  'threadId': 't1',
                  'hasOlder': false,
                  'items': <Map<String, Object?>>[
                    approvalItemJson(id: 10, pendingId: 'p-r6-susp', status: 'PENDING'),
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
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, contains('p-r6-susp'));
      expect(store.state.isHistoricalItem('t1', 10), isTrue);

      // Unsolicited disconnect preserves suspended evidence & historicalItemIds!
      await t1.close();
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.connected, isFalse);
      expect(store.state.isApprovalSuspended('p-r6-susp'), isTrue);
      expect(store.state.isHistoricalItem('t1', 10), isTrue);
      expect(store.state.pendingApprovals, isEmpty);

      // Reconnect on generation 2 resets prior generation evidence cleanly.
      await store.connect();
      expect(store.state.connected, isTrue);
      expect(store.state.isApprovalSuspended('p-r6-susp'), isFalse);
      expect(store.state.pendingApprovalById('p-r6-susp')?.hasEssentialContext, isTrue);
      store.dispose();
    });

    test('historicalConflictingTerminalCannotOverrideExplicitApprovalResolution', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[_msgItem(50, 'Latest message')],
            );
          }
          if (method == 'thread/readOlder') {
            return _page(<Map<String, Object?>>[
              approvalItemJson(
                id: 10,
                pendingId: 'p-r6-m06-term',
                domain: 'files',
                status: 'APPROVED',
              ),
            ]);
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Explicit authoritative resolution records EXPIRED first.
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-r6-m06-term',
        'status': 'EXPIRED',
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(
        store.state.approvalEvidence['p-r6-m06-term']?.terminalStatus,
        ConfirmationStatus.expired,
      );

      // Older page returns conflicting APPROVED -> MUST immediately normalize to EXPIRED!
      expect(await store.loadOlder(), isTrue);
      expect(
        store.state.approvalEvidence['p-r6-m06-term']?.terminalStatus,
        ConfirmationStatus.expired,
      );
      expect(
        store.state.items.whereType<ApprovalItem>().single.status,
        ConfirmationStatus.expired,
      );

      // Subsequent stale PENDING update MUST keep canonical EXPIRED!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-r6-m06-term',
          domain: 'files',
          status: 'PENDING',
        ),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(
        store.state.approvalEvidence['p-r6-m06-term']?.terminalStatus,
        ConfirmationStatus.expired,
      );
      expect(
        store.state.items.whereType<ApprovalItem>().single.status,
        ConfirmationStatus.expired,
      );
      expect(store.state.pendingApprovalById('p-r6-m06-term'), isNull);
      store.dispose();
    });
  });
}
