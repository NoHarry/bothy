import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/approval_context.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

/// Registers Codex Round 5 store regressions for `R5-M01`, `R5-M03`, and `R5-M04`.
void registerHardeningStoreR5ApprovalTests() {
  group('R5-M01 — Coherent Observed Tool Evidence Across Changes (Store)', () {
    test('changedToolWithoutArgumentsCannotInheritPreviousToolArgumentsAfterPaging', () async {
      final respondCalls = <Map<String, Object?>>[];
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> params) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-write',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/safe.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r5-m01-page'),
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
          if (method == 'approval/respond') respondCalls.add(params);
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      final initialEv = store.state.approvalEvidence['p-r5-m01-page'];
      expect(initialEv?.observedToolCallId, 'call-write');
      expect(initialEv?.observedToolName, 'write_file');
      expect(initialEv?.observedArguments, '{"path":"/safe.txt"}');

      // Correlated tool changes from write_file(call-write) to delete_file(call-del)
      // WITHOUT arguments.
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-write',
          toolName: 'write_file',
          argumentsJson: '{"path":"/safe.txt"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-del',
          toolName: 'delete_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Mixed evidence (delete_file + write_file's args) MUST NEVER be constructed!
      final updatedEv = store.state.approvalEvidence['p-r5-m01-page'];
      expect(updatedEv?.observedToolCallId, 'call-del');
      expect(updatedEv?.observedToolName, 'delete_file');
      expect(updatedEv?.observedArguments, isNull);
      final beforePaging = store.state.pendingApprovalById('p-r5-m01-page');
      expect(beforePaging?.toolName, 'delete_file');
      expect(beforePaging?.argumentsJson, isNull);
      expect(beforePaging?.hasEssentialContext, isFalse);

      // Non-overlapping paged refresh scrolls row 2 off-window.
      expect(await store.refreshActiveThread(), isTrue);
      expect(store.state.items.map((ConversationItem i) => i.id), equals(<int>[100]));

      final afterPagingEv = store.state.approvalEvidence['p-r5-m01-page'];
      expect(afterPagingEv?.observedToolCallId, 'call-del');
      expect(afterPagingEv?.observedToolName, 'delete_file');
      expect(afterPagingEv?.observedArguments, isNull);

      final afterPaging = store.state.pendingApprovalById('p-r5-m01-page');
      expect(afterPaging, isNotNull);
      expect(afterPaging!.toolName, 'delete_file');
      expect(afterPaging.argumentsJson, isNull);
      expect(afterPaging.hasEssentialContext, isFalse);

      expect(
        await store.decideApproval('p-r5-m01-page', ApprovalDecision.approve),
        isFalse,
      );
      expect(respondCalls, isEmpty);
      expect(
        await store.decideApproval('p-r5-m01-page', ApprovalDecision.deny),
        isTrue,
      );
      expect(respondCalls, hasLength(1));
      expect(respondCalls.single['decision'], 'deny');
      store.dispose();
    });

    test('nameOnlyLateReverseCannotApproveWithArgumentsFromPreviousTool', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-write',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/safe.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r5-m01-rev'),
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
                  'content': 'Latest window',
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

      // Switch correlated tool to delete_file without arguments, then scroll off-window.
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-write',
          toolName: 'write_file',
          argumentsJson: '{"path":"/safe.txt"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-del',
          toolName: 'delete_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(await store.refreshActiveThread(), isTrue);

      // Late name-only reverse RPC matches new tool name delete_file with NO arguments.
      final revFuture = transport.sendReverseRequest(
        id: 'rev-r5-name-only',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r5-m01-rev',
          itemId: 2,
          toolName: 'delete_file',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final ev = store.state.approvalEvidence['p-r5-m01-rev'];
      expect(ev?.observedToolName, 'delete_file');
      expect(ev?.observedArguments, isNull);

      final pending = store.state.pendingApprovalById('p-r5-m01-rev');
      expect(pending, isNotNull);
      expect(pending!.toolName, 'delete_file');
      expect(pending.argumentsJson, isNull);
      expect(pending.hasEssentialContext, isFalse);

      expect(
        await store.decideApproval('p-r5-m01-rev', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-r5-name-only'),
        isEmpty,
      );
      expect(transport.pendingReverseWaiterCount, 1);

      expect(
        await store.decideApproval('p-r5-m01-rev', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('changedToolCallIdWithSameToolNameCannotInheritUnrelatedArguments', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-1',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/harmless.txt"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r5-m01-callid'),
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
                  'content': 'Latest window',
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

      expect(store.state.approvalEvidence['p-r5-m01-callid']?.observedToolCallId, 'call-1');
      expect(
        store.state.approvalEvidence['p-r5-m01-callid']?.observedArguments,
        '{"path":"/harmless.txt"}',
      );

      // Replace with a DIFFERENT toolCallId having the SAME toolName and NO arguments!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 1,
          toolCallId: 'call-1',
          toolName: 'write_file',
          argumentsJson: '{"path":"/harmless.txt"}',
          status: 'DONE',
          finishedAt: 1005,
        ),
      });
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': toolCallItemJson(
          id: 3,
          toolCallId: 'call-2',
          toolName: 'write_file',
        ),
      });
      transport.emitNotification('item/moved', <String, Object?>{
        'threadId': 't1',
        'itemId': 3,
        'beforeItemId': 2,
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      // Arguments from call-1 MUST be explicitly erased immediately!
      final ev = store.state.approvalEvidence['p-r5-m01-callid'];
      expect(ev?.observedToolCallId, 'call-2');
      expect(ev?.observedToolName, 'write_file');
      expect(ev?.observedArguments, isNull);

      expect(await store.refreshActiveThread(), isTrue);

      final revFuture = transport.sendReverseRequest(
        id: 'rev-r5-callid',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r5-m01-callid',
          itemId: 2,
          toolName: 'write_file',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-r5-m01-callid');
      expect(pending, isNotNull);
      expect(pending!.toolName, 'write_file');
      expect(pending.argumentsJson, isNull);
      expect(pending.hasEssentialContext, isFalse);

      expect(
        await store.decideApproval('p-r5-m01-callid', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-r5-callid'),
        isEmpty,
      );

      expect(
        await store.decideApproval('p-r5-m01-callid', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('compatibleLateReverseSameToolCallPreservesRetainedArgumentsPositiveControl', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-same',
                  toolName: 'write_file',
                  argumentsJson: '{"path":"/notes.md"}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r5-compat'),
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
                  'content': 'Latest window',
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

      final revFuture = transport.sendReverseRequest(
        id: 'rev-r5-compat',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r5-compat',
          itemId: 2,
          toolName: 'write_file',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-r5-compat');
      expect(pending?.toolCallId, 'call-same');
      expect(pending?.toolName, 'write_file');
      expect(pending?.argumentsJson, '{"path":"/notes.md"}');
      expect(pending?.hasEssentialContext, isTrue);

      expect(
        await store.decideApproval('p-r5-compat', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await revFuture.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });
  });

  group('R5-M03 — Monotonic Terminal Approval Status Preservation (Store)', () {
    test('resolvedBeforeOlderPendingPagePreservesDisplayedTerminalStatus', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: true,
              items: <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Recent message',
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
                  pendingId: 'p-r5-exp-older',
                  domain: 'files',
                  status: 'PENDING',
                ),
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

      // approval/resolved(EXPIRED) arrives while row 10 is off-window!
      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-r5-exp-older',
        'status': 'EXPIRED',
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(store.state.approvalEvidence['p-r5-exp-older']?.terminal, isTrue);
      expect(
        store.state.approvalEvidence['p-r5-exp-older']?.terminalStatus,
        ConfirmationStatus.expired,
      );

      // Older page subsequently arrives carrying stale PENDING row 10!
      expect(await store.loadOlder(), isTrue);
      final row = store.state.items.whereType<ApprovalItem>().single;
      expect(row.status, ConfirmationStatus.expired);
      expect(store.state.pendingApprovalById('p-r5-exp-older'), isNull);
      expect(store.state.isApprovalTerminal('p-r5-exp-older'), isTrue);
      store.dispose();
    });

    test('latePendingUpdateCannotDowngradeDisplayedTerminalApproval', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-r5-late-upd',
                  domain: 'files',
                  status: 'PENDING',
                ),
              ],
            );
          }
          return const <String, Object?>{};
        },
      );
      final store = BothyStore(
        transportFactory: () async => transport,
        deviceBridge: FakeDeviceBridge(),
      );
      await store.connect();

      transport.emitNotification('approval/resolved', <String, Object?>{
        'pendingId': 'p-r5-late-upd',
        'status': 'DENIED',
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));
      expect(
        store.state.items.whereType<ApprovalItem>().single.status,
        ConfirmationStatus.denied,
      );

      // Late stale item/updated with PENDING MUST NOT downgrade row 10!
      transport.emitNotification('item/updated', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-r5-late-upd',
          domain: 'files',
          status: 'PENDING',
        ),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final row = store.state.items.whereType<ApprovalItem>().single;
      expect(row.status, ConfirmationStatus.denied);
      expect(
        store.state.approvalEvidence['p-r5-late-upd']?.terminalStatus,
        ConfirmationStatus.denied,
      );
      expect(store.state.pendingApprovalById('p-r5-late-upd'), isNull);
      store.dispose();
    });

    test('terminalApprovalTranscriptNeverShowsDeadReviewButton', () async {
      // Absence-inferred terminalization without server-supplied concrete status:
      // must NOT fabricate approved/denied, and must stay non-actionable.
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                approvalItemJson(
                  id: 10,
                  pendingId: 'p-r5-abs-term',
                  domain: 'files',
                  status: 'PENDING',
                ),
              ],
            );
          }
          if (method == 'thread/read') {
            return <String, Object?>{
              'threadId': 't1',
              'hasOlder': false,
              'items': <Map<String, Object?>>[
                <String, Object?>{
                  'type': 'message',
                  'id': 50,
                  'role': 'ASSISTANT',
                  'content': 'Approval gone',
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
      final ev = store.state.approvalEvidence['p-r5-abs-term'];
      expect(ev?.terminal, isTrue);
      expect(ev?.terminalStatus, isNull); // Never fabricated!

      // Even if a stale PENDING row re-arrives, it stays terminal & non-actionable.
      transport.emitNotification('item/started', <String, Object?>{
        'threadId': 't1',
        'item': approvalItemJson(
          id: 10,
          pendingId: 'p-r5-abs-term',
          domain: 'files',
          status: 'PENDING',
        ),
      });
      await Future<void>.delayed(const Duration(milliseconds: 10));

      expect(store.state.isApprovalTerminal('p-r5-abs-term'), isTrue);
      expect(store.state.approvalEvidence['p-r5-abs-term']?.terminalStatus, isNull);
      expect(store.state.pendingApprovalById('p-r5-abs-term'), isNull);
      store.dispose();
    });
  });

  group('R5-M04 — Lossless JSON Number Comparison & Formatting (Store)', () {
    test('distinctLargeIntegerApprovalArgumentsCannotCompareEqual', () {
      expect(
        approvalArgumentsEqual(
          '{"id":9223372036854775808}',
          '{"id":9223372036854775809}',
        ),
        isFalse,
      );
      expect(
        approvalArgumentsEqual(
          '{"ratio":1.0000000000000001}',
          '{"ratio":1.0}',
        ),
        isFalse,
      );
      expect(
        approvalArgumentsEqual('{"n":1e309}', '{"n":2e309}'),
        isFalse,
      );
      expect(
        approvalArgumentsEqual('{"n":1e-1000}', '{"n":2e-1000}'),
        isFalse,
      );

      // Positive controls: key reordering, whitespace, exact numeric equality!
      expect(
        approvalArgumentsEqual(
          '{"b": 1.0, "a": "ok", "c": 1e0, "z": -0.0}',
          '{"a":"ok","b":1,"c":1,"z":0}',
        ),
        isTrue,
      );
      expect(
        approvalArgumentsEqual('{"n":1e309}', '{"n":10e308}'),
        isTrue,
      );
      expect(
        approvalArgumentsEqual('{"n":1e+309}', '{"n":1e309}'),
        isTrue,
      );
      expect(
        approvalArgumentsEqual(
          '{"n":1e999999999999999999999}',
          '{"n":2e999999999999999999999}',
        ),
        isFalse,
      );
      expect(
        approvalArgumentsEqual(r'{"s":"\u0041"}', '{"s":"A"}'),
        isTrue,
      );
      expect(
        approvalArgumentsEqual(
          '{"path":"/etc/passwd","path":"/tmp/ok"}',
          '{"path":"/tmp/ok"}',
        ),
        isFalse,
      );
      // Excessive nesting falls back safely without throwing.
      final deeplyNested = '${'[' * 300}1${']' * 300}';
      expect(formatLosslessJson(deeplyNested), deeplyNested);

      final formatted = formatLosslessJson(
        '{"id":9223372036854775808,"ratio":1.0000000000000001,"huge":1e309}',
      );
      expect(formatted, contains('9223372036854775808'));
      expect(formatted, contains('1.0000000000000001'));
      expect(formatted, contains('1e309'));
      expect(formatted, isNot(contains('Infinity')));
    });

    test('precisionLosingArgumentsCannotOverrideRetainedApprovalEvidence', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-num-1',
                  toolName: 'transfer',
                  argumentsJson:
                      '{"accountId":9223372036854775808,"rate":1.0000000000000001,"limit":1e309}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r5-prec-conflict'),
                toolCallItemJson(
                  id: 3,
                  toolCallId: 'call-num-2',
                  toolName: 'transfer',
                  argumentsJson: '{"accountId":9223372036854775808,"count":1}',
                  status: 'DONE',
                  finishedAt: 1002,
                ),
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
                  'content': 'Latest window',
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

      // Late reverse RPC with IEEE-754-colliding distinct numbers MUST conflict!
      final revConflict = transport.sendReverseRequest(
        id: 'rev-r5-prec',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r5-prec-conflict',
          itemId: 2,
          toolName: 'transfer',
          argumentsJson:
              '{"accountId":9223372036854775809,"rate":1.0,"limit":2e309}',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-r5-prec-conflict');
      expect(pending, isNotNull);
      expect(pending!.contextAmbiguous, isTrue);
      expect(pending.hasEssentialContext, isFalse);

      expect(
        await store.decideApproval('p-r5-prec-conflict', ApprovalDecision.approve),
        isFalse,
      );
      expect(
        transport.sentMessages.where((Map<String, Object?> m) => m['id'] == 'rev-r5-prec'),
        isEmpty,
      );
      expect(
        await store.decideApproval('p-r5-prec-conflict', ApprovalDecision.deny),
        isTrue,
      );
      expect(
        (await revConflict.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'deny'},
      );
      store.dispose();
    });

    test('exactEquivalentNumericArgumentsPositiveControlStillApproves', () async {
      final transport = FixtureTransport(
        onRequest: (String method, Map<String, Object?> _) {
          if (method == 'initialize') {
            return sampleInitializeResult(
              activeThreadId: 't1',
              hasOlder: false,
              items: <Map<String, Object?>>[
                toolCallItemJson(
                  id: 1,
                  toolCallId: 'call-eq',
                  toolName: 'transfer',
                  argumentsJson: '{"accountId":9223372036854775808,"count":1}',
                ),
                approvalItemJson(id: 2, pendingId: 'p-r5-prec-eq'),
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
                  'content': 'Latest window',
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

      final revEq = transport.sendReverseRequest(
        id: 'rev-r5-prec-eq',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: 'p-r5-prec-eq',
          itemId: 2,
          toolName: 'transfer',
          argumentsJson: '{ "count": 1.0, "accountId": 9223372036854775808 }',
        ),
      );
      await Future<void>.delayed(const Duration(milliseconds: 10));

      final pending = store.state.pendingApprovalById('p-r5-prec-eq');
      expect(pending?.contextAmbiguous, isFalse);
      expect(pending?.hasEssentialContext, isTrue);
      expect(
        await store.decideApproval('p-r5-prec-eq', ApprovalDecision.approve),
        isTrue,
      );
      expect(
        (await revEq.timeout(const Duration(seconds: 1)))['result'],
        <String, Object?>{'decision': 'approve'},
      );
      store.dispose();
    });
  });
}
