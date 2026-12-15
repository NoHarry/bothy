import 'dart:async';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

List<Map<String, Object?>> _twoThreads() => <Map<String, Object?>>[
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

/// Registers Codex Round 4 approval-context & removal regressions (`R4-M01`..`R4-M03`).
void registerHardeningStoreR4ApprovalTests() {
  group('R4-M01 — Late Reverse RPC Reconciles Retained ApprovalEvidence (Store)', () {
    test('lateReverseToolConflictCannotOverrideRetainedTranscriptApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"/important.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-tool-conflict'),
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
                  'content': 'Newer page only',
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

      expect(store.state.pendingApprovalById('p-tool-conflict')?.toolName, 'delete_file');
      expect(store.state.approvalEvidence['p-tool-conflict']?.observedToolName, 'delete_file');

      // Non-overlapping refresh scrolls anchor row 2 outside state.items.
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[100]));

      // Late reverse RPC arrives with CONFLICTING toolName while anchor is off-window.
      final revFuture = transport.sendReverseRequest(
        id: 'rev-tool-conflict',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-tool-conflict',
          itemId: 2,
          toolName: 'read_file',
          argumentsJson: '{"path":"/important.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-tool-conflict');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);
      expect(store.state.ambiguousApprovalIds, contains('p-tool-conflict'));
      expect(
        store.state.approvalEvidence['p-tool-conflict']?.observedToolName,
        'delete_file',
      );

      // Approve MUST fail and transmit ZERO approval result frames!
      expect(
        await store.decideApproval('p-tool-conflict', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-tool-conflict'),
        isEmpty,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      // Deny MUST remain available and settle cleanly!
      expect(
        await store.decideApproval('p-tool-conflict', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('lateReverseArgumentConflictCannotOverrideRetainedTranscriptApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/etc/hosts","mode":"overwrite"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-arg-conflict'),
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
                  'content': 'Newer page only',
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

      // Late reverse RPC matches toolName but contradicts arguments semantically!
      final revFuture = transport.sendReverseRequest(
        id: 'rev-arg-conflict',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-arg-conflict',
          itemId: 2,
          toolName: 'write_file',
          argumentsJson: '{"path":"/tmp/harmless.txt","mode":"append"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-arg-conflict');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);
      expect(store.state.ambiguousApprovalIds, contains('p-arg-conflict'));

      expect(
        await store.decideApproval('p-arg-conflict', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-arg-conflict'),
        isEmpty,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      expect(
        await store.decideApproval('p-arg-conflict', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('compatibleLateReversePreservesRetainedEssentialContext', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/notes.md","append":true}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-compat', domain: 'files'),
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
                  'content': 'Newer page only',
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

      // Compatible late reverse RPC omitting arguments and domain merges from retained evidence!
      final revFuture = transport.sendReverseRequest(
        id: 'rev-compat',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-compat',
          itemId: 2,
          domain: '',
          toolName: 'write_file',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-compat');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isFalse);
      expect(pending.hasEssentialContext, isTrue);
      expect(pending.toolName, 'write_file');
      expect(pending.argumentsJson, '{"path":"/notes.md","append":true}');
      expect(pending.domain, 'files');

      expect(
        await store.decideApproval('p-compat', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });
  });

  group('R4-M02 — Focus Round-Trip Retains ApprovalEvidence Ambiguity (Store)', () {
    test('focusRoundTripCannotClearTranscriptOnlyApprovalAmbiguity', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              threads: _twoThreads(),
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a.txt"}',
                ),
                toolCallItemJson(
                  id: 2,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"b.txt"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-tx-focus'),
              ],
            );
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

      expect(store.state.pendingApprovalById('p-tx-focus')?.contextAmbiguous, isTrue);
      expect(store.state.ambiguousApprovalIds, contains('p-tx-focus'));

      // Real focus switch away: thread/list/changed -> thread/selected(t2).
      transport.emitNotification('thread/list/changed', <String, Object?>{
        'threads': _twoThreads(),
        'activeThreadId': 't2',
      });
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 't2',
        'hasOlder': false,
        'items': const <Object?>[],
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.activeThreadId, 't2');
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.approvalEvidence['p-tx-focus']?.ambiguous, isTrue);

      // Real focus switch back to t1 with a PARTIAL snapshot (hasOlder == true)
      // hiding the earlier ToolCall(1) so only ToolCall(2) is visible!
      transport.emitNotification('thread/list/changed', <String, Object?>{
        'threads': _twoThreads(),
        'activeThreadId': 't1',
      });
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 't1',
        'hasOlder': true,
        'items': <Map<String, Object?>>[
          toolCallItemJson(
            id: 2,
            toolName: 'delete_file',
            argumentsJson: '{"path":"b.txt"}',
          ),
          approvalItemJson(id: 3, pendingId: 'p-tx-focus'),
        ],
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final returned = store.state.pendingApprovalById('p-tx-focus');
      expect(returned, isNotNull);
      expect(returned!.contextAmbiguous, isTrue);
      expect(returned.hasEssentialContext, isFalse);
      expect(
        await store.decideApproval('p-tx-focus', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);

      expect(
        await store.decideApproval('p-tx-focus', ApprovalDecision.deny),
        isTrue,
      );
      expect(respondCalls, hasLength(1));
      expect(respondCalls.single['decision'], 'deny');
      store.dispose();
    });

    test('focusRoundTripCannotClearReverseApprovalAmbiguity', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) => method == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                threads: _twoThreads(),
                hasOlder: false,
                items: <Map<String, Object?>>[
                  toolCallItemJson(
                    id: 1,
                    toolName: 'write_file',
                    argumentsJson: '{"path":"a.txt"}',
                  ),
                  toolCallItemJson(
                    id: 2,
                    toolName: 'delete_file',
                    argumentsJson: '{"path":"b.txt"}',
                  ),
                  approvalItemJson(id: 3, pendingId: 'p-rev-focus'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final rev1 = transport.sendReverseRequest(
        id: 'rev-focus-1',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-rev-focus',
          itemId: 3,
          toolName: 'delete_file',
          argumentsJson: '{"path":"b.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-rev-focus')?.contextAmbiguous, isTrue);

      // Focus switch away to t2 retires rev-1 with -32001 while keeping evidence.
      transport.emitNotification('thread/list/changed', <String, Object?>{
        'threads': _twoThreads(),
        'activeThreadId': 't2',
      });
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 't2',
        'hasOlder': false,
        'items': const <Object?>[],
      });
      expect(
        ((await rev1.timeout(const Duration(seconds: 1)))['error']
            as Map<String, Object?>)['code'],
        -32001,
      );
      expect(store.state.approvalEvidence['p-rev-focus']?.ambiguous, isTrue);

      // Focus switch back to t1 with partial snapshot (hasOlder == true) + new reverse RPC!
      transport.emitNotification('thread/list/changed', <String, Object?>{
        'threads': _twoThreads(),
        'activeThreadId': 't1',
      });
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 't1',
        'hasOlder': true,
        'items': <Map<String, Object?>>[
          toolCallItemJson(
            id: 2,
            toolName: 'delete_file',
            argumentsJson: '{"path":"b.txt"}',
          ),
          approvalItemJson(id: 3, pendingId: 'p-rev-focus'),
        ],
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final rev2 = transport.sendReverseRequest(
        id: 'rev-focus-2',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-rev-focus',
          itemId: 3,
          toolName: 'delete_file',
          argumentsJson: '{"path":"b.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final returned = store.state.pendingApprovalById('p-rev-focus');
      expect(returned, isNotNull);
      expect(returned!.contextAmbiguous, isTrue);
      expect(returned.hasEssentialContext, isFalse);
      expect(
        await store.decideApproval('p-rev-focus', ApprovalDecision.approve),
        isFalse,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      expect(
        await store.decideApproval('p-rev-focus', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await rev2.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('completeTurnPrefixAfterFocusRoundTripMayResolveAmbiguity', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              threads: _twoThreads(),
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a.txt"}',
                ),
                toolCallItemJson(
                  id: 2,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"b.txt"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-resolve-focus'),
              ],
            );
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

      expect(store.state.pendingApprovalById('p-resolve-focus')?.contextAmbiguous, isTrue);

      // Focus round-trip away to t2.
      transport.emitNotification('thread/list/changed', <String, Object?>{
        'threads': _twoThreads(),
        'activeThreadId': 't2',
      });
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 't2',
        'hasOlder': false,
        'items': const <Object?>[],
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Return to t1 with a COMPLETE, unambiguous turn prefix (UserMessage turn start
      // + ToolCall(1) DONE + single active ToolCall(2) RUNNING)!
      transport.emitNotification('thread/list/changed', <String, Object?>{
        'threads': _twoThreads(),
        'activeThreadId': 't1',
      });
      transport.emitNotification('thread/selected', <String, Object?>{
        'threadId': 't1',
        'hasOlder': true,
        'items': <Map<String, Object?>>[
          <String, Object?>{
            'type': 'userMessage',
            'id': 0,
            'turnId': 'turn-1',
            'label': 'You',
            'preview': 'Run tool',
            'fullText': 'Run tool',
          },
          toolCallItemJson(
            id: 1,
            toolName: 'write_file',
            argumentsJson: '{"path":"a.txt"}',
            status: 'DONE',
            finishedAt: 1005,
          ),
          toolCallItemJson(
            id: 2,
            toolName: 'delete_file',
            argumentsJson: '{"path":"b.txt"}',
            status: 'RUNNING',
          ),
          approvalItemJson(id: 3, pendingId: 'p-resolve-focus'),
        ],
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final resolved = store.state.pendingApprovalById('p-resolve-focus');
      expect(resolved, isNotNull);
      expect(resolved!.contextAmbiguous, isFalse);
      expect(resolved.hasEssentialContext, isTrue);
      expect(resolved.toolName, 'delete_file');
      expect(store.state.ambiguousApprovalIds, isNot(contains('p-resolve-focus')));

      expect(
        await store.decideApproval('p-resolve-focus', ApprovalDecision.approve),
        isTrue,
      );
      expect(respondCalls, hasLength(1));
      expect(respondCalls.single['decision'], 'approve');
      store.dispose();
    });
  });

  group('R4-M03 — Off-Window Removal Reconciliation & Durable Anchor Safety (Store)', () {
    test('offWindowRemovedReverseApprovalCannotRemainActionable', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-off-rev'),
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
                  'content': 'Newer page only',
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

      unawaited(
        transport.sendReverseRequest(
          id: 'rev-off-rem',
          method: 'approval/request',
          params: reverseApprovalParams(
            pendingId: 'p-off-rev',
            itemId: 2,
            toolName: 'write_file',
            argumentsJson: '{"path":"a.txt"}',
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[100]));
      expect(store.state.pendingApprovalById('p-off-rev'), isNotNull);
      expect(store.state.approvalEvidence['p-off-rev']?.anchorItemId, 2);

      // Remove off-window row 2 -> MUST suspend reverse approval immediately!
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(store.state.suspendedApprovalIds, contains('p-off-rev'));
      expect(store.state.pendingApprovalById('p-off-rev'), isNull);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.nextApprovalModal, isNull);
      expect(
        await store.decideApproval('p-off-rev', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        await store.decideApproval('p-off-rev', ApprovalDecision.deny),
        isFalse,
      );
      store.dispose();
    });

    test('offWindowRemovalAdvancesApprovalRevision', () async {
      final readGate = Completer<Map<String, Object?>>();
      var readCount = 0;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(id: 2, pendingId: 'p-off-rev-bump'),
              ],
            );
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
                    'content': 'Newer page',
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

      unawaited(
        transport.sendReverseRequest(
          id: 'rev-off-bump',
          method: 'approval/request',
          params: reverseApprovalParams(
            pendingId: 'p-off-rev-bump',
            itemId: 2,
            toolName: 'write_file',
            argumentsJson: '{"path":"a.txt"}',
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(await store.refreshActiveThread(), isTrue);

      // Start a second refresh while row 2 is off-window, then remove row 2 mid-flight!
      final revBefore = store.approvalRevision;
      final inFlightRefresh = store.refreshActiveThread();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.approvalRevision, greaterThan(revBefore));
      expect(store.state.suspendedApprovalIds, contains('p-off-rev-bump'));

      // Stale snapshot returning row 2 as PENDING MUST NOT unsuspend because approvalRevision moved!
      readGate.complete(<String, Object?>{
        'threadId': 't1',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          approvalItemJson(id: 2, pendingId: 'p-off-rev-bump'),
        ],
      });
      expect(await inFlightRefresh, isTrue);
      expect(store.state.suspendedApprovalIds, contains('p-off-rev-bump'));
      expect(store.state.pendingApprovalById('p-off-rev-bump'), isNull);
      store.dispose();
    });

    test('oldEphemeralRemovalCannotSuspendNewDurableAnchor', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(id: -3, pendingId: 'p-dur-on'),
                approvalItemJson(id: -4, pendingId: 'p-dur-off'),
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
                  'id': 200,
                  'role': 'ASSISTANT',
                  'content': 'Newer page',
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

      final revOn = transport.sendReverseRequest(
        id: 'rev-dur-on',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-dur-on',
          itemId: -3,
          toolName: 'write_file',
          argumentsJson: '{"path":"1.txt"}',
        ),
      );
      final revOff = transport.sendReverseRequest(
        id: 'rev-dur-off',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-dur-off',
          itemId: -4,
          toolName: 'write_file',
          argumentsJson: '{"path":"2.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Durable replacements +10 and +11 arrive BEFORE old ephemeral rows -3 / -4 are removed!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 10, pendingId: 'p-dur-on'),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 11, pendingId: 'p-dur-off'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.approvalEvidence['p-dur-on']?.anchorItemId, 10);
      expect(store.state.approvalEvidence['p-dur-off']?.anchorItemId, 11);

      // On-window removal of old -3 MUST NOT suspend p-dur-on!
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -3,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, isNot(contains('p-dur-on')));
      expect(store.state.pendingApprovalById('p-dur-on')?.itemId, 10);

      // Scroll +11 off-window via paged refresh, THEN remove old ephemeral -4!
      expect(await store.refreshActiveThread(), isTrue);
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -4,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, isNot(contains('p-dur-off')));
      expect(store.state.pendingApprovalById('p-dur-off'), isNotNull);

      expect(await store.decideApproval('p-dur-on', ApprovalDecision.approve), isTrue);
      expect(await store.decideApproval('p-dur-off', ApprovalDecision.approve), isTrue);
      expect((await revOn)['result'], <String, Object?>{'decision': 'approve'});
      expect((await revOff)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });
  });
}
