import 'dart:async';

import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_store.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

typedef _Json = Map<String, Object?>;

const _args = '{"path":"a"}';

_Json _tool({bool done = false, String arguments = _args}) => toolCallItemJson(
  id: 1,
  toolCallId: 'c1',
  toolName: 'write_file',
  argumentsJson: arguments,
  status: done ? 'DONE' : 'RUNNING',
);

List<_Json> _rows({
  bool done = false,
  String arguments = _args,
  bool ambiguous = false,
  bool withQ = false,
  bool qDone = false,
  String qStatus = 'PENDING',
}) => [
  _tool(done: done, arguments: arguments),
  if (ambiguous)
    toolCallItemJson(
      id: 5,
      toolCallId: 'c5',
      toolName: 'read_file',
      argumentsJson: '{}',
    ),
  approvalItemJson(id: 2, pendingId: 'p'),
  if (withQ) ...[
    toolCallItemJson(
      id: 3,
      turnId: 'turn-2',
      toolCallId: 'c3',
      toolName: 'list_files',
      argumentsJson: '{}',
      status: qDone ? 'DONE' : 'RUNNING',
    ),
    approvalItemJson(id: 4, pendingId: 'q', turnId: 'turn-2', status: qStatus),
  ],
];

_Json _page(List<_Json> rows, {bool hasOlder = false}) => {
  'threadId': 't1',
  'items': rows,
  'hasOlder': hasOlder,
};

// Wait for the store to capture its revisions before releasing either reply.
class _ReadGate {
  final _started = Completer<void>();
  final reply = Completer<_Json>();

  Future<void> get started =>
      _started.future.timeout(const Duration(seconds: 2));

  Future<_Json> serve() {
    _started.complete();
    return reply.future;
  }
}

class _RecoveryFixture {
  final _reads = <_ReadGate>[];
  final older = _ReadGate();
  late final FixtureTransport transport;
  late final BothyStore store;

  Future<void> connect({
    bool hasOlder = false,
    bool withQ = false,
    List<_Json>? items,
  }) async {
    transport = FixtureTransport(
      onRequest: (method, params) => switch (method) {
        'initialize' => sampleInitializeResult(
          activeThreadId: 't1',
          hasOlder: hasOlder,
          items: items ?? _rows(withQ: withQ),
        ),
        'thread/read' => _reads.removeAt(0).serve(),
        'thread/readOlder' => older.serve(),
        _ => const <String, Object?>{},
      },
    );
    store = BothyStore(
      transportFactory: () async => transport,
      deviceBridge: FakeDeviceBridge(),
      approvalResponseTimeout: Duration.zero,
    );
    await store.connect();
  }

  _ReadGate nextRead() {
    final gate = _ReadGate();
    _reads.add(gate);
    return gate;
  }

  Future<_ReadGate> startRecovery(
    String id, {
    bool reverse = false,
    int itemId = 2,
  }) async {
    Future<_Json>? response;
    if (reverse) {
      response = transport.sendReverseRequest(
        id: 'reverse-$id',
        method: 'approval/request',
        params: reverseApprovalParams(
          pendingId: id,
          itemId: itemId,
          toolName: 'write_file',
          argumentsJson: _args,
        ),
      );
      await Future<void>.delayed(Duration.zero);
    }
    expect(store.state.pendingApprovalById(id)?.fromReverseRpc, reverse);
    final gate = nextRead();
    expect(await store.decideApproval(id, ApprovalDecision.approve), isTrue);
    if (response != null) {
      expect((await response)['result'], {'decision': 'approve'});
    }
    await gate.started;
    return gate;
  }

  Future<void> finishRecovery(_ReadGate gate, String id, _Json snapshot) async {
    expect(store.state.respondingApprovalIds, contains(id));
    gate.reply.complete(snapshot);
    // Drain the fixture's response microtasks before releasing another gate.
    await Future<void>.delayed(Duration.zero);
    expect(store.state.respondingApprovalIds, isNot(contains(id)));
  }

  Future<void> updateRunningTool() => updateItem(_tool());

  Future<void> updateItem(_Json item) async {
    final before = store.transcriptRevision;
    transport.emitNotification('item/updated', {
      'threadId': 't1',
      'item': item,
    });
    await Future<void>.delayed(Duration.zero);
    expect(store.transcriptRevision, greaterThan(before));
  }

  Future<void> expectBlocked() async {
    final pending = store.state.pendingApprovalById('p')!;
    expect(pending.hasEssentialContext, isFalse);
    expect(pending.argumentsJson, isNull);
    final before = transport.sentMessages.length;
    expect(await store.decideApproval('p', ApprovalDecision.approve), isFalse);
    expect(transport.sentMessages, hasLength(before));
  }

  Future<void> checkRetry({required bool allowed}) async {
    if (allowed) {
      final pending = store.state.pendingApprovalById('p')!;
      expect(pending.hasEssentialContext, isTrue);
      expect(pending.argumentsJson, _args);
    } else {
      await expectBlocked();
    }
    final sent = transport.sentMessages;
    final before = sent.length;
    final decision = allowed ? ApprovalDecision.approve : ApprovalDecision.deny;
    expect(await store.decideApproval('p', decision), isTrue);
    expect(sent, hasLength(before + 1));
    expect(sent.last['method'], 'approval/respond');
    expect(sent.last['params'], {
      'pendingId': 'p',
      'decision': allowed ? 'approve' : 'deny',
    });
  }
}

enum _UpdateTiming { beforeRecovery, afterRecovery, none }

/// Registers the R9–R12 approval recovery regressions.
void registerHardeningStoreR9RecoveryTests() {
  group('R9 — Approval recovery (Store)', () {
    test(
      'partialRecoveryWithTwoVisibleRunningCallsCannotRetryApproval',
      _checkVisibleAmbiguity,
    );
    test(
      'olderPageCannotPromoteToolUpdateBufferedBeforeRecoveryRevocation',
      _checkBufferedUpdates,
    );
    test(
      'unchangedRecoveryCannotInvalidateNewerContradictoryRefresh',
      _checkConcurrentRefresh,
    );
    test('noOpRecoveryOfQCannotMaskRecoveryOfP', _checkConcurrentRecoveries);
  });
  group('R10-M01 — Approval recovery (Store)', () {
    test(
      'olderPageCompletingBeforeRecoveryCannotMaskTargetContradiction',
      _checkOlderPageRecovery,
    );
    test(
      'resolvedQRecoveryCannotMaskLaterPRecoveryContradiction',
      _checkResolvedQRecovery,
    );
  });
  group('R11 — Approval recovery (Store)', () {
    test(
      'laterQRecoveryCannotDiscardEarlierPContradiction',
      _checkCompetingReads,
    );
    test(
      'historicalHydrationDuringRecoveryCannotMaskTargetContradiction',
      _checkHistoricalHydration,
    );
    test(
      'supersededRecoveryCannotReleaseReplacementDecisionGuard',
      _checkReplacementDecision,
    );
  });
  group('R12 — Approval recovery (Store)', () {
    test(
      'partialReadOfQOnlySupersedesCoveredApprovals',
      _checkReadCoverage,
    );
    test(
      'earlierRefreshCannotMaskNewerRecoveryButLiveUpdatesStillWin',
      _checkEarlierRefresh,
    );
  });
}

Future<void> _checkReadCoverage() async {
  final both = _rows(withQ: true);
  final qOnly = both.sublist(2);
  for (final rows in [
    _rows(done: true, withQ: true, qDone: true),
    _rows(arguments: '{"path":"b"}', withQ: true, qDone: true),
  ]) {
    for (final (refresh, window, allowed) in [
      (false, _page(qOnly, hasOlder: true), false),
      (true, _page(qOnly, hasOlder: true), false),
      // Including P's approval row without its preceding tool row still lacks tool-context coverage.
      (false, _page(both.sublist(1), hasOlder: true), false),
      (true, _page(both.sublist(1), hasOlder: true), false),
      (false, _page(both, hasOlder: true), true),
      (true, _page(both, hasOlder: true), true),
      // A full recovery covers P even when only Q is present.
      (false, _page(qOnly), true),
    ]) {
      final fixture = _RecoveryFixture();
      await fixture.connect(withQ: true);
      final p = await fixture.startRecovery('p');
      if (refresh) {
        final gate = fixture.nextRead();
        final refreshing = fixture.store.refreshActiveThread();
        await gate.started;
        gate.reply.complete(window);
        expect(await refreshing, isTrue);
      } else {
        final q = await fixture.startRecovery('q');
        await fixture.finishRecovery(q, 'q', window);
      }
      // The older read also contradicts Q, which the newer window confirmed.
      await fixture.finishRecovery(p, 'p', _page(rows));
      final state = fixture.store.state;
      expect(state.pendingApprovalById('q')!.hasEssentialContext, isTrue);
      await fixture.checkRetry(allowed: allowed);
      fixture.store.dispose();
    }
  }
}

Future<void> _checkEarlierRefresh() async {
  for (final live in [null, ..._rows()]) {
    final fixture = _RecoveryFixture();
    await fixture.connect();
    final store = fixture.store;
    final originalTool = store.state.items.first;
    final refresh = fixture.nextRead();
    final refreshing = store.refreshActiveThread();
    await refresh.started;
    final p = await fixture.startRecovery('p');
    refresh.reply.complete(_page(_rows()));
    expect(await refreshing, isTrue);
    expect(store.state.items.first, isNot(same(originalTool)));
    if (live != null) await fixture.updateItem(live);
    await fixture.finishRecovery(p, 'p', _page(_rows(done: true)));
    await fixture.checkRetry(allowed: live != null);
    store.dispose();
  }
}

Future<void> _checkOlderPageRecovery() async {
  for (final reverse in [false, true]) {
    for (final olderFirst in [true, false]) {
      for (final (rows, allowed) in [
        (_rows(done: true), false),
        (_rows(arguments: '{"path":"b"}'), false),
        (_rows(ambiguous: true), false),
        (_rows(), true),
        // After paging, terminal tools in the same read only apply to P.
        if (olderFirst) (_rows(done: true, withQ: true, qDone: true), false),
      ]) {
        await _raceOlderPage(rows, reverse, olderFirst, allowed: allowed);
      }
    }
    // A page invalidates absence inference, even for an unchanged target.
    await _raceOlderPage([], reverse, true, allowed: true);
    await _raceOlderPage(
      [approvalItemJson(id: 2, pendingId: 'p')],
      reverse,
      true,
      allowed: true,
    );
    // A live replacement supersedes the read even when its fields are equal.
    for (final item in [_tool(), approvalItemJson(id: 2, pendingId: 'p')]) {
      await _raceOlderPage(
        _rows(done: true),
        reverse,
        true,
        allowed: true,
        live: item,
      );
    }
  }
}

Future<void> _raceOlderPage(
  List<_Json> rows,
  bool reverse,
  bool olderFirst, {
  required bool allowed,
  _Json? live,
}) async {
  final fixture = _RecoveryFixture();
  await fixture.connect(hasOlder: true, withQ: true);
  final loading = fixture.store.loadOlder();
  await fixture.older.started;
  final read = await fixture.startRecovery('p', reverse: reverse);
  if (live != null) await fixture.updateItem(live);

  Future<void> finishPage() async {
    fixture.older.reply.complete(
      _page([
        {'type': 'message', 'id': 0, 'role': 'ASSISTANT', 'content': 'Older'},
      ]),
    );
    expect(await loading, isTrue);
  }

  if (olderFirst) await finishPage();
  await fixture.finishRecovery(read, 'p', _page(rows));
  if (!olderFirst) await finishPage();
  expect(fixture.store.state.items.first.id, 0);
  expect(fixture.store.state.isHistoricalItem('t1', 1), !allowed);
  expect(
    fixture.store.state.pendingApprovalById('q')!.hasEssentialContext,
    isTrue,
  );
  await fixture.checkRetry(allowed: allowed);
  fixture.store.dispose();
}

Future<void> _checkResolvedQRecovery() async {
  for (final qFirst in [true, false]) {
    final fixture = _RecoveryFixture();
    await fixture.connect(withQ: true);
    final q = await fixture.startRecovery('q');
    final p = await fixture.startRecovery('p');
    final revision = fixture.store.approvalRevision;
    final qSnapshot = _page(_rows(withQ: true, qStatus: 'DENIED'));
    if (qFirst) {
      await fixture.finishRecovery(q, 'q', qSnapshot);
      expect(fixture.store.approvalRevision, revision + 1);
      expect(fixture.store.state.pendingApprovalById('q'), isNull);
    }
    await fixture.finishRecovery(p, 'p', _page(_rows(withQ: true, done: true)));
    if (!qFirst) {
      await fixture.expectBlocked();
      await fixture.finishRecovery(q, 'q', qSnapshot);
    }
    final state = fixture.store.state;
    expect(
      state.approvalEvidence['q']!.terminalStatus,
      ConfirmationStatus.denied,
    );
    expect(state.approvalEvidence['p']!.toolObservationRevoked, isTrue);
    expect(state.isHistoricalItem('t1', 1), isTrue);
    await fixture.checkRetry(allowed: false);
    fixture.store.dispose();
  }
}

Future<void> _checkVisibleAmbiguity() async {
  for (final reverse in [false, true]) {
    for (final (hasOlder, ambiguous) in [
      (true, true),
      (true, false),
      (false, true),
    ]) {
      final fixture = _RecoveryFixture();
      await fixture.connect();
      final read = await fixture.startRecovery('p', reverse: reverse);
      await fixture.finishRecovery(
        read,
        'p',
        _page(_rows(ambiguous: ambiguous), hasOlder: hasOlder),
      );
      final state = fixture.store.state;
      final evidence = state.approvalEvidence['p']!;
      expect(evidence.ambiguous, ambiguous);
      expect(evidence.toolObservationRevoked, ambiguous);
      expect(evidence.reverseContextInvalidated, ambiguous);
      expect(evidence.staleTranscriptBlocked, ambiguous);
      expect(state.isHistoricalItem('t1', 1), ambiguous);
      expect(state.pendingApprovalById('p')!.contextAmbiguous, ambiguous);
      if (ambiguous) {
        expect(evidence.observedToolItemId, isNull);
        expect(evidence.observedArguments, isNull);
        await fixture.expectBlocked();
        // Clearing the tool's historical marker cannot fix a stale prefix.
        await fixture.updateRunningTool();
        expect(fixture.store.state.isHistoricalItem('t1', 1), isFalse);
      }
      await fixture.checkRetry(allowed: !ambiguous);
      fixture.store.dispose();
    }
  }
}

Future<void> _checkBufferedUpdates() async {
  for (final reverse in [false, true]) {
    for (final timing in _UpdateTiming.values) {
      final fixture = _RecoveryFixture();
      await fixture.connect(hasOlder: true);
      final loading = fixture.store.loadOlder();
      await fixture.older.started;
      if (timing == _UpdateTiming.beforeRecovery) {
        await fixture.updateRunningTool();
      }
      final read = await fixture.startRecovery('p', reverse: reverse);
      await fixture.finishRecovery(read, 'p', _page(_rows(done: true)));
      expect(fixture.store.state.isHistoricalItem('t1', 1), isTrue);
      expect(
        fixture.store.state.pendingApprovalById('p')!.hasEssentialContext,
        isFalse,
      );

      final fresh = timing == _UpdateTiming.afterRecovery;
      if (fresh) await fixture.updateRunningTool();
      expect(fixture.store.state.isHistoricalItem('t1', 1), !fresh);
      fixture.older.reply.complete(
        _page([
          {'type': 'message', 'id': 0, 'role': 'ASSISTANT', 'content': 'Older'},
        ]),
      );
      expect(await loading, isTrue);
      final state = fixture.store.state;
      expect(
        state.items.whereType<ToolCallItem>().single.status,
        ToolCallStatus.running,
      );
      expect(state.isHistoricalItem('t1', 1), !fresh);
      expect(state.approvalEvidence['p']!.toolObservationRevoked, !fresh);
      expect(state.approvalEvidence['p']!.reverseContextInvalidated, isTrue);
      await fixture.checkRetry(allowed: fresh);
      fixture.store.dispose();
    }
  }
}

Future<void> _checkConcurrentRefresh() async {
  for (final recoveryFirst in [true, false]) {
    final fixture = _RecoveryFixture();
    await fixture.connect();
    final recovery = await fixture.startRecovery('p');
    final refresh = fixture.nextRead();
    final refreshing = fixture.store.refreshActiveThread();
    await refresh.started;
    Future<void> finishUnchangedRecovery() async {
      final before = fixture.store.approvalRevision;
      await fixture.finishRecovery(recovery, 'p', _page(_rows()));
      expect(fixture.store.approvalRevision, before);
    }

    if (recoveryFirst) await finishUnchangedRecovery();
    refresh.reply.complete(_page(_rows(done: true)));
    expect(await refreshing, isTrue);
    if (!recoveryFirst) await finishUnchangedRecovery();
    expect(
      fixture.store.state.items.whereType<ToolCallItem>().single.status,
      ToolCallStatus.done,
    );
    expect(
      fixture.store.state.approvalEvidence['p']!.toolObservationRevoked,
      isTrue,
    );
    await fixture.checkRetry(allowed: false);
    fixture.store.dispose();
  }

  // A real revocation must still invalidate an older RUNNING refresh.
  final fixture = _RecoveryFixture();
  await fixture.connect();
  final refresh = fixture.nextRead();
  final refreshing = fixture.store.refreshActiveThread();
  await refresh.started;
  final revision = fixture.store.approvalRevision;
  final recovery = await fixture.startRecovery('p');
  await fixture.finishRecovery(recovery, 'p', _page(_rows(done: true)));
  expect(fixture.store.approvalRevision, greaterThan(revision));
  refresh.reply.complete(_page(_rows()));
  expect(await refreshing, isTrue);
  expect(fixture.store.state.isHistoricalItem('t1', 1), isTrue);
  await fixture.checkRetry(allowed: false);
  fixture.store.dispose();
}

Future<void> _checkConcurrentRecoveries() async {
  for (final (qFirst, staleQDone) in [
    (true, false),
    (false, false),
    (false, true),
  ]) {
    final fixture = _RecoveryFixture();
    await fixture.connect(withQ: true);
    final q = await fixture.startRecovery('q');
    final p = await fixture.startRecovery('p');
    final revision = fixture.store.approvalRevision;
    final qSnapshot = _page(_rows(withQ: true, qDone: staleQDone));
    if (qFirst) {
      await fixture.finishRecovery(q, 'q', qSnapshot);
      expect(fixture.store.approvalRevision, revision);
    }
    await fixture.finishRecovery(p, 'p', _page(_rows(withQ: true, done: true)));
    expect(fixture.store.approvalRevision, greaterThan(revision));
    // A late Q snapshot, even one contradicting Q, predates P's revocation.
    if (!qFirst) await fixture.finishRecovery(q, 'q', qSnapshot);
    expect(fixture.store.approvalRevision, revision + 1);
    final state = fixture.store.state;
    expect(state.isHistoricalItem('t1', 1), isTrue);
    expect(state.approvalEvidence['p']!.toolObservationRevoked, isTrue);
    expect(state.pendingApprovalById('q')!.hasEssentialContext, isTrue);
    await fixture.checkRetry(allowed: false);
    fixture.store.dispose();
  }
}

enum _Competitor { recovery, failedRecovery, failedRefresh }

Future<void> _checkCompetingReads() async {
  for (final pStartsFirst in [true, false]) {
    for (final pFinishesFirst in [true, false]) {
      for (final competitor in _Competitor.values) {
        for (final (rows, allowed) in [
          (_rows(withQ: true, arguments: '{"path":"b"}'), false),
          (_rows(withQ: true, ambiguous: true), false),
          (_rows(withQ: true), true),
        ]) {
          await _raceCompetingRead(
            competitor,
            _page(rows),
            pStartsFirst: pStartsFirst,
            pFinishesFirst: pFinishesFirst,
            allowed: allowed,
          );
        }
      }
    }
  }

  // A newer compatible read supersedes the older one even without a revision bump.
  for (final refresh in [false, true]) {
    final fixture = _RecoveryFixture();
    await fixture.connect(withQ: true);
    final p = await fixture.startRecovery('p');
    final compatible = _page(_rows(withQ: true));
    if (refresh) {
      final gate = fixture.nextRead();
      final refreshing = fixture.store.refreshActiveThread();
      await gate.started;
      gate.reply.complete(compatible);
      expect(await refreshing, isTrue);
    } else {
      final q = await fixture.startRecovery('q');
      await fixture.finishRecovery(q, 'q', compatible);
    }
    await fixture.finishRecovery(p, 'p', _page(_rows(ambiguous: true)));
    await fixture.checkRetry(allowed: true);
    fixture.store.dispose();
  }
}

Future<void> _raceCompetingRead(
  _Competitor competitor,
  _Json snapshot, {
  required bool pStartsFirst,
  required bool pFinishesFirst,
  required bool allowed,
}) async {
  final fixture = _RecoveryFixture();
  await fixture.connect(withQ: true);
  final store = fixture.store;
  late final _ReadGate p;
  if (pStartsFirst) p = await fixture.startRecovery('p');
  final refresh = competitor == _Competitor.failedRefresh;
  final other = refresh ? fixture.nextRead() : await fixture.startRecovery('q');
  final refreshing = refresh ? store.refreshActiveThread() : null;
  await other.started;
  if (!pStartsFirst) p = await fixture.startRecovery('p');

  if (pFinishesFirst) {
    await fixture.finishRecovery(p, 'p', snapshot);
    expect(store.state.pendingApprovalById('p')!.hasEssentialContext, allowed);
  }
  if (competitor == _Competitor.recovery) {
    await fixture.finishRecovery(other, 'q', snapshot);
    expect(store.state.pendingApprovalById('p')!.hasEssentialContext, allowed);
  } else {
    other.reply.completeError(StateError('competing read failed'));
    if (refreshing != null) {
      expect(await refreshing, isFalse);
    } else {
      await Future<void>.delayed(Duration.zero);
      expect(store.state.respondingApprovalIds, isNot(contains('q')));
    }
  }
  if (!pFinishesFirst) await fixture.finishRecovery(p, 'p', snapshot);
  expect(store.state.pendingApprovalById('q')!.hasEssentialContext, isTrue);
  await fixture.checkRetry(allowed: allowed);
  store.dispose();
}

Future<void> _checkHistoricalHydration() async {
  for (final reverse in [false, true]) {
    for (final offWindow in [true, false]) {
      for (final (rows, allowed) in [
        (_rows(done: true), false),
        (_rows(arguments: '{"path":"b"}'), false),
        (_rows(ambiguous: true), false),
        (_rows(), true),
      ]) {
        await _hydrateDuringRecovery(
          reverse: reverse,
          offWindow: offWindow,
          rows: rows,
          allowed: allowed,
        );
      }
      // Replacing either live row, even with identical fields, wins over the read.
      for (final live in _rows()) {
        await _hydrateDuringRecovery(
          reverse: reverse,
          offWindow: offWindow,
          rows: _rows(done: true),
          allowed: true,
          live: live,
        );
      }
    }
  }
}

Future<void> _hydrateDuringRecovery({
  required bool reverse,
  required bool offWindow,
  required List<_Json> rows,
  required bool allowed,
  _Json? live,
}) async {
  final fixture = _RecoveryFixture();
  await fixture.connect(hasOlder: true);
  final store = fixture.store;
  if (offWindow) {
    final gate = fixture.nextRead();
    final refreshing = store.refreshActiveThread();
    await gate.started;
    gate.reply.complete(
      _page([
        {'type': 'message', 'id': 9, 'role': 'ASSISTANT', 'content': 'Recent'},
      ], hasOlder: true),
    );
    expect(await refreshing, isTrue);
    expect(store.state.retainedPendingApprovals, contains('p'));
  }
  final p = await fixture.startRecovery('p', reverse: reverse);
  final evidence = store.state.approvalEvidence['p'];
  final loading = store.loadOlder();
  await fixture.older.started;
  final history = offWindow
      ? _rows()
      : [approvalItemJson(id: -3, pendingId: 'p')];
  fixture.older.reply.complete(_page(history));
  expect(await loading, isTrue);
  expect(store.state.historicalItemIdsForThread('t1'), offWindow ? {1, 2} : {-3});
  expect(store.state.approvalEvidence['p'], evidence);
  expect(store.state.hasLivePendingApprovalRow('p'), !offWindow);
  if (live != null) await fixture.updateItem(live);
  await fixture.finishRecovery(p, 'p', _page(rows));
  expect(store.state.approvalEvidence['p']!.toolObservationRevoked, !allowed);
  await fixture.checkRetry(allowed: allowed);
  store.dispose();
}

Future<void> _checkReplacementDecision() async {
  for (final reverse in [false, true]) {
    for (final result in ['pending', 'failure', 'terminal']) {
      final fixture = _RecoveryFixture();
      final ephemeral = [_tool(), approvalItemJson(id: -3, pendingId: 'p')];
      await fixture.connect(items: ephemeral);
      final store = fixture.store;
      final a = await fixture.startRecovery('p', reverse: reverse, itemId: -3);
      fixture.transport.emitNotification('item/removed', {
        'threadId': 't1',
        'itemId': -3,
      });
      await Future<void>.delayed(Duration.zero);
      expect(store.state.isApprovalSuspended('p'), isTrue);
      expect(store.state.respondingApprovalIds, isEmpty);
      await fixture.updateItem(approvalItemJson(id: 2, pendingId: 'p'));
      expect(store.state.pendingApprovalById('p')!.itemId, 2);
      final b = await fixture.startRecovery('p', reverse: reverse);

      if (result == 'failure') {
        a.reply.completeError(StateError('superseded read failed'));
      } else if (result == 'terminal') {
        a.reply.complete(_page([
          approvalItemJson(id: -3, pendingId: 'p', status: 'DENIED'),
        ]));
      } else {
        a.reply.complete(_page(ephemeral));
      }
      await Future<void>.delayed(Duration.zero);
      expect(store.lastActionError, isNull);
      if (result == 'terminal') {
        expect(store.state.isApprovalTerminal('p'), isTrue);
        expect(store.state.respondingApprovalIds, isEmpty);
        b.reply.complete(_page(_rows()));
        await Future<void>.delayed(Duration.zero);
        expect(store.state.pendingApprovalById('p'), isNull);
      } else {
        await _checkGuardWhileOutstanding(fixture, b);
      }
      store.dispose();
    }
  }
}

Future<void> _checkGuardWhileOutstanding(_RecoveryFixture fixture, _ReadGate b) async {
  final store = fixture.store;
  expect(store.state.respondingApprovalIds, contains('p'));
  expect(store.state.pendingApprovalById('p')!.hasEssentialContext, isTrue);
  final before = fixture.transport.sentMessages.length;
  expect(await store.decideApproval('p', ApprovalDecision.approve), isFalse);
  expect(await store.decideApproval('p', ApprovalDecision.deny), isFalse);
  expect(fixture.transport.sentMessages, hasLength(before));
  await fixture.finishRecovery(b, 'p', _page(_rows()));
  expect(store.lastActionError, contains('please retry'));
  await fixture.checkRetry(allowed: true);
}
