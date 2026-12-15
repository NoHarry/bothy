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
  String threadId = 't1',
  bool hasOlder = false,
}) =>
    <String, Object?>{'threadId': threadId, 'hasOlder': hasOlder, 'items': items};

/// Registers Codex Round 7 store regressions for `R7-M03`, `R7-M04`, `R7-M05`, and `R7-M06`.
void registerHardeningStoreR7ProvenanceTests() {
  group('R7-M03 — Independent Confirmation & Tool Provenance (Store)', () {
    test('historicalToolBeforeLiveConfirmationCannotOverwriteObservedArguments', () async {
      for (final nameOnlyReverse in <bool>[false, true]) {
        final label = nameOnlyReverse ? 'name-only-rev' : 'tx-only';
        final pendingId = 'p-r7-m03-histtool-$label';
        final respondCalls = <Map<String, Object?>>[];
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: false,
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"/live"}',
                  ),
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/select') {
              // Latest page contains ONLY live confirmation item 3 (hasOlder: true).
              return _page(<Map<String, Object?>>[
                approvalItemJson(id: 3, pendingId: pendingId),
              ], hasOlder: true);
            }
            if (method == 'thread/readOlder') {
              // Older page returns complete prefix (hasOlder: false) with a
              // historical tool row whose arguments conflict with live evidence!
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/old"}',
                ),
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
        if (nameOnlyReverse) {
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

        // Re-selecting t1 loads only page 2 with live confirmation 3 (hasOlder: true).
        expect(await store.selectThread('t1'), isTrue, reason: label);
        expect(store.state.isHistoricalItem('t1', 3), isFalse, reason: label);
        expect(store.state.hasOlderForActive, isTrue, reason: label);
        // Load older page brings historical tool 1 before live confirmation 3,
        // with hasOlder == false (prefixComplete == true!).
        expect(await store.loadOlder(), isTrue, reason: label);
        expect(store.state.isHistoricalItem('t1', 3), isFalse, reason: label);
        expect(store.state.isHistoricalItem('t1', 1), isTrue, reason: label);
        expect(store.state.hasOlderForActive, isFalse, reason: label);

        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.ambiguous, isTrue, reason: label);
        expect(ev?.observedToolFromLive, isTrue, reason: label);
        expect(ev?.observedArguments, '{"path":"/live"}', reason: label);

        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending?.contextAmbiguous, isTrue, reason: label);
        expect(pending?.hasEssentialContext, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        // Positive control: a fresh matching LIVE tool update removes tool 1
        // from historicalItemIds and clears the conflict cleanly!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: '{"path":"/live"}',
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(store.state.isHistoricalItem('t1', 1), isFalse, reason: label);

        final recovered = store.state.pendingApprovalById(pendingId);
        expect(recovered?.contextAmbiguous, isFalse, reason: label);
        expect(recovered?.argumentsJson, '{"path":"/live"}', reason: label);
        expect(recovered?.hasEssentialContext, isTrue, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isTrue, reason: label);
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
        } else {
          expect(respondCalls.single['decision'], 'approve', reason: label);
        }
        store.dispose();
      }
    });

    test('confirmationOnlyRefreshCannotClearHistoricalToolConflict', () async {
      for (final nameOnlyReverse in <bool>[false, true]) {
        final label = nameOnlyReverse ? 'name-only-rev' : 'tx-only';
        final pendingId = 'p-r7-m03-confonly-$label';
        final respondCalls = <Map<String, Object?>>[];
        var readCount = 0;
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: false,
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"/live"}',
                  ),
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/read') {
              readCount++;
              if (readCount == 1) {
                return _page(<Map<String, Object?>>[
                  _msgItem(100, 'Newer page only'),
                ], hasOlder: true);
              }
              // Second refresh returns ONLY confirmation 3 (preserving historical tool 1).
              return _page(<Map<String, Object?>>[
                approvalItemJson(id: 3, pendingId: pendingId),
              ], hasOlder: true);
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/old"}',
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
        if (nameOnlyReverse) {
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

        // Push off-window, then load historical page with conflicting tool 1.
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(await store.loadOlder(), isTrue, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.contextAmbiguous, isTrue, reason: label);

        // 1. Confirmation-only live item/updated MUST NOT clear conflict or promote tool 1!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': approvalItemJson(id: 3, pendingId: pendingId),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(store.state.isHistoricalItem('t1', 3), isFalse, reason: label);
        expect(store.state.isHistoricalItem('t1', 1), isTrue, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.ambiguous, isTrue, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, '{"path":"/live"}', reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.contextAmbiguous, isTrue, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);

        // 2. Confirmation-only refreshActiveThread preserving historical tool 1 MUST stay blocked!
        expect(await store.refreshActiveThread(), isTrue, reason: label);
        expect(store.state.isHistoricalItem('t1', 1), isTrue, reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.contextAmbiguous, isTrue, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        // 3. Fresh live tool update confirms tool 1 and clears conflict!
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: '{"path":"/live"}',
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(store.state.pendingApprovalById(pendingId)?.contextAmbiguous, isFalse, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isTrue, reason: label);
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
        } else {
          expect(respondCalls.single['decision'], 'approve', reason: label);
        }
        store.dispose();
      }
    });

    test('focusRoundTripWithToolAndApprovalOnDifferentPagesPreservesLiveEvidence', () async {
      for (final nameOnlyReverse in <bool>[false, true]) {
        final label = nameOnlyReverse ? 'name-only-rev' : 'tx-only';
        final pendingId = 'p-r7-m03-focus-$label';
        final respondCalls = <Map<String, Object?>>[];
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> params) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: false,
                threads: <Map<String, Object?>>[
                  <String, Object?>{'sessionId': 't1', 'title': 'T1', 'updatedAtEpochMillis': 1},
                  <String, Object?>{'sessionId': 't2', 'title': 'T2', 'updatedAtEpochMillis': 2},
                ],
                items: <Map<String, Object?>>[
                  _userItem(0),
                  toolCallItemJson(
                    id: 1,
                    toolCallId: 'c1',
                    toolName: 'write_file',
                    argumentsJson: '{"path":"/live"}',
                  ),
                  approvalItemJson(id: 3, pendingId: pendingId),
                ],
              );
            }
            if (method == 'thread/select') {
              final target = params['threadId']?.toString() ?? '';
              if (target == 't2') {
                return _page(<Map<String, Object?>>[_msgItem(200, 'Thread 2')], threadId: 't2');
              }
              // Returning to t1 loads ONLY page 2 containing live approval item 3.
              return _page(<Map<String, Object?>>[
                approvalItemJson(id: 3, pendingId: pendingId),
              ], threadId: 't1', hasOlder: true);
            }
            if (method == 'thread/readOlder') {
              // Page 1 returns historical tool item 1 with conflicting arguments.
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/stale-page1"}',
                ),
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

        // Focus switch t1 -> t2 -> t1 (approval 3 on page 2, tool 1 on page 1).
        expect(await store.selectThread('t2'), isTrue, reason: label);
        expect(await store.selectThread('t1'), isTrue, reason: label);

        Future<Map<String, Object?>>? revFuture;
        if (nameOnlyReverse) {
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

        // Before paging: retained live evidence survives focus round-trip!
        expect(store.state.approvalEvidence[pendingId]?.observedToolFromLive, isTrue, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, '{"path":"/live"}', reason: label);

        // Load older page 1 with conflicting historical tool 1 -> latches ambiguity!
        expect(await store.loadOlder(), isTrue, reason: label);
        expect(store.state.isHistoricalItem('t1', 3), isFalse, reason: label);
        expect(store.state.isHistoricalItem('t1', 1), isTrue, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.ambiguous, isTrue, reason: label);
        expect(store.state.approvalEvidence[pendingId]?.observedArguments, '{"path":"/live"}', reason: label);
        expect(store.state.pendingApprovalById(pendingId)?.contextAmbiguous, isTrue, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isFalse, reason: label);
        expect(respondCalls, isEmpty, reason: label);
        expect(
          transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-$pendingId'),
          isEmpty,
          reason: label,
        );

        // Fresh live tool update confirms tool 1 and allows approval.
        transport.emitNotification('item/updated', <String, Object?>{
          'threadId': 't1',
          'item': toolCallItemJson(
            id: 1,
            toolCallId: 'c1',
            toolName: 'write_file',
            argumentsJson: '{"path":"/live"}',
          ),
        });
        await Future<void>.delayed(const Duration(milliseconds: 10));
        expect(store.state.pendingApprovalById(pendingId)?.hasEssentialContext, isTrue, reason: label);
        expect(await store.decideApproval(pendingId, ApprovalDecision.approve), isTrue, reason: label);
        if (revFuture != null) {
          expect(
            (await revFuture.timeout(const Duration(seconds: 1)))['result'],
            <String, Object?>{'decision': 'approve'},
            reason: label,
          );
        } else {
          expect(respondCalls.single['decision'], 'approve', reason: label);
        }
        store.dispose();
      }
    });
  });

  group('R7-M04 — Complete Live Refresh Recovers Invalidated Reverse Ambiguity (Store)', () {
    test('completeLiveRefreshRestoringOriginalCallClearsInvalidatedReverseAmbiguity', () async {
      var readStage = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r7-m04'),
              ],
            );
          }
          if (method == 'thread/read') {
            readStage++;
            if (readStage == 1) {
              // Partial refresh replacing c1 with conflicting c2 -> invalidates
              // reverse AND latches ambiguity!
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: 3,
                  toolCallId: 'c2',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"b"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r7-m04'),
              ], hasOlder: true);
            }
            if (readStage == 2) {
              // Partial live refresh (hasOlder: true, no turn boundary) restoring c1 -> MUST STAY BLOCKED!
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r7-m04'),
              ], hasOlder: true);
            }
            if (readStage == 3) {
              // Shift off-window so loadOlder can deliver historical c1.
              return _page(<Map<String, Object?>>[
                _msgItem(100, 'Newer window'),
              ], hasOlder: true);
            }
            if (readStage == 4) {
              // Complete live refresh restoring c1 WITHOUT arguments -> MUST STAY BLOCKED
              // (invalidated reverse args remain permanently excluded!).
              return _page(<Map<String, Object?>>[
                _userItem(0),
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'c1',
                  toolName: 'write_file',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r7-m04'),
              ]);
            }
            // Stage 5: Complete authoritative live refresh restoring c1 WITH valid
            // live arguments -> clears ambiguity & restores approval without a new reverse request!
            return _page(<Map<String, Object?>>[
              _userItem(0),
              toolCallItemJson(
                id: 1,
                toolCallId: 'c1',
                toolName: 'write_file',
                argumentsJson: '{"path":"a"}',
              ),
              approvalItemJson(id: 2, pendingId: 'p-r7-m04'),
            ]);
          }
          if (method == 'thread/readOlder') {
            return _page(<Map<String, Object?>>[
              _userItem(0),
              toolCallItemJson(
                id: 1,
                toolCallId: 'c1',
                toolName: 'write_file',
                argumentsJson: '{"path":"a"}',
              ),
              approvalItemJson(id: 2, pendingId: 'p-r7-m04'),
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-r7-m04',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r7-m04',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"a"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.approvalEvidence['p-r7-m04']?.reverseBoundToolCallId, 'c1');

      // Stage 1: Partial conflict invalidates reverse and latches ambiguity.
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.approvalEvidence['p-r7-m04']?.reverseContextInvalidated, isTrue);
      expect(store.state.approvalEvidence['p-r7-m04']?.ambiguous, isTrue);
      expect(store.state.pendingApprovalById('p-r7-m04')?.contextAmbiguous, isTrue);
      expect(await store.decideApproval('p-r7-m04', ApprovalDecision.approve), isFalse);

      // Stage 2: Partial live refresh restoring c1 MUST stay blocked!
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.pendingApprovalById('p-r7-m04')?.contextAmbiguous, isTrue);
      expect(await store.decideApproval('p-r7-m04', ApprovalDecision.approve), isFalse);

      // Stage 3 + loadOlder: Historical refresh restoring c1 MUST stay blocked!
      expect(await store.refreshActiveThread(), isTrue);
      expect(await store.loadOlder(), isTrue);
      expect(store.state.pendingApprovalById('p-r7-m04')?.contextAmbiguous, isTrue);
      expect(await store.decideApproval('p-r7-m04', ApprovalDecision.approve), isFalse);

      // Stage 4: Complete live refresh restoring c1 WITHOUT args MUST stay blocked
      // (invalidated reverse args permanently excluded!).
      expect(await store.refreshActiveThread(), isTrue);
      final noArgs = store.state.pendingApprovalById('p-r7-m04');
      expect(noArgs?.argumentsJson, isNull);
      expect(noArgs?.hasEssentialContext, isFalse);
      expect(await store.decideApproval('p-r7-m04', ApprovalDecision.approve), isFalse);
      expect(
        transport.sentMessages.where((Map<String, Object?> m) =>
            m['id'] == 'rev-r7-m04' || m['method'] == 'approval/respond'),
        isEmpty,
      );

      // Stage 5: Complete authoritative live refresh restoring c1 WITH live args
      // clears ambiguity and restores approval over existing reverse responder!
      expect(await store.refreshActiveThread(), isTrue);
      final recovered = store.state.pendingApprovalById('p-r7-m04');
      expect(recovered, isNotNull);
      expect(recovered!.contextAmbiguous, isFalse);
      expect(recovered.toolCallId, 'c1');
      expect(recovered.toolName, 'write_file');
      expect(recovered.argumentsJson, '{"path":"a"}');
      expect(recovered.hasEssentialContext, isTrue);
      expect(store.state.approvalEvidence['p-r7-m04']?.reverseContextInvalidated, isTrue);

      expect(await store.decideApproval('p-r7-m04', ApprovalDecision.approve), isTrue);
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });
  });

  group('R7-M05 — Historical Duplicate Metadata & Anchor Isolation (Store)', () {
    test('reverseOnlyApprovalDoesNotInheritDifferentHistoricalDomain', () async {
      for (final historyFirst in <bool>[true, false]) {
        final pendingId = 'p-r7-m05-dom-${historyFirst ? "hf" : "rf"}';
        final transport = FixtureTransport(
          onRequest: (String method, Map<String, Object?> _) {
            if (method == 'initialize') {
              return sampleInitializeResult(
                activeThreadId: 't1',
                hasOlder: true,
                items: <Map<String, Object?>>[_msgItem(50, 'Latest')],
              );
            }
            if (method == 'thread/readOlder') {
              return _page(<Map<String, Object?>>[
                toolCallItemJson(
                  id: 9,
                  toolCallId: 'hist-call',
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"/old"}',
                ),
                approvalItemJson(
                  id: 10,
                  pendingId: pendingId,
                  domain: 'filesystem',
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

        late Future<Map<String, Object?>> revFuture;
        if (historyFirst) {
          expect(await store.loadOlder(), isTrue);
          expect(store.state.approvalEvidence[pendingId]?.observedDomain, 'filesystem');
          revFuture = transport.sendReverseRequest(
            id: 'rev-$pendingId',
            method: 'approval/request',
            params: reverseApprovalParams(
              pendingId: pendingId,
              itemId: -3,
              domain: '',
              toolName: 'read_clipboard',
              argumentsJson: '{}',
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
              domain: '',
              toolName: 'read_clipboard',
              argumentsJson: '{}',
            ),
          );
          await Future<void>.delayed(const Duration(milliseconds: 10));
          expect(await store.loadOlder(), isTrue);
        }

        final ev = store.state.approvalEvidence[pendingId];
        expect(ev?.reverseItemId, -3);
        expect(ev?.observedDomain, isEmpty);
        expect(ev?.observedDescription, isNull);
        expect(ev?.observedRiskLevel, isNull);

        final pending = store.state.pendingApprovalById(pendingId);
        expect(pending, isNotNull);
        expect(pending!.itemId, -3);
        expect(pending.domain, isEmpty);
        expect(pending.toolName, 'read_clipboard');
        expect(pending.argumentsJson, '{}');
        expect(pending.hasEssentialContext, isTrue);

        // Historical duplicate row (id 10) MUST NOT be actionable for anchor -3!
        final histRow = store.state.items
            .whereType<ApprovalItem>()
            .singleWhere((ApprovalItem a) => a.id == 10);
        expect(store.state.isApprovalRowActionable(histRow), isFalse);

        expect(await store.decideApproval(pendingId, ApprovalDecision.deny), isTrue);
        expect(
          (await revFuture.timeout(const Duration(seconds: 1)))['result'],
          <String, Object?>{'decision': 'deny'},
        );
        store.dispose();
      }
    });
  });

  group('R7-M06 — Disconnect Clears Pagination Loading State (Store)', () {
    test('disconnectDuringOlderReadClearsLoadingIndicator', () async {
      final olderCompleter = Completer<Object?>();
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[_msgItem(20, 'Recent message')],
            );
          }
          if (method == 'thread/readOlder') {
            return olderCompleter.future;
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();
      expect(store.state.canLoadOlder, isTrue);
      expect(store.state.isLoadingOlderForActive, isFalse);

      // Start thread/readOlder and leave it in flight.
      final loadFuture = store.loadOlder();
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.isLoadingOlderForActive, isTrue);
      expect(store.state.loadingOlderThreads, contains('t1'));
      expect(store.state.canLoadOlder, isFalse);

      // Unsolicited transport disconnect while readOlder is still in flight!
      await transport.close();
      expect(await loadFuture, isFalse);

      // Loading state MUST be cleared immediately and pagination disabled while disconnected!
      expect(store.state.connected, isFalse);
      expect(store.state.loadingOlderThreads, isEmpty);
      expect(store.state.isLoadingOlderForActive, isFalse);
      expect(store.state.canLoadOlder, isFalse);
      store.dispose();
    });
  });
}
