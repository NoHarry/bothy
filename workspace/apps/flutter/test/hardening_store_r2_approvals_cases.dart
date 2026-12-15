import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/protocol/rpc_peer.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/bothy_transport.dart';
import 'package:bothy_mobile/transport/platform_channel_transport.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

part 'hardening_store_r2_transport_paging_cases.dart';

/// Registers Round-2 store/transport hardening tests covering MOBILE-01..05 and R2-M01..04.
void registerHardeningStoreR2ApprovalTests() {
  group('MOBILE-01 & R2-M01 — Strict Approval Attribution (Store)', () {
    test('approvalNeverUsesToolCallFollowingItsTranscriptRow', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                approvalItemJson(id: 10, pendingId: 'p-before-call', createdAt: 1000),
                toolCallItemJson(id: 11, toolName: 'delete_file', argumentsJson: '{"path":"/etc/hosts"}', startedAt: 1001),
              ],
            );
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final pending = store.state.pendingApprovalById('p-before-call');
      expect(pending, isNotNull);
      expect(pending!.toolName, isEmpty);
      expect(pending.argumentsJson, isNull);
      expect(pending.hasEssentialContext, isFalse);

      expect(await store.decideApproval('p-before-call', ApprovalDecision.approve), isFalse);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond'), isEmpty);
      expect(await store.decideApproval('p-before-call', ApprovalDecision.deny), isTrue);
      expect(
        calls.where(((String, Map<String, Object?>) c) =>
            c.$1 == 'approval/respond' && c.$2['decision'] == 'deny'),
        hasLength(1),
      );

      // Incremental item/started + item/moved delivery: approval 21 starts after
      // tool 20, then item/moved puts 21 BEFORE 20 -> must never use following tool 20!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(id: 20, toolCallId: 'call-inc', turnId: 'turn-2', toolName: 'delete_file', argumentsJson: '{"path":"/etc/shadow"}', startedAt: 2000),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 21, turnId: 'turn-2', pendingId: 'p-moved-before-call', createdAt: 2001),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-moved-before-call')?.hasEssentialContext, isTrue);

      transport.emitNotification('item/moved', <String, Object?>{'threadId': 't1', 'itemId': 21, 'beforeItemId': 20});
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final movedPending = store.state.pendingApprovalById('p-moved-before-call');
      expect(movedPending, isNotNull);
      expect(movedPending!.toolName, isEmpty);
      expect(movedPending.argumentsJson, isNull);
      expect(movedPending.hasEssentialContext, isFalse);
      expect(await store.decideApproval('p-moved-before-call', ApprovalDecision.approve), isFalse);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond' && c.$2['pendingId'] == 'p-moved-before-call'), isEmpty);
      expect(await store.decideApproval('p-moved-before-call', ApprovalDecision.deny), isTrue);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond' && c.$2['pendingId'] == 'p-moved-before-call' && c.$2['decision'] == 'deny'), hasLength(1));
      store.dispose();
    });

    test('reverseApprovalNeverBorrowsArgumentsFromAnotherTool', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) => method == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 20, toolName: 'read_file', argumentsJson: '{"path":"safe.txt"}'),
                  approvalItemJson(id: 21, pendingId: 'p-mismatch'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final reverseReply = transport.sendReverseRequest(
        id: 'rev-mismatch',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-mismatch', itemId: 21, toolName: 'delete_file'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-mismatch');
      expect(pending, isNotNull);
      expect(pending!.toolName, 'delete_file');
      expect(pending.argumentsJson, isNull);
      expect(pending.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);

      expect(await store.decideApproval('p-mismatch', ApprovalDecision.approve), isFalse);
      expect(transport.pendingReverseWaiterCount, 1);
      expect(await store.decideApproval('p-mismatch', ApprovalDecision.deny), isTrue);
      expect((await reverseReply)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    test('ambiguousApprovalContextCannotBeApproved', () async {
      final calls = <(String, Map<String, Object?>)>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          return method == 'initialize'
              ? sampleInitializeResult(
                  activeThreadId: 't1',
                  items: <Map<String, Object?>>[
                    toolCallItemJson(id: 30, toolName: 'read_file', argumentsJson: '{"path":"a.txt"}'),
                    toolCallItemJson(id: 31, toolName: 'delete_file', argumentsJson: '{"path":"b.txt"}', startedAt: 1001),
                    approvalItemJson(id: 32, pendingId: 'p-ambig', createdAt: 1002),
                  ],
                )
              : const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final pending = store.state.pendingApprovalById('p-ambig');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);

      expect(await store.decideApproval('p-ambig', ApprovalDecision.approve), isFalse);
      expect(calls.where(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond'), isEmpty);
      expect(await store.decideApproval('p-ambig', ApprovalDecision.deny), isTrue);
      store.dispose();
    });

    test('completeReverseRpcCannotOverrideAmbiguousTranscript', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) => method == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 1, toolName: 'read_file', argumentsJson: '{"path":"a.txt"}'),
                  toolCallItemJson(id: 2, toolName: 'delete_file', argumentsJson: '{"path":"b.txt"}', startedAt: 1001),
                  approvalItemJson(id: 3, pendingId: 'p-complete-ambig', createdAt: 1002),
                  toolCallItemJson(id: 4, turnId: 'turn-2', toolName: 'delete_file', argumentsJson: '{"path":"/etc/passwd"}'),
                  approvalItemJson(id: 5, turnId: 'turn-2', pendingId: 'p-conflict-args'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      // Case A: 2 running tool calls before approval + complete reverse payload -> STILL ambiguous!
      final revAmbig = transport.sendReverseRequest(
        id: 'rev-complete-ambig',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-complete-ambig',
          itemId: 3,
          toolName: 'read_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      // Case B: conflicting non-empty arguments between reverse payload and anchored transcript call -> ambiguous!
      final revConflict = transport.sendReverseRequest(
        id: 'rev-conflict-args',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-conflict-args',
          itemId: 5,
          toolName: 'delete_file',
          argumentsJson: '{"path":"safe.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      for (final id in <String>['p-complete-ambig', 'p-conflict-args']) {
        final pending = store.state.pendingApprovalById(id);
        expect(pending, isNotNull);
        expect(pending!.contextAmbiguous, isTrue);
        expect(pending.hasEssentialContext, isFalse);
        expect(await store.decideApproval(id, ApprovalDecision.approve), isFalse);
      }
      expect(transport.pendingReverseWaiterCount, 2);

      // Deny stays available and settles both reverse waiters cleanly.
      expect(await store.decideApproval('p-complete-ambig', ApprovalDecision.deny), isTrue);
      expect(await store.decideApproval('p-conflict-args', ApprovalDecision.deny), isTrue);
      expect((await revAmbig)['result'], <String, Object?>{'decision': 'deny'});
      expect((await revConflict)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    test('nameOnlySensitiveReverseRequestCannotBeApproved', () async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final revMissing = transport.sendReverseRequest(
        id: 'rev-name-only',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-name-only', toolName: 'write_file'),
      );
      final revBlank = transport.sendReverseRequest(
        id: 'rev-blank-args',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-blank-args', toolName: 'write_file', argumentsJson: '   '),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      for (final id in <String>['p-name-only', 'p-blank-args']) {
        final pending = store.state.pendingApprovalById(id);
        expect(pending, isNotNull);
        expect(pending!.toolName, 'write_file');
        expect(pending.hasEssentialContext, isFalse);
        expect(await store.decideApproval(id, ApprovalDecision.approve), isFalse);
      }
      expect(await store.decideApproval('p-name-only', ApprovalDecision.deny), isTrue);
      expect(await store.decideApproval('p-blank-args', ApprovalDecision.deny), isTrue);
      expect((await revMissing)['result'], <String, Object?>{'decision': 'deny'});
      expect((await revBlank)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    test('matchingToolWithoutArgumentsStillRequiresEssentialContext', () async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 1, toolName: 'write_file'),
                  approvalItemJson(id: 2, pendingId: 'p-match-noargs'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      // Transcript-only matching tool call without arguments MUST NOT be approvable.
      expect(store.state.pendingApprovalById('p-match-noargs')?.hasEssentialContext, isFalse);
      expect(await store.decideApproval('p-match-noargs', ApprovalDecision.approve), isFalse);

      // Reverse RPC with matching toolName and blank arguments MUST STILL require arguments.
      final rev = transport.sendReverseRequest(
        id: 'rev-match-noargs',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-match-noargs', itemId: 2, toolName: 'write_file', argumentsJson: ''),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      final pending = store.state.pendingApprovalById('p-match-noargs');
      expect(pending!.contextAmbiguous, isFalse);
      expect(pending.hasEssentialContext, isFalse);
      expect(await store.decideApproval('p-match-noargs', ApprovalDecision.approve), isFalse);
      expect(await store.decideApproval('p-match-noargs', ApprovalDecision.deny), isTrue);
      expect((await rev)['result'], <String, Object?>{'decision': 'deny'});
      store.dispose();
    });

    test('explicitNoArgumentToolRemainsApprovable', () async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  toolCallItemJson(id: 1, toolName: 'get_battery', argumentsJson: '{}'),
                  approvalItemJson(id: 2, pendingId: 'p-zeroarg'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      expect(store.state.pendingApprovalById('p-zeroarg')?.hasEssentialContext, isTrue);
      final rev = transport.sendReverseRequest(
        id: 'rev-zeroarg',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-zeroarg', itemId: 2, toolName: 'get_battery', argumentsJson: '{}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-zeroarg')?.hasEssentialContext, isTrue);
      expect(await store.decideApproval('p-zeroarg', ApprovalDecision.approve), isTrue);
      expect((await rev)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });
  });

  group('MOBILE-02 & R2-M02 — Terminal Approvals & Freshness-Guarded Snapshots (Store)', () {
    test('expiredApprovalRejectsLateReverseRpc', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) =>
            method == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      transport.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-expired', 'status': 'EXPIRED'});
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final reply = await transport.sendReverseRequest(
        id: 'rev-late-exp',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-expired', itemId: 40, toolName: 'delete_file', argumentsJson: '{"path":"x"}'),
      );
      expect((reply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.reverseApprovals, isEmpty);
      expect(transport.pendingReverseWaiterCount, 0);
      store.dispose();
    });

    test('terminalTranscriptBeforeReverseRpcCannotReopenApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) => method == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  approvalItemJson(id: 41, pendingId: 'p-already-denied', status: 'DENIED'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final reply = await transport.sendReverseRequest(
        id: 'rev-late-denied',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-already-denied', itemId: 41, toolName: 'delete_file', argumentsJson: '{"path":"x"}'),
      );
      expect((reply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.reverseApprovals, isEmpty);
      store.dispose();
    });

    test('approvalResolvedWhileDifferentThreadIsActiveCannotRemainActionable', () async {
      var threadASnapshotStatus = 'PENDING';
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 'thread-A',
              items: <Map<String, Object?>>[
                toolCallItemJson(id: 1, turnId: 'turn-a', toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
                approvalItemJson(id: 2, turnId: 'turn-a', pendingId: 'p-thread-a'),
              ],
            );
          }
          if (method == 'thread/select' || method == 'thread/read') {
            final tid = params['threadId']?.toString() ?? '';
            if (tid == 'thread-B') {
              return <String, Object?>{'threadId': 'thread-B', 'hasOlder': false, 'items': const <Object?>[]};
            }
            return <String, Object?>{
              'threadId': 'thread-A',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(id: 2, turnId: 'turn-a', pendingId: 'p-thread-a', status: threadASnapshotStatus),
              ],
            };
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final reverseFuture = transport.sendReverseRequest(
        id: 'rev-a',
        method: 'approval/request',
        params: reverseApprovalParams(
          threadId: 'thread-A',
          itemId: 2,
          pendingId: 'p-thread-a',
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-thread-a'), isNotNull);

      threadASnapshotStatus = 'EXPIRED';
      expect(await store.selectThread('thread-B'), isTrue);
      expect(((await reverseFuture)['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.pendingApprovalById('p-thread-a'), isNull);
      expect(store.state.pendingApprovals, isEmpty);

      expect(await store.selectThread('thread-A'), isTrue);
      expect(store.state.pendingApprovalById('p-thread-a'), isNull);
      expect(store.state.terminalApprovalIds, contains('p-thread-a'));
      store.dispose();
    });

    test('respondingApprovalRecoversWhenResolutionNotificationIsAbsent', () async {
      var readThreadStatus = 'APPROVED';
      var readThreadCalls = 0;

      FixtureTransport buildTransport() => FixtureTransport(
            onRequest: (String method, Map<String, Object?> _) {
              if (method == 'initialize') {
                return sampleInitializeResult(
                  activeThreadId: 't1',
                  items: <Map<String, Object?>>[
                    toolCallItemJson(id: 1, toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
                    approvalItemJson(id: 2, pendingId: 'p-recover'),
                  ],
                );
              }
              if (method == 'thread/read') {
                readThreadCalls++;
                return <String, Object?>{
                  'threadId': 't1',
                  'hasOlder': false,
                  'items': <Map<String, Object?>>[
                    toolCallItemJson(id: 1, toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
                    approvalItemJson(id: 2, pendingId: 'p-recover', status: readThreadStatus),
                  ],
                };
              }
              return const <String, Object?>{};
            },
          );

      final store = BothyStore(
        transportFactory: () async => buildTransport(),
        deviceBridge: FakeDeviceBridge(),
        approvalResponseTimeout: const Duration(milliseconds: 40),
      );
      await store.connect();
      expect(await store.decideApproval('p-recover', ApprovalDecision.approve), isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 90));
      expect(readThreadCalls, 1);
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(store.state.pendingApprovalById('p-recover'), isNull);
      expect(store.state.terminalApprovalIds, contains('p-recover'));
      store.dispose();

      readThreadStatus = 'PENDING';
      readThreadCalls = 0;
      final store2 = BothyStore(
        transportFactory: () async => buildTransport(),
        deviceBridge: FakeDeviceBridge(),
        approvalResponseTimeout: const Duration(milliseconds: 40),
      );
      await store2.connect();
      expect(await store2.decideApproval('p-recover', ApprovalDecision.approve), isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 90));
      expect(readThreadCalls, 1);
      expect(store2.state.respondingApprovalIds, isEmpty);
      expect(store2.state.pendingApprovalById('p-recover'), isNotNull);
      expect(store2.lastActionError, isNotNull);
      store2.dispose();
    });

    test('delayedRefreshCannotTerminalizeNewLiveApproval', () async {
      final readGate = Completer<Map<String, Object?>>();
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult(activeThreadId: 't1');
          if (method == 'thread/read') return readGate.future;
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final refreshFuture = store.refreshActiveThread();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // New live approval (transcript row + reverse RPC) arrives WHILE refresh is in flight!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 10, pendingId: 'p-new-live'),
      });
      final revFuture = transport.sendReverseRequest(
        id: 'rev-new-live',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-new-live', itemId: 10, toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Old snapshot arrives WITHOUT p-new-live -> MUST NOT terminalize or send -32001!
      readGate.complete(const <String, Object?>{'threadId': 't1', 'hasOlder': false, 'items': <Object?>[]});
      expect(await refreshFuture, isTrue);

      expect(store.state.pendingApprovalById('p-new-live'), isNotNull);
      expect(store.state.terminalApprovalIds, isNot(contains('p-new-live')));
      expect(transport.pendingReverseWaiterCount, 1);
      expect(await store.decideApproval('p-new-live', ApprovalDecision.approve), isTrue);
      expect((await revFuture)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });

    test('reverseOnlyArrivalDuringRefreshSurvivesOldSnapshot', () async {
      final readGate = Completer<Map<String, Object?>>();
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') return sampleInitializeResult(activeThreadId: 't1');
          if (method == 'thread/read') return readGate.future;
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final refreshFuture = store.refreshActiveThread();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // ONLY reverse RPC arrives (transcript revision untouched; approvalRevision bumps!).
      final revFuture = transport.sendReverseRequest(
        id: 'rev-only-mid-refresh',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-rev-only', itemId: 12, toolName: 'write_file', argumentsJson: '{"path":"b.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      readGate.complete(const <String, Object?>{'threadId': 't1', 'hasOlder': false, 'items': <Object?>[]});
      expect(await refreshFuture, isTrue);

      expect(store.state.pendingApprovalById('p-rev-only'), isNotNull);
      expect(store.state.terminalApprovalIds, isNot(contains('p-rev-only')));
      expect(transport.pendingReverseWaiterCount, 1);
      expect(await store.decideApproval('p-rev-only', ApprovalDecision.approve), isTrue);
      expect((await revFuture)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });

    test('recoveryOfApprovalACannotDiscardNewApprovalB', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                toolCallItemJson(id: 1, toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
                approvalItemJson(id: 2, pendingId: 'p-A'),
              ],
            );
          }
          if (method == 'thread/read') {
            // Snapshot confirms A is terminal and does NOT contain B!
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(id: 2, pendingId: 'p-A', status: 'APPROVED'),
              ],
            };
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        approvalResponseTimeout: const Duration(milliseconds: 40),
      );
      await store.connect();

      // Submit approval A -> recovery timer armed for A.
      expect(await store.decideApproval('p-A', ApprovalDecision.approve), isTrue);

      // New approval B arrives BEFORE recovery timer runs!
      final revB = transport.sendReverseRequest(
        id: 'rev-B',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-B', itemId: 9, toolName: 'write_file', argumentsJson: '{"path":"b.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 90));

      // Targeted recovery resolved A, MUST NOT discard or reject B!
      expect(store.state.pendingApprovalById('p-A'), isNull);
      expect(store.state.terminalApprovalIds, contains('p-A'));
      expect(store.state.pendingApprovalById('p-B'), isNotNull);
      expect(store.state.terminalApprovalIds, isNot(contains('p-B')));
      expect(transport.pendingReverseWaiterCount, 1);

      expect(await store.decideApproval('p-B', ApprovalDecision.approve), isTrue);
      expect((await revB)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });

    test('pagedSnapshotAbsenceDoesNotResolveOlderPendingApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(id: 1, toolName: 'write_file', argumentsJson: '{"path":"old.txt"}'),
                approvalItemJson(id: 2, pendingId: 'p-older'),
                <String, Object?>{'type': 'message', 'id': 10, 'role': 'ASSISTANT', 'content': 'Later'},
              ],
            );
          }
          if (method == 'thread/read') {
            // Paged snapshot (hasOlder == true) omits older items 1 & 2!
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{'type': 'message', 'id': 10, 'role': 'ASSISTANT', 'content': 'Later'},
                <String, Object?>{'type': 'message', 'id': 11, 'role': 'ASSISTANT', 'content': 'Newest'},
              ],
            };
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final revOlder = transport.sendReverseRequest(
        id: 'rev-older',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-older', itemId: 2, toolName: 'write_file', argumentsJson: '{"path":"old.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.pendingApprovalById('p-older'), isNotNull);
      expect(store.state.terminalApprovalIds, isNot(contains('p-older')));
      expect(transport.pendingReverseWaiterCount, 1);

      expect(await store.decideApproval('p-older', ApprovalDecision.approve), isTrue);
      expect((await revOlder)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });
  });

  group('R2-M03 — Removed Confirmation Row & Ephemeral Replacement (Store)', () {
    test('removedApprovalRowCannotLeaveActionableReverseRequest', () async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  approvalItemJson(id: -3, pendingId: 'p-eph'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      unawaited(
        transport.sendReverseRequest(
          id: 'rev-eph',
          method: 'approval/request',
          params: reverseApprovalParams(pendingId: 'p-eph', itemId: -3, toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-eph'), isNotNull);

      // Ephemeral confirmation row removed -> reverse approval MUST NOT stay actionable, yet MUST NOT poison terminalApprovalIds!
      transport.emitNotification('item/removed', <String, Object?>{'threadId': 't1', 'itemId': -3});
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(store.state.pendingApprovalById('p-eph'), isNull);
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.nextApprovalModal, isNull);
      expect(await store.decideApproval('p-eph', ApprovalDecision.approve), isFalse);
      expect(store.state.terminalApprovalIds, isNot(contains('p-eph')));
      store.dispose();
    });

    test('ephemeralApprovalReplacementRetainsValidPendingIdentity', () async {
      final transport = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) => m == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  approvalItemJson(id: -3, pendingId: 'p-rep-after'),
                  approvalItemJson(id: -4, pendingId: 'p-rep-before'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final revAfter = transport.sendReverseRequest(
        id: 'rev-rep-after',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-rep-after', itemId: -3, toolName: 'write_file', argumentsJson: '{"path":"1.txt"}'),
      );
      final revBefore = transport.sendReverseRequest(
        id: 'rev-rep-before',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-rep-before', itemId: -4, toolName: 'write_file', argumentsJson: '{"path":"2.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Ordering 1: remove ephemeral -3 BEFORE durable 42 arrives.
      transport.emitNotification('item/removed', <String, Object?>{'threadId': 't1', 'itemId': -3});
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(store.state.pendingApprovalById('p-rep-after'), isNull);
      expect(store.state.terminalApprovalIds, isNot(contains('p-rep-after')));

      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 42, pendingId: 'p-rep-after'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      final restored = store.state.pendingApprovalById('p-rep-after');
      expect(restored, isNotNull);
      expect(restored!.itemId, 42);
      expect(restored.hasEssentialContext, isTrue);

      // Ordering 2: durable 43 arrives BEFORE ephemeral -4 is removed.
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 43, pendingId: 'p-rep-before'),
      });
      transport.emitNotification('item/removed', <String, Object?>{'threadId': 't1', 'itemId': -4});
      await Future<void>.delayed(const Duration(milliseconds: 5));
      final continuous = store.state.pendingApprovalById('p-rep-before');
      expect(continuous, isNotNull);
      expect(continuous!.itemId, 43);
      expect(continuous.hasEssentialContext, isTrue);

      expect(await store.decideApproval('p-rep-after', ApprovalDecision.approve), isTrue);
      expect(await store.decideApproval('p-rep-before', ApprovalDecision.approve), isTrue);
      expect((await revAfter)['result'], <String, Object?>{'decision': 'approve'});
      expect((await revBefore)['result'], <String, Object?>{'decision': 'approve'});
      store.dispose();
    });
  });

  group('MOBILE-03 & R2-M04 — Reverse Responder Single-Settlement & Recovery (Store)', () {
    test('failedReverseReplyAndFallbackLeaveNoOutstandingReverseWaiters', () async {
      final calls = <(String, Map<String, Object?>)>[];
      var failFirstReverseSend = true;
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          calls.add((method, params));
          return method == 'initialize'
              ? sampleInitializeResult(
                  activeThreadId: 't1',
                  items: <Map<String, Object?>>[approvalItemJson(id: 50, pendingId: 'pend-fail')],
                )
              : const <String, Object?>{};
        },
      );
      transport.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (failFirstReverseSend && decoded['id'] == 'rev-orphan-check') {
          failFirstReverseSend = false;
          throw const TransportException('Transient reverse send error');
        }
      };

      final store = BothyStore(transportFactory: () async => transport, deviceBridge: FakeDeviceBridge());
      await store.connect();

      final reverseFuture = transport.sendReverseRequest(
        id: 'rev-orphan-check',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'pend-fail', itemId: 50, toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(transport.pendingReverseWaiterCount, 1);

      expect(await store.decideApproval('pend-fail', ApprovalDecision.approve), isFalse);
      expect(store.state.respondingApprovalIds, isEmpty);
      expect(transport.pendingReverseWaiterCount, 1);

      expect(await store.decideApproval('pend-fail', ApprovalDecision.approve), isTrue);
      expect(calls.any(((String, Map<String, Object?>) c) => c.$1 == 'approval/respond' && c.$2['pendingId'] == 'pend-fail'), isTrue);

      final reverseReply = await reverseFuture.timeout(const Duration(seconds: 1));
      expect(reverseReply['id'], 'rev-orphan-check');
      expect((reverseReply['error'] as Map<String, Object?>)['code'], -32002);
      expect(transport.pendingReverseWaiterCount, 0);
      expect(transport.isClosed, isFalse);
      store.dispose();
    });

    test('failedTerminalErrorDeliveryRetainsOrSettlesReverseResponder', () async {
      // Subcase A: transient failure on terminal -32001 delivery -> retains handle and retries cleanly!
      var failOnce = true;
      final tTransient = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      tTransient.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (failOnce && decoded['id'] == 'rev-term-retry') {
          failOnce = false;
          throw const TransportException('Transient terminal send failure');
        }
      };
      final storeA = BothyStore(transportFactory: () async => tTransient, deviceBridge: FakeDeviceBridge());
      await storeA.connect();
      final revA = tTransient.sendReverseRequest(
        id: 'rev-term-retry',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-term-a', toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      tTransient.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-term-a', 'status': 'DENIED'});
      final replyA = await revA.timeout(const Duration(seconds: 1));
      expect((replyA['error'] as Map<String, Object?>)['code'], -32001);
      expect(tTransient.pendingReverseWaiterCount, 0);
      expect(storeA.pendingApprovalHandleCount, 0);
      expect(tTransient.isClosed, isFalse);
      storeA.dispose();

      // Subcase B: persistent failure -> controlled transport close settles waiters instead of orphaning!
      final tPersist = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      tPersist.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (decoded['id'] == 'rev-term-persist') {
          throw const TransportException('Persistent reverse write failure');
        }
      };
      final storeB = BothyStore(transportFactory: () async => tPersist, deviceBridge: FakeDeviceBridge());
      await storeB.connect();
      unawaited(
        tPersist.sendReverseRequest(
          id: 'rev-term-persist',
          method: 'approval/request',
          params: reverseApprovalParams(pendingId: 'p-term-b', toolName: 'write_file', argumentsJson: '{"path":"b.txt"}'),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      tPersist.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-term-b', 'status': 'EXPIRED'});
      await Future<void>.delayed(const Duration(milliseconds: 80));
      expect(tPersist.isClosed, isTrue);
      expect(storeB.state.connected, isFalse);
      expect(storeB.pendingApprovalHandleCount, 0);
      storeB.dispose();
    });

    test('failedLateExpiredApprovalRejectionCannotOrphanWaiter', () async {
      // Subcase A: transient failure on late terminal rejection retries cleanly!
      var failOnce = true;
      final tRetry = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      tRetry.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (failOnce && decoded['id'] == 'rev-late-retry') {
          failOnce = false;
          throw const TransportException('Transient late-reject error');
        }
      };
      final storeA = BothyStore(transportFactory: () async => tRetry, deviceBridge: FakeDeviceBridge());
      await storeA.connect();
      tRetry.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-exp-1', 'status': 'EXPIRED'});
      await Future<void>.delayed(const Duration(milliseconds: 10));
      final revA = tRetry.sendReverseRequest(
        id: 'rev-late-retry',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-exp-1', toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
      );
      expect(((await revA.timeout(const Duration(seconds: 1)))['error'] as Map<String, Object?>)['code'], -32001);
      expect(tRetry.pendingReverseWaiterCount, 0);
      expect(tRetry.isClosed, isFalse);
      storeA.dispose();

      // Subcase B: persistent failure triggers controlled transport close -> zero orphaned waiter on open transport!
      final tClosed = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      tClosed.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (decoded['id'] == 'rev-late-fail') {
          throw const TransportException('Persistent late-reject error');
        }
      };
      final storeB = BothyStore(transportFactory: () async => tClosed, deviceBridge: FakeDeviceBridge());
      await storeB.connect();
      tClosed.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-exp-2', 'status': 'EXPIRED'});
      await Future<void>.delayed(const Duration(milliseconds: 10));
      unawaited(
        tClosed.sendReverseRequest(
          id: 'rev-late-fail',
          method: 'approval/request',
          params: reverseApprovalParams(pendingId: 'p-exp-2', toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 80));
      expect(tClosed.isClosed, isTrue);
      expect(storeB.state.connected, isFalse);
      storeB.dispose();
    });

    test('concurrentReverseSendAndExternalResolutionSettlesExactlyOnce', () async {
      // Subcase A: in-flight respondResult succeeds while approval/resolved arrives concurrently -> exactly 1 wire response (result).
      final sendGateOk = Completer<void>();
      final tOk = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      tOk.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (decoded['id'] == 'rev-race-ok' && !sendGateOk.isCompleted) {
          await sendGateOk.future;
        }
      };
      final storeOk = BothyStore(transportFactory: () async => tOk, deviceBridge: FakeDeviceBridge());
      await storeOk.connect();
      final revOk = tOk.sendReverseRequest(
        id: 'rev-race-ok',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-race-ok', toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final decideOkFuture = storeOk.decideApproval('p-race-ok', ApprovalDecision.approve);
      await Future<void>.delayed(const Duration(milliseconds: 5));
      tOk.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-race-ok', 'status': 'EXPIRED'});
      await Future<void>.delayed(const Duration(milliseconds: 5));
      sendGateOk.complete();
      await decideOkFuture;
      final replyOk = await revOk.timeout(const Duration(seconds: 1));
      await Future<void>.delayed(const Duration(milliseconds: 30));

      final okFrames = tOk.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-race-ok').toList();
      expect(okFrames, hasLength(1));
      expect(replyOk['result'], <String, Object?>{'decision': 'approve'});
      expect(tOk.pendingReverseWaiterCount, 0);
      expect(storeOk.pendingApprovalHandleCount, 0);
      storeOk.dispose();

      // Subcase B: in-flight respondResult fails while approval/resolved arrives concurrently -> serialized error settles exactly once!
      final sendGateFail = Completer<void>();
      var failedFirst = false;
      final tFail = FixtureTransport(
        onRequest: (String m, Map<String, Object?> _) =>
            m == 'initialize' ? sampleInitializeResult(activeThreadId: 't1') : const <String, Object?>{},
      );
      tFail.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (decoded['id'] == 'rev-race-fail' && !failedFirst) {
          failedFirst = true;
          await sendGateFail.future;
          throw const TransportException('First reverse send failed');
        }
      };
      final storeFail = BothyStore(transportFactory: () async => tFail, deviceBridge: FakeDeviceBridge());
      await storeFail.connect();
      final revFail = tFail.sendReverseRequest(
        id: 'rev-race-fail',
        method: 'approval/request',
        params: reverseApprovalParams(pendingId: 'p-race-fail', toolName: 'write_file', argumentsJson: '{"path":"a.txt"}'),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final decideFailFuture = storeFail.decideApproval('p-race-fail', ApprovalDecision.approve);
      await Future<void>.delayed(const Duration(milliseconds: 5));
      tFail.emitNotification('approval/resolved', <String, Object?>{'pendingId': 'p-race-fail', 'status': 'EXPIRED'});
      await Future<void>.delayed(const Duration(milliseconds: 5));
      sendGateFail.complete();
      expect(await decideFailFuture, isFalse);
      final replyFail = await revFail.timeout(const Duration(seconds: 1));
      await Future<void>.delayed(const Duration(milliseconds: 30));

      final failFrames = tFail.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-race-fail').toList();
      expect(failFrames, hasLength(1));
      expect((replyFail['error'] as Map<String, Object?>)['code'], -32001);
      expect(tFail.pendingReverseWaiterCount, 0);
      expect(storeFail.pendingApprovalHandleCount, 0);
      storeFail.dispose();
    });
  });

  _registerHardeningStoreR2TransportAndPagingTests();
}
