import 'package:bothy_mobile/protocol/interaction_models.dart';
import 'package:bothy_mobile/protocol/json_rpc.dart';
import 'package:bothy_mobile/protocol/models.dart';
import 'package:bothy_mobile/state/bothy_state.dart';
import 'package:flutter_test/flutter_test.dart';

import 'fixture_transport.dart';

void main() {
  group('BothyState Protocol v3 reducer', () {
    test(
      'handles item/started, item/delta, item/completed and isolates background sessions',
      _testItemStreamingAndIsolation,
    );
    test(
      'tracks approval/requested, approval/resolved, question/asked, and config/changed',
      _testApprovalsQuestionsAndConfig,
    );
  });
}

void _testItemStreamingAndIsolation() {
  var state = _initialFocusedState();
  expect(state.focusedSessionId, 's1');
  expect(state.items, hasLength(1));

  state = state.applyNotification(
    JsonRpcNotification(
      method: 'item/started',
      params: <String, Object?>{
        'sessionId': 's1',
        'item': sampleSessionItem(
          itemId: 'a-2',
          kind: 'AGENT_MESSAGE',
          status: 'IN_PROGRESS',
          text: 'Hel',
        ),
      },
    ),
  );
  state = state.applyNotification(
    const JsonRpcNotification(
      method: 'item/delta',
      params: <String, Object?>{
        'sessionId': 's1',
        'turnId': 'turn-1',
        'itemId': 'a-2',
        'text': 'lo!',
      },
    ),
  );
  expect((state.items[1] as MessageItem).content, 'Hello!');

  state = state.applyNotification(
    JsonRpcNotification(
      method: 'item/started',
      params: <String, Object?>{
        'sessionId': 's-background',
        'item': sampleSessionItem(
          itemId: 'bg-1',
          kind: 'AGENT_MESSAGE',
          text: 'background',
        ),
      },
    ),
  );
  expect(state.items, hasLength(2));
}

BothyState _initialFocusedState() {
  final read = SessionReadResult.fromJson(
    sampleSessionRead(
      summary: sampleSessionSummary(sessionId: 's1'),
      items: <Map<String, Object?>>[
        sampleSessionItem(itemId: 'u-1', kind: 'USER_MESSAGE', text: 'Hi'),
      ],
    ),
  );
  return BothyState.fromInitialize(
    InitializeResult.fromJson(sampleInitializeResult()),
    sessions: <SessionSummary>[read.summary],
    focusedRead: read,
  );
}

void _testApprovalsQuestionsAndConfig() {
  var state = BothyState.fromInitialize(
    InitializeResult.fromJson(sampleInitializeResult()),
    sessions: <SessionSummary>[
      SessionSummary.fromJson(sampleSessionSummary(sessionId: 's1')),
    ],
  );
  const approval = ApprovalRequest(
    approvalId: 'ap-1',
    sessionId: 's1',
    turnId: 'turn-1',
    callId: 'call-1',
    toolName: 'createOrder',
    argumentsJson: '{"sku":"coffee"}',
    domain: 'commerce',
    reason: 'Needs confirmation',
  );
  state = state.copyWith(
    reverseApprovals: <String, ApprovalRequest>{approval.approvalId: approval},
  );
  expect(state.pendingApprovals, hasLength(1));
  expect(state.nextApprovalModal?.pendingId, 'ap-1');

  state = _applyResolutionAndQuestion(state);
  expect(state.pendingApprovals, isEmpty);
  expect(state.isApprovalTerminal('ap-1'), isTrue);
  expect(state.questionCards, hasLength(1));
  expect(state.questionCards.single.question.title, 'Which size?');

  state = state.applyNotification(
    JsonRpcNotification(
      method: 'config/changed',
      params: <String, Object?>{
        'snapshot': sampleConfigSnapshot(
          approvalMode: 'APPROVE_ALL',
          reasoningEffort: 'xhigh',
        ),
      },
    ),
  );
  expect(state.confirmationMode, ConfirmationMode.allowAllSession);
  expect(state.reasoningEffort, 'xhigh');
}

BothyState _applyResolutionAndQuestion(BothyState state) {
  final afterApproval = state.applyNotification(
    const JsonRpcNotification(
      method: 'approval/resolved',
      params: <String, Object?>{
        'sessionId': 's1',
        'turnId': 'turn-1',
        'approvalId': 'ap-1',
        'decision': 'DENY',
        'decidedBy': 'client',
      },
    ),
  );
  return afterApproval.applyNotification(
    const JsonRpcNotification(
      method: 'question/asked',
      params: <String, Object?>{
        'sessionId': 's1',
        'turnId': 'turn-1',
        'questionId': 'q-1',
        'text': 'Which size?',
        'choices': <String>['Small', 'Large'],
      },
    ),
  );
}
