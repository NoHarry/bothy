import 'dart:async';
import 'dart:convert';

import 'package:bothy_mobile/protocol/interaction_models.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:bothy_mobile/transport/device_bridge.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

/// Registers Codex Round 3 store/protocol hardening regressions (`R3-M01`..`R3-M06`).
void registerHardeningStoreR3Tests() {
  group('R3-M01 — Paginated Refresh Preserves Ambiguity & Transcript-Only Approvals (Store)', () {
    test('nonOverlappingPagedRefreshCannotMakeAmbiguousApprovalApprovable', () async {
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
                toolCallItemJson(
                  id: 2,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"b.txt"}',
                ),
                approvalItemJson(id: 3, pendingId: 'p-ambig'),
              ],
            );
          }
          if (method == 'thread/read') {
            // Newer non-overlapping paginated snapshot (hasOlder == true) omits items 1..3.
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 100,
                  'role': 'ASSISTANT',
                  'content': 'Newer message 1',
                },
                <String, Object?>{
                  'type': 'message',
                  'id': 101,
                  'role': 'ASSISTANT',
                  'content': 'Newer message 2',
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

      // Complete reverse RPC arrives while the transcript anchor is ambiguous (2 active calls).
      final revFuture = transport.sendReverseRequest(
        id: 'rev-ambig-paged',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-ambig',
          itemId: 3,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final beforeRefresh = store.state.pendingApprovalById('p-ambig');
      expect(beforeRefresh, isNotNull);
      expect(beforeRefresh!.contextAmbiguous, isTrue);
      expect(beforeRefresh.hasEssentialContext, isFalse);
      expect(store.state.ambiguousApprovalIds, contains('p-ambig'));
      expect(
        await store.decideApproval('p-ambig', ApprovalDecision.approve),
        isFalse,
      );

      // Non-overlapping paginated refresh drops the anchor from state.items.
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[100, 101]));

      // Ambiguity MUST remain latched — Approve stays blocked, while Deny stays available!
      final afterRefresh = store.state.pendingApprovalById('p-ambig');
      expect(afterRefresh, isNotNull);
      expect(afterRefresh!.contextAmbiguous, isTrue);
      expect(afterRefresh.hasEssentialContext, isFalse);
      expect(store.state.ambiguousApprovalIds, contains('p-ambig'));
      expect(
        await store.decideApproval('p-ambig', ApprovalDecision.approve),
        isFalse,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      expect(
        await store.decideApproval('p-ambig', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('nonOverlappingRefreshCannotSilentlyLoseTranscriptOnlyApproval', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                // Ambiguous transcript-only approval (2 active tool calls, no reverse RPC).
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a.txt"}',
                  turnId: 'turn-1',
                ),
                toolCallItemJson(
                  id: 2,
                  toolName: 'delete_file',
                  argumentsJson: '{"path":"b.txt"}',
                  turnId: 'turn-1',
                ),
                approvalItemJson(
                  id: 3,
                  pendingId: 'p-tx-ambig',
                  turnId: 'turn-1',
                ),
                // Clean unambiguous transcript-only approval in a separate turn (no reverse RPC).
                <String, Object?>{
                  'type': 'message',
                  'id': 10,
                  'role': 'USER',
                  'content': 'Next turn',
                  'turnId': 'turn-2',
                  'isTurnStart': true,
                },
                toolCallItemJson(
                  id: 11,
                  toolName: 'read_file',
                  argumentsJson: '{"path":"c.txt"}',
                  turnId: 'turn-2',
                ),
                approvalItemJson(
                  id: 12,
                  pendingId: 'p-tx-clean',
                  turnId: 'turn-2',
                ),
              ],
            );
          }
          if (method == 'thread/read') {
            // Newer non-overlapping paginated snapshot (hasOlder == true).
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': true,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 200,
                  'role': 'ASSISTANT',
                  'content': 'Latest window only',
                },
              ],
            };
          }
          if (method == 'approval/respond') {
            respondCalls.add(params);
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      expect(store.state.pendingApprovalById('p-tx-ambig'), isNotNull);
      expect(store.state.pendingApprovalById('p-tx-ambig')!.hasEssentialContext, isFalse);
      expect(store.state.pendingApprovalById('p-tx-clean'), isNotNull);
      expect(store.state.pendingApprovalById('p-tx-clean')!.hasEssentialContext, isTrue);

      // Non-overlapping paginated refresh MUST NOT silently drop either transcript-only approval.
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[200]));

      final retainedAmbig = store.state.pendingApprovalById('p-tx-ambig');
      expect(retainedAmbig, isNotNull);
      expect(retainedAmbig!.contextAmbiguous, isTrue);
      expect(retainedAmbig.hasEssentialContext, isFalse);

      final retainedClean = store.state.pendingApprovalById('p-tx-clean');
      expect(retainedClean, isNotNull);
      expect(retainedClean!.hasEssentialContext, isTrue);
      expect(retainedClean.toolName, 'read_file');

      // Ambiguous retained approval keeps Approve blocked while preserving Deny.
      expect(
        await store.decideApproval('p-tx-ambig', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);
      expect(
        await store.decideApproval('p-tx-ambig', ApprovalDecision.deny),
        isTrue,
      );
      expect(respondCalls, hasLength(1));
      expect(respondCalls.single['pendingId'], 'p-tx-ambig');
      expect(respondCalls.single['decision'], 'deny');

      // Clean retained approval remains actionable too, and approval/resolved clears both cleanly.
      expect(
        await store.decideApproval('p-tx-clean', ApprovalDecision.approve),
        isTrue,
      );
      expect(respondCalls, hasLength(2));
      expect(respondCalls.last['pendingId'], 'p-tx-clean');
      expect(respondCalls.last['decision'], 'approve');

      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-tx-ambig',
        'status': 'DENIED',
      });
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-tx-clean',
        'status': 'APPROVED',
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovals, isEmpty);
      expect(store.state.retainedPendingApprovals, isEmpty);
      store.dispose();
    });
  });

  group('R3-M02 — Conditional Unsuspension Against Late Reverse RPC & Stale/Recovery Reads (Store)', () {
    test('lateReverseRpcCannotUnsuspendRemovedApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) => method == 'initialize'
            ? sampleInitializeResult(
                activeThreadId: 't1',
                items: <Map<String, Object?>>[
                  approvalItemJson(id: -3, pendingId: 'p-late-rev'),
                ],
              )
            : const <String, Object?>{},
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Ephemeral row is removed BEFORE the delayed reverse RPC arrives -> suspended!
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -3,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, contains('p-late-rev'));
      expect(store.state.pendingApprovalById('p-late-rev'), isNull);

      // Delayed reverse RPC arrives while no live pending row exists -> MUST stay suspended!
      final revFuture = transport.sendReverseRequest(
        id: 'rev-late-after-remove',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-late-rev',
          itemId: -3,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(store.state.suspendedApprovalIds, contains('p-late-rev'));
      expect(store.state.pendingApprovalById('p-late-rev'), isNull);
      expect(store.state.nextApprovalModal, isNull);
      expect(
        await store.decideApproval('p-late-rev', ApprovalDecision.approve),
        isFalse,
      );
      // Reverse responder is still tracked safely so a genuine durable row can restore it.
      expect(transport.pendingReverseWaiterCount, 1);

      // Genuine durable pending row arrives later -> restores approval AND reverse handle!
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(id: 42, pendingId: 'p-late-rev'),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final restored = store.state.pendingApprovalById('p-late-rev');
      expect(restored, isNotNull);
      expect(restored!.itemId, 42);
      expect(store.state.suspendedApprovalIds, isNot(contains('p-late-rev')));
      expect(
        await store.decideApproval('p-late-rev', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });

    test('stalePendingSnapshotCannotUnsuspendRemovedApproval', () async {
      final readGate = Completer<Map<String, Object?>>();
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                approvalItemJson(id: -5, pendingId: 'p-stale-susp'),
              ],
            );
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-stale-susp',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-stale-susp',
          itemId: -5,
          toolName: 'write_file',
          argumentsJson: '{"path":"x.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Start thread/read while row -5 is still present.
      final refreshFuture = store.refreshActiveThread();
      await Future<void>.delayed(const Duration(milliseconds: 5));

      // Row -5 is removed mid-read -> suspends p-stale-susp and advances revisions!
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -5,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.suspendedApprovalIds, contains('p-stale-susp'));
      expect(store.state.pendingApprovalById('p-stale-susp'), isNull);

      // Stale snapshot completes still listing row -5 as PENDING -> MUST NOT unsuspend!
      readGate.complete(<String, Object?>{
        'threadId': 't1',
        'hasOlder': false,
        'items': <Map<String, Object?>>[
          approvalItemJson(id: -5, pendingId: 'p-stale-susp'),
        ],
      });
      expect(await refreshFuture, isTrue);

      expect(store.state.suspendedApprovalIds, contains('p-stale-susp'));
      expect(store.state.pendingApprovalById('p-stale-susp'), isNull);
      expect(
        await store.decideApproval('p-stale-susp', ApprovalDecision.approve),
        isFalse,
      );

      // Clean up reverse waiter via explicit terminal notification.
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-stale-susp',
        'status': 'EXPIRED',
      });
      expect(
        ((await revFuture.timeout(const Duration(seconds: 1)))['error']
            as Map<String, Object?>)['code'],
        -32001,
      );
      store.dispose();
    });

    test('recoverySnapshotCannotUnsuspendUnrelatedRemovedApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolName: 'write_file',
                  argumentsJson: '{"path":"a.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-A'),
                approvalItemJson(id: -7, pendingId: 'p-B'),
              ],
            );
          }
          if (method == 'thread/read') {
            // Targeted recovery read for p-A returns p-A APPROVED and a stale PENDING p-B!
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                approvalItemJson(id: 2, pendingId: 'p-A', status: 'APPROVED'),
                approvalItemJson(id: -7, pendingId: 'p-B', status: 'PENDING'),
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

      final revB = transport.sendReverseRequest(
        id: 'rev-B-rec',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-B',
          itemId: -7,
          toolName: 'delete_file',
          argumentsJson: '{"path":"b.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Remove p-B BEFORE recovery timer runs -> p-B is suspended.
      transport.emitNotification('item/removed', <String, Object?>{
        'threadId': 't1',
        'itemId': -7,
      });
      await Future<void>.delayed(const Duration(milliseconds: 5));
      expect(store.state.suspendedApprovalIds, contains('p-B'));
      expect(store.state.pendingApprovalById('p-B'), isNull);

      // Decide p-A -> triggers targeted recovery read for p-A after 40ms.
      expect(await store.decideApproval('p-A', ApprovalDecision.approve), isTrue);
      await Future<void>.delayed(const Duration(milliseconds: 90));

      // p-A resolved, while unrelated suspended p-B MUST stay suspended!
      expect(store.state.terminalApprovalIds, contains('p-A'));
      expect(store.state.suspendedApprovalIds, contains('p-B'));
      expect(store.state.pendingApprovalById('p-B'), isNull);
      expect(
        await store.decideApproval('p-B', ApprovalDecision.approve),
        isFalse,
      );

      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-B',
        'status': 'EXPIRED',
      });
      expect(
        ((await revB.timeout(const Duration(seconds: 1)))['error']
            as Map<String, Object?>)['code'],
        -32001,
      );
      store.dispose();
    });
  });

  group('R3-M03 — Older Page Terminal Reconciliation & Decide Guard (Store)', () {
    test('olderPageTerminalConfirmationRetiresLiveReverseApproval', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Recent page item',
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
                  toolName: 'write_file',
                  argumentsJson: '{"path":"old.txt"}',
                  status: 'COMPLETED',
                  finishedAt: 1010,
                ),
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-old-expired',
                  status: 'EXPIRED',
                ),
              ],
            };
          }
          if (method == 'approval/respond') {
            respondCalls.add(params);
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      // Live reverse approval for p-old-expired plus a separate still-live approval p-other
      // absent from the older page (absence in older page must NEVER terminalize p-other!).
      final revExpired = transport.sendReverseRequest(
        id: 'rev-old-expired',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-old-expired',
          itemId: 10,
          toolName: 'write_file',
          argumentsJson: '{"path":"old.txt"}',
        ),
      );
      final revOther = transport.sendReverseRequest(
        id: 'rev-other-live',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-other-live',
          itemId: 60,
          toolName: 'write_file',
          argumentsJson: '{"path":"new.txt"}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.pendingApprovalById('p-old-expired'), isNotNull);
      expect(store.state.pendingApprovalById('p-other-live'), isNotNull);

      // Load older page revealing explicit EXPIRED row for p-old-expired!
      expect(await store.loadOlder(), isTrue);

      // Original reverse future MUST settle cleanly with -32001 and zero approval decision emitted!
      final expiredReply = await revExpired.timeout(const Duration(seconds: 1));
      expect(expiredReply['result'], isNull);
      expect((expiredReply['error'] as Map<String, Object?>)['code'], -32001);
      expect(store.state.terminalApprovalIds, contains('p-old-expired'));
      expect(store.state.pendingApprovalById('p-old-expired'), isNull);
      expect(store.state.reverseApprovals.containsKey('p-old-expired'), isFalse);
      expect(
        await store.decideApproval('p-old-expired', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        await store.decideApproval('p-old-expired', ApprovalDecision.deny),
        isFalse,
      );
      expect(respondCalls, isEmpty);

      // Unrelated live approval absent from the older page MUST remain live and approvable!
      expect(store.state.pendingApprovalById('p-other-live'), isNotNull);
      expect(
        await store.decideApproval('p-other-live', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await revOther.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });

    test('decideApprovalRejectsExplicitTerminalRowRegardlessOfReverseMap', () async {
      // 1. Pure state guard: even if reverseApprovals contains p-term while terminalApprovalIds
      //    does NOT, an explicit terminal ApprovalItem in items MUST block actionability.
      const req = ApprovalRequest(
        threadId: 't1',
        itemId: 10,
        pendingId: 'p-term',
        domain: 'files',
        mode: ConfirmationMode.askEveryTime,
        toolName: 'write_file',
        argumentsJson: '{"path":"a.txt"}',
      );
      const rawState = BothyState(
        connectionPhase: ConnectionPhase.connected,
        activeThreadId: 't1',
        items: <ConversationItem>[
          ApprovalItem(
            id: 10,
            pendingId: 'p-term',
            domain: 'files',
            mode: ConfirmationMode.askEveryTime,
            status: ConfirmationStatus.expired,
            createdAt: 1000,
          ),
        ],
        reverseApprovals: <String, ApprovalRequest>{'p-term': req},
      );
      expect(rawState.isApprovalTerminal('p-term'), isTrue);
      expect(rawState.pendingApprovals, isEmpty);
      expect(rawState.pendingApprovalById('p-term'), isNull);

      // 2. Store decideApproval rejects explicit terminal row regardless of reverse RPC timing.
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              items: <Map<String, Object?>>[
                approvalItemJson(id: 10, pendingId: 'p-term', status: 'DENIED'),
              ],
            );
          }
          if (method == 'approval/respond') {
            respondCalls.add(params);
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
        id: 'rev-already-denied',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-term',
          itemId: 10,
          toolName: 'write_file',
          argumentsJson: '{"path":"a.txt"}',
        ),
      );
      final revReply = await revFuture.timeout(const Duration(seconds: 1));
      expect((revReply['error'] as Map<String, Object?>)['code'], -32001);
      expect(
        await store.decideApproval('p-term', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        await store.decideApproval('p-term', ApprovalDecision.deny),
        isFalse,
      );
      expect(respondCalls, isEmpty);
      store.dispose();
    });
  });

  group('R3-M04 — Reverse Send Timeout Serialization & Controlled Close (Store)', () {
    test('timedOutReverseSendCannotProduceSecondResponseAfterExternalResolution', () async {
      final sendGate = Completer<void>();
      final firstSendEntered = Completer<void>();
      var interceptedFirst = false;

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) =>
            method == 'initialize'
                ? sampleInitializeResult(activeThreadId: 't1')
                : const <String, Object?>{},
      );
      transport.sendHook = (String frame) async {
        final decoded = jsonDecode(frame) as Map<String, Object?>;
        if (decoded['id'] == 'rev-send-timeout' && !interceptedFirst) {
          interceptedFirst = true;
          if (!firstSendEntered.isCompleted) firstSendEntered.complete();
          await sendGate.future;
        }
      };

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        requestTimeout: const Duration(milliseconds: 45),
      );
      await store.connect();

      unawaited(
        transport.sendReverseRequest(
          id: 'rev-send-timeout',
          method: 'approval/request',
          params: reverseApprovalParams(
            pendingId: 'p-timeout',
            itemId: 12,
            toolName: 'write_file',
            argumentsJson: '{"path":"a.txt"}',
          ),
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Start deciding -> enters sendHook and hangs longer than requestTimeout (45ms).
      final decideFuture = store.decideApproval(
        'p-timeout',
        ApprovalDecision.approve,
      );
      await firstSendEntered.future.timeout(const Duration(seconds: 1));

      // Trigger external resolution while original send is still held.
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-timeout',
        'status': 'EXPIRED',
      });

      // Wait for timeout + controlled transport closure recovery.
      expect(await decideFuture, isFalse);
      await Future<void>.delayed(const Duration(milliseconds: 40));

      // Transport MUST be closed and disconnected cleanly before releasing the original gate.
      expect(transport.isClosed, isTrue);
      expect(store.state.connected, isFalse);
      expect(store.pendingApprovalHandleCount, 0);

      // Release original send gate AFTER recovery.
      sendGate.complete();
      await Future<void>.delayed(const Duration(milliseconds: 30));

      // NEVER emit two conflicting responses for the same reverse RPC ID!
      final framesForId = transport.sentMessages
          .where((Map<String, Object?> m) => m['id'] == 'rev-send-timeout')
          .toList();
      expect(framesForId.length, lessThanOrEqualTo(1));
      expect(
        framesForId.where((Map<String, Object?> m) => m.containsKey('error')),
        isEmpty,
      );
      store.dispose();
    });
  });

  group('R3-M05 — Timed-Out run/set RPC Locks Non-Idempotent Stream Toggle (Store)', () {
    test('sameTargetAfterAppliedToggleRpcReplyTimeoutCannotReverseServerState', () async {
      var serverStream = false;
      var toggleCalls = 0;
      final delayedReplyGate = Completer<void>();

      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) async {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{'type': 'model', 'stream': serverStream},
              ],
            );
          }
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            // Server applies the toggle immediately, then replies AFTER client requestTimeout!
            serverStream = !serverStream;
            await delayedReplyGate.future;
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
        requestTimeout: const Duration(milliseconds: 45),
      );
      await store.connect();

      // 1. First tap transmits run/set, fake server flips false -> true, RPC reply times out!
      expect(await store.setStreamEnabled(true), isFalse);
      expect(toggleCalls, 1);
      expect(serverStream, isTrue);
      expect(store.state.streamStateUncertain, isTrue);
      expect(store.isStreamToggleInFlight, isFalse);
      expect(store.lastActionError, BothyStore.streamConfirmTimeoutError);

      // Even after the delayed reply eventually returns, uncertainty stays locked until ModelSection.
      delayedReplyGate.complete();
      await Future<void>.delayed(const Duration(milliseconds: 15));
      expect(store.state.streamStateUncertain, isTrue);

      // 2. Second user attempt MUST NOT send another toggle that would flip server back to false!
      expect(await store.setStreamEnabled(true), isFalse);
      expect(toggleCalls, 1);
      expect(serverStream, isTrue);
      expect(store.state.streamStateUncertain, isTrue);

      // 3. Authoritative ModelSection clears uncertainty without extra toggles.
      transport.emitNotification('state/changed', <String, Object?>{
        'section': <String, Object?>{'type': 'model', 'stream': true},
      });
      await Future<void>.delayed(const Duration(milliseconds: 15));
      expect(store.state.streamStateUncertain, isFalse);
      expect(store.state.stream, isTrue);
      expect(toggleCalls, 1);
      expect(serverStream, isTrue);
      store.dispose();
    });

    test('explicitServerRejectionOnStreamToggleRemainsRecoverableWithoutLocking', () async {
      var rejectFirst = true;
      var serverStream = false;
      var toggleCalls = 0;

      late FixtureTransport transport;
      transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              sections: <Map<String, Object?>>[
                <String, Object?>{'type': 'model', 'stream': serverStream},
              ],
            );
          }
          if (method == 'run/set' && params['toggleStream'] == true) {
            toggleCalls++;
            if (rejectFirst) {
              rejectFirst = false;
              return const FixtureRpcError(-32001, 'Toggle rejected by server');
            }
            serverStream = !serverStream;
            transport.emitNotification('state/changed', <String, Object?>{
              'section': <String, Object?>{'type': 'model', 'stream': serverStream},
            });
            return const <String, Object?>{};
          }
          return const <String, Object?>{};
        },
      );

      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      expect(await store.setStreamEnabled(true), isFalse);
      expect(toggleCalls, 1);
      expect(serverStream, isFalse);
      expect(store.state.streamStateUncertain, isFalse);
      expect(store.lastActionError, 'Toggle rejected by server');

      // Explicit rejection was known NOT applied -> retry succeeds cleanly!
      expect(await store.setStreamEnabled(true), isTrue);
      expect(toggleCalls, 2);
      expect(serverStream, isTrue);
      expect(store.state.stream, isTrue);
      store.dispose();
    });
  });

  group('R3-M06 — MethodChannelDeviceBridge Failure vs Ordinary Denial (Unit)', () {
    tearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(const MethodChannel(kDeviceChannelName), null);
    });

    test('distinguishes PlatformException launch failure from ordinary permission denial', () async {
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(
        const MethodChannel(kDeviceChannelName),
        (MethodCall call) async {
          switch (call.method) {
            case 'openAccessibilitySettings':
              throw PlatformException(
                code: 'SETTINGS_UNAVAILABLE',
                message: 'No accessibility settings activity.',
              );
            case 'openNotificationListenerSettings':
              throw PlatformException(
                code: 'SETTINGS_UNAVAILABLE',
                message: 'No notification listener settings activity.',
              );
            case 'requestCalendarPermissions':
              return false; // Ordinary user denial!
            case 'requestNotificationPermission':
              throw PlatformException(
                code: 'PERMISSION_IN_PROGRESS',
                message: 'A permission request is already in progress.',
              );
            default:
              return null;
          }
        },
      );

      final bridge = MethodChannelDeviceBridge();
      await expectLater(
        bridge.openAccessibilitySettings(),
        throwsA(
          isA<DeviceBridgeException>().having(
            (DeviceBridgeException e) => e.code,
            'code',
            'SETTINGS_UNAVAILABLE',
          ),
        ),
      );
      await expectLater(
        bridge.openNotificationListenerSettings(),
        throwsA(
          isA<DeviceBridgeException>().having(
            (DeviceBridgeException e) => e.code,
            'code',
            'SETTINGS_UNAVAILABLE',
          ),
        ),
      );
      expect(await bridge.requestCalendarPermissions(), isFalse);
      await expectLater(
        bridge.requestNotificationPermission(),
        throwsA(
          isA<DeviceBridgeException>().having(
            (DeviceBridgeException e) => e.code,
            'code',
            'PERMISSION_IN_PROGRESS',
          ),
        ),
      );
    });
  });
}
