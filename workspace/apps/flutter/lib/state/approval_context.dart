import '../protocol/models.dart';
import 'approval_json.dart';

export 'approval_json.dart' show formatLosslessJson, tryParseLosslessJson;

const Object _kUnset = Object();

ConfirmationStatus? _mergeTerminalStatus(
  ConfirmationStatus? current,
  ConfirmationStatus? incoming,
) {
  if (current != null && current != ConfirmationStatus.pending) {
    return current;
  }
  if (incoming != null && incoming != ConfirmationStatus.pending) {
    return incoming;
  }
  return null;
}

/// Immutable, connection-generation-scoped safety evidence for one approval
/// identity (`pendingId`), strictly separated from live actionability and
/// reverse-RPC responder ownership.
///
/// Survives transcript pagination and thread focus switches; pruned only on
/// connection generation change or definitive thread deletion.
class ApprovalEvidence {
  const ApprovalEvidence({
    required this.pendingId,
    this.threadId = '',
    this.anchorItemId,
    this.anchorIsLive = false,
    this.observedToolCallId = '',
    this.observedToolName = '',
    this.observedArguments,
    this.observedDescription,
    this.observedDomain = '',
    this.observedRiskLevel,
    this.ambiguous = false,
    this.suspended = false,
    this.terminal = false,
    this.terminalStatus,
  });

  final String pendingId;
  final String threadId;
  final int? anchorItemId;
  final bool anchorIsLive;
  final String observedToolCallId;
  final String observedToolName;
  final String? observedArguments;
  final String? observedDescription;
  final String observedDomain;
  final String? observedRiskLevel;
  final bool ambiguous;
  final bool suspended;
  final bool terminal;
  final ConfirmationStatus? terminalStatus;

  /// Effective authoritative live anchor ID, or `null` if no live anchor has
  /// been established in this connection generation.
  int? get liveAnchorItemId => anchorIsLive ? anchorItemId : null;

  bool get hasObservedContext =>
      observedToolCallId.trim().isNotEmpty ||
      observedToolName.trim().isNotEmpty ||
      hasValidApprovalArguments(observedArguments);

  /// Returns an updated copy while keeping [terminal] and [terminalStatus]
  /// strictly monotonic and allowing nullable fields to be explicitly erased
  /// via `null` or [clearObservedTool].
  ApprovalEvidence copyWith({
    String? threadId,
    Object? anchorItemId = _kUnset,
    bool? anchorIsLive,
    bool clearObservedTool = false,
    String? observedToolCallId,
    String? observedToolName,
    Object? observedArguments = _kUnset,
    Object? observedDescription = _kUnset,
    String? observedDomain,
    Object? observedRiskLevel = _kUnset,
    bool? ambiguous,
    bool? suspended,
    bool? terminal,
    Object? terminalStatus = _kUnset,
  }) {
    final incomingStatus = identical(terminalStatus, _kUnset)
        ? null
        : terminalStatus as ConfirmationStatus?;
    final nextTerminalStatus =
        _mergeTerminalStatus(this.terminalStatus, incomingStatus);
    final nextTerminal =
        this.terminal || (terminal ?? false) || nextTerminalStatus != null;
    final nextAnchorItemId = identical(anchorItemId, _kUnset)
        ? this.anchorItemId
        : anchorItemId as int?;
    final nextObservedToolCallId =
        observedToolCallId ?? (clearObservedTool ? '' : this.observedToolCallId);
    final nextObservedToolName =
        observedToolName ?? (clearObservedTool ? '' : this.observedToolName);
    final nextObservedArguments = identical(observedArguments, _kUnset)
        ? (clearObservedTool ? null : this.observedArguments)
        : observedArguments as String?;
    final nextObservedDescription = identical(observedDescription, _kUnset)
        ? this.observedDescription
        : observedDescription as String?;
    final nextObservedRiskLevel = identical(observedRiskLevel, _kUnset)
        ? this.observedRiskLevel
        : observedRiskLevel as String?;

    return ApprovalEvidence(
      pendingId: pendingId,
      threadId: (threadId != null && threadId.isNotEmpty)
          ? threadId
          : this.threadId,
      anchorItemId: nextAnchorItemId,
      anchorIsLive: anchorIsLive ?? this.anchorIsLive,
      observedToolCallId: nextObservedToolCallId,
      observedToolName: nextObservedToolName,
      observedArguments: nextObservedArguments,
      observedDescription: nextObservedDescription,
      observedDomain: (observedDomain != null && observedDomain.isNotEmpty)
          ? observedDomain
          : this.observedDomain,
      observedRiskLevel: nextObservedRiskLevel,
      ambiguous: nextTerminal ? false : (ambiguous ?? this.ambiguous),
      suspended: nextTerminal ? false : (suspended ?? this.suspended),
      terminal: nextTerminal,
      terminalStatus: nextTerminalStatus,
    );
  }

  /// Atomically replaces correlated tool identity and arguments as one coherent
  /// unit so prior arguments can never leak across tool changes.
  ApprovalEvidence withObservedTool({
    required String toolCallId,
    required String toolName,
    required String? argumentsJson,
  }) =>
      copyWith(
        clearObservedTool: true,
        observedToolCallId: toolCallId,
        observedToolName: toolName,
        observedArguments:
            hasValidApprovalArguments(argumentsJson) ? argumentsJson : null,
      );

  ApprovalEvidence markTerminal({
    String? threadId,
    int? anchorItemId,
    ConfirmationStatus? status,
  }) =>
      copyWith(
        threadId: threadId,
        anchorItemId: anchorItemId ?? this.anchorItemId,
        terminal: true,
        terminalStatus: status,
        suspended: false,
        ambiguous: false,
      );

  @override
  bool operator ==(Object other) =>
      identical(this, other) ||
      other is ApprovalEvidence &&
          other.pendingId == pendingId &&
          other.threadId == threadId &&
          other.anchorItemId == anchorItemId &&
          other.anchorIsLive == anchorIsLive &&
          other.observedToolCallId == observedToolCallId &&
          other.observedToolName == observedToolName &&
          other.observedArguments == observedArguments &&
          other.observedDescription == observedDescription &&
          other.observedDomain == observedDomain &&
          other.observedRiskLevel == observedRiskLevel &&
          other.ambiguous == ambiguous &&
          other.suspended == suspended &&
          other.terminal == terminal &&
          other.terminalStatus == terminalStatus;

  @override
  int get hashCode => Object.hash(
        pendingId,
        threadId,
        anchorItemId,
        anchorIsLive,
        observedToolCallId,
        observedToolName,
        observedArguments,
        observedDescription,
        observedDomain,
        observedRiskLevel,
        ambiguous,
        suspended,
        terminal,
        terminalStatus,
      );
}

/// Unified pending tool approval reconciled from reverse RPC `approval/request`
/// and/or pending transcript `ApprovalItem` rows (with strictly anchored preceding
/// `ToolCallItem` context).
class PendingApproval {
  const PendingApproval({
    required this.pendingId,
    required this.threadId,
    required this.itemId,
    required this.mode,
    this.domain = '',
    this.toolCallId = '',
    this.toolName = '',
    this.argumentsJson,
    this.alwaysAsk = false,
    this.fromReverseRpc = false,
    this.contextAmbiguous = false,
  });

  final String pendingId;
  final String threadId;
  final int itemId;
  final String domain;
  final ConfirmationMode mode;
  final String toolCallId;
  final String toolName;
  final String? argumentsJson;
  final bool alwaysAsk;
  final bool fromReverseRpc;
  final bool contextAmbiguous;

  /// True when unambiguous tool identity AND explicit arguments (e.g. `"{}"` for
  /// zero-argument tools) are known so the user can make an informed approval.
  bool get hasEssentialContext =>
      !contextAmbiguous &&
      toolName.trim().isNotEmpty &&
      hasValidApprovalArguments(argumentsJson);
}

/// Preceding `ToolCallItem` correlation result for an anchored transcript approval row.
class ToolCallCorrelation {
  const ToolCallCorrelation({
    this.matched,
    this.ambiguous = false,
    this.turnBoundaryReached = false,
  });

  final ToolCallItem? matched;
  final bool ambiguous;
  final bool turnBoundaryReached;
}

/// Returns true only when [argumentsJson] contains non-blank, non-null argument content.
///
/// Legitimate zero-argument tools must explicitly provide `"{}"`.
bool hasValidApprovalArguments(String? argumentsJson) {
  if (argumentsJson == null) return false;
  final trimmed = argumentsJson.trim();
  return trimmed.isNotEmpty && trimmed != 'null';
}

/// Compares two non-empty argument payloads losslessly as JSON (preserving exact
/// arbitrary-precision numeric equality without IEEE-754 rounding, while ignoring
/// whitespace and object key ordering), falling back to trimmed string equality.
bool approvalArgumentsEqual(String a, String b) {
  final trimA = a.trim();
  final trimB = b.trim();
  if (trimA == trimB) return true;
  final parsedA = tryParseLosslessJson(trimA);
  final parsedB = tryParseLosslessJson(trimB);
  if (parsedA == null || parsedB == null) return false;
  return parsedA == parsedB;
}

/// Chooses the authoritative anchor index for [pendingId] in [threadItems].
///
/// Prioritizes live rows (non-historical, and matching [liveAnchorItemId] first)
/// over historical rows. When [liveAnchorItemId] is known and off-window, never
/// falls back to a historical duplicate row (returns `-1`).
int findApprovalAnchorIndex(
  List<ConversationItem>? threadItems,
  String pendingId, {
  Set<int> historicalItemIds = const <int>{},
  int? liveAnchorItemId,
}) {
  if (threadItems == null) return -1;

  bool isLiveRow(ConversationItem i) => !historicalItemIds.contains(i.id);

  // 1. Authoritative durable live anchor ID FIRST.
  if (liveAnchorItemId != null && liveAnchorItemId > 0) {
    final durableLiveById = threadItems.lastIndexWhere(
      (ConversationItem i) =>
          i is ApprovalItem &&
          i.pendingId == pendingId &&
          i.status == ConfirmationStatus.pending &&
          i.id == liveAnchorItemId,
    );
    if (durableLiveById >= 0) return durableLiveById;
  }

  // 2. Non-historical durable pending row (id > 0).
  final liveDurablePending = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending &&
        i.id > 0 &&
        isLiveRow(i),
  );
  if (liveDurablePending >= 0) return liveDurablePending;

  // 3. Authoritative live anchor ID (ephemeral or preserved live anchor).
  if (liveAnchorItemId != null) {
    final liveById = threadItems.lastIndexWhere(
      (ConversationItem i) =>
          i is ApprovalItem &&
          i.pendingId == pendingId &&
          i.status == ConfirmationStatus.pending &&
          i.id == liveAnchorItemId,
    );
    if (liveById >= 0) return liveById;
  }

  // 4. Non-historical ephemeral pending row (id <= 0).
  final livePending = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending &&
        isLiveRow(i),
  );
  if (livePending >= 0) return livePending;

  // 5. Known live anchor exists (currently off-window): never adopt a historical duplicate.
  if (liveAnchorItemId != null) return -1;

  // 6. Fallback when no live anchor exists: historical rows (durable before ephemeral).
  final durablePendingIndex = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending &&
        i.id > 0,
  );
  if (durablePendingIndex >= 0) return durablePendingIndex;
  final pendingIndex = threadItems.lastIndexWhere(
    (ConversationItem i) =>
        i is ApprovalItem &&
        i.pendingId == pendingId &&
        i.status == ConfirmationStatus.pending,
  );
  if (pendingIndex >= 0) return pendingIndex;
  return threadItems.lastIndexWhere(
    (ConversationItem i) => i is ApprovalItem && i.pendingId == pendingId,
  );
}

/// Reconciles an incoming approval's tool identity & arguments against retained
/// [evidence], merging missing fields ONLY when tool call ID, tool name, and
/// non-empty arguments are mutually compatible.
({
  String toolCallId,
  String toolName,
  String? argumentsJson,
  String domain,
  bool conflict,
}) reconcileApprovalWithEvidence({
  required String toolCallId,
  required String toolName,
  required String? argumentsJson,
  required String domain,
  required ApprovalEvidence? evidence,
}) {
  if (evidence == null) {
    return (
      toolCallId: toolCallId,
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: domain,
      conflict: false,
    );
  }
  var nextCallId = toolCallId;
  var nextTool = toolName;
  var nextArgs = argumentsJson;
  final nextDomain = domain.trim().isNotEmpty
      ? domain
      : (evidence.observedDomain.trim().isNotEmpty
          ? evidence.observedDomain
          : domain);
  var conflict = false;

  final revCallId = nextCallId.trim();
  final obsCallId = evidence.observedToolCallId.trim();
  final revTool = nextTool.trim();
  final obsTool = evidence.observedToolName.trim();
  final revHasArgs = hasValidApprovalArguments(nextArgs);
  final obsHasArgs = hasValidApprovalArguments(evidence.observedArguments);

  if (obsCallId.isNotEmpty && revCallId.isNotEmpty && revCallId != obsCallId) {
    conflict = true;
  }
  if (obsTool.isNotEmpty && revTool.isNotEmpty && revTool != obsTool) {
    conflict = true;
  }
  if (obsHasArgs &&
      revHasArgs &&
      !approvalArgumentsEqual(nextArgs!, evidence.observedArguments!)) {
    conflict = true;
  }
  if (!conflict) {
    if (revCallId.isEmpty && obsCallId.isNotEmpty) {
      nextCallId = evidence.observedToolCallId;
    }
    if (revTool.isEmpty && obsTool.isNotEmpty) {
      nextTool = evidence.observedToolName;
    }
    if (!revHasArgs && obsHasArgs) {
      nextArgs = evidence.observedArguments;
    }
  }
  return (
    toolCallId: nextCallId,
    toolName: nextTool,
    argumentsJson: nextArgs,
    domain: nextDomain,
    conflict: conflict,
  );
}

/// Pure, single-source approval context resolver shared by `BothyState`,
/// `BothyStore.decideApproval()`, and `ApprovalSheet`.
///
/// Resolves correlation against the authoritative live anchor FIRST (never
/// letting historical duplicates replace a known live anchor or clear its
/// ambiguity), checks toolCallId / toolName / lossless JSON argument conflicts,
/// and clears latched ambiguity ONLY on a non-historical anchor with a complete
/// unambiguous turn prefix (`!hasOlder || turnBoundaryReached`).
PendingApproval resolveApprovalContext({
  required String pendingId,
  required String threadId,
  required int itemId,
  required String domain,
  required ConfirmationMode mode,
  required bool alwaysAsk,
  required bool fromReverseRpc,
  String reverseToolName = '',
  String? reverseArgumentsJson,
  List<ConversationItem>? threadItems,
  Set<int> historicalItemIds = const <int>{},
  int? explicitApprovalIndex,
  bool priorContextAmbiguous = false,
  ApprovalEvidence? priorEvidence,
  bool hasOlder = false,
}) {
  final priorAmbiguous =
      priorContextAmbiguous || (priorEvidence?.ambiguous ?? false);
  final approvalIndex = explicitApprovalIndex ??
      findApprovalAnchorIndex(
        threadItems,
        pendingId,
        historicalItemIds: historicalItemIds,
        liveAnchorItemId: priorEvidence?.liveAnchorItemId,
      );
  final hasVisibleAnchor = threadItems != null &&
      approvalIndex >= 0 &&
      approvalIndex < threadItems.length;
  final anchorIsHistorical =
      hasVisibleAnchor && historicalItemIds.contains(threadItems[approvalIndex].id);
  final effectiveItemId = hasVisibleAnchor
      ? threadItems[approvalIndex].id
      : (priorEvidence?.anchorItemId ?? itemId);

  if (!fromReverseRpc) {
    final correlation = hasVisibleAnchor
        ? correlatePrecedingToolCall(threadItems, approvalIndex: approvalIndex)
        : const ToolCallCorrelation();
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    var toolCallId = correlation.matched?.toolCallId ?? '';
    var toolName = correlation.matched?.toolName ?? '';
    var argumentsJson = correlation.matched?.argumentsJson;
    var effectiveDomain = domain;
    var computedAmbiguous = correlation.ambiguous;

    if (!computedAmbiguous && !prefixComplete && priorEvidence != null) {
      if (correlation.matched != null) {
        final merged = reconcileApprovalWithEvidence(
          toolCallId: toolCallId,
          toolName: toolName,
          argumentsJson: argumentsJson,
          domain: effectiveDomain,
          evidence: priorEvidence,
        );
        computedAmbiguous = merged.conflict;
        toolCallId = merged.toolCallId;
        toolName = merged.toolName;
        argumentsJson = merged.argumentsJson;
        effectiveDomain = merged.domain;
      } else if (!priorAmbiguous && priorEvidence.hasObservedContext) {
        toolCallId = priorEvidence.observedToolCallId;
        toolName = priorEvidence.observedToolName;
        argumentsJson = priorEvidence.observedArguments;
        if (effectiveDomain.trim().isEmpty &&
            priorEvidence.observedDomain.trim().isNotEmpty) {
          effectiveDomain = priorEvidence.observedDomain;
        }
      }
    }

    final canClearPrior = hasVisibleAnchor &&
        !anchorIsHistorical &&
        !computedAmbiguous &&
        correlation.matched != null &&
        prefixComplete;
    final contextAmbiguous =
        computedAmbiguous || (priorAmbiguous && !canClearPrior);
    return PendingApproval(
      pendingId: pendingId,
      threadId: threadId,
      itemId: effectiveItemId,
      domain: effectiveDomain,
      mode: mode,
      toolCallId: contextAmbiguous ? '' : toolCallId,
      toolName: contextAmbiguous ? '' : toolName,
      argumentsJson: contextAmbiguous ? null : argumentsJson,
      alwaysAsk: alwaysAsk,
      fromReverseRpc: false,
      contextAmbiguous: contextAmbiguous,
    );
  }

  var toolCallId = '';
  var toolName = reverseToolName;
  var argumentsJson = reverseArgumentsJson;
  var effectiveDomain = domain;
  var computedAmbiguous = false;
  var canClearPrior = false;

  if (hasVisibleAnchor) {
    final correlation = correlatePrecedingToolCall(
      threadItems,
      approvalIndex: approvalIndex,
    );
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    if (correlation.ambiguous) {
      computedAmbiguous = true;
    } else if (correlation.matched != null) {
      final matched = correlation.matched!;
      toolCallId = matched.toolCallId;
      final revTool = toolName.trim();
      final matchedTool = matched.toolName.trim();
      final revHasArgs = hasValidApprovalArguments(argumentsJson);
      final matchedHasArgs = hasValidApprovalArguments(matched.argumentsJson);

      if (revTool.isEmpty) {
        toolName = matched.toolName;
        if (!revHasArgs) {
          argumentsJson = matched.argumentsJson;
        } else if (matchedHasArgs &&
            !approvalArgumentsEqual(argumentsJson!, matched.argumentsJson!)) {
          computedAmbiguous = true;
        }
      } else if (matchedTool.isNotEmpty && matchedTool != revTool) {
        computedAmbiguous = true;
      } else if (!revHasArgs) {
        argumentsJson = matched.argumentsJson;
      } else if (matchedHasArgs &&
          !approvalArgumentsEqual(argumentsJson!, matched.argumentsJson!)) {
        computedAmbiguous = true;
      }
      if (!computedAmbiguous && !prefixComplete && priorEvidence != null) {
        final merged = reconcileApprovalWithEvidence(
          toolCallId: toolCallId,
          toolName: toolName,
          argumentsJson: argumentsJson,
          domain: effectiveDomain,
          evidence: priorEvidence,
        );
        if (merged.conflict) {
          computedAmbiguous = true;
        } else {
          toolCallId = merged.toolCallId;
          toolName = merged.toolName;
          argumentsJson = merged.argumentsJson;
          effectiveDomain = merged.domain;
        }
      }
      if (!computedAmbiguous && prefixComplete && !anchorIsHistorical) {
        canClearPrior = true;
      }
    } else if (priorEvidence != null) {
      final merged = reconcileApprovalWithEvidence(
        toolCallId: toolCallId,
        toolName: toolName,
        argumentsJson: argumentsJson,
        domain: effectiveDomain,
        evidence: priorEvidence,
      );
      if (merged.conflict) {
        computedAmbiguous = true;
      } else {
        toolCallId = merged.toolCallId;
        toolName = merged.toolName;
        argumentsJson = merged.argumentsJson;
        effectiveDomain = merged.domain;
      }
    }
  } else if (priorEvidence != null) {
    final merged = reconcileApprovalWithEvidence(
      toolCallId: toolCallId,
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: effectiveDomain,
      evidence: priorEvidence,
    );
    if (merged.conflict) {
      computedAmbiguous = true;
    } else {
      toolCallId = merged.toolCallId;
      toolName = merged.toolName;
      argumentsJson = merged.argumentsJson;
      effectiveDomain = merged.domain;
    }
  }

  final contextAmbiguous =
      computedAmbiguous || (priorAmbiguous && !canClearPrior);

  return PendingApproval(
    pendingId: pendingId,
    threadId: threadId,
    itemId: effectiveItemId,
    domain: effectiveDomain,
    mode: mode,
    toolCallId: toolCallId,
    toolName: toolName,
    argumentsJson: argumentsJson,
    alwaysAsk: alwaysAsk,
    fromReverseRpc: true,
    contextAmbiguous: contextAmbiguous,
  );
}

/// Correlates an approval strictly against the latest preceding [ToolCallItem]
/// within the same turn, anchored at [approvalIndex] (matching SDK `StatePublisher.toolCallFor`).
///
/// Never searches after [approvalIndex], never searches without an approval row anchor,
/// and marks attribution ambiguous when multiple active tool calls precede the approval.
ToolCallCorrelation correlatePrecedingToolCall(
  List<ConversationItem> threadItems, {
  required int approvalIndex,
}) {
  if (approvalIndex <= 0 || approvalIndex >= threadItems.length) {
    return const ToolCallCorrelation();
  }
  final anchor = threadItems[approvalIndex];
  final approvalTurnId = anchor.turnId;
  final preceding = <ToolCallItem>[];
  var turnBoundaryReached = false;

  for (var i = approvalIndex - 1; i >= 0; i--) {
    final item = threadItems[i];
    if (item is UserMessageItem && item.isTurnStart) {
      turnBoundaryReached = true;
      break;
    }
    if (approvalTurnId != null && approvalTurnId.isNotEmpty) {
      if (item.turnId != null &&
          item.turnId!.isNotEmpty &&
          item.turnId != approvalTurnId) {
        turnBoundaryReached = true;
        break;
      }
      if (item is ToolCallItem && item.turnId == approvalTurnId) {
        preceding.add(item);
      }
    } else if (item is ToolCallItem) {
      preceding.add(item);
    }
  }
  if (preceding.isEmpty) {
    return ToolCallCorrelation(turnBoundaryReached: turnBoundaryReached);
  }

  bool isActiveCall(ToolCallItem t) =>
      t.status == ToolCallStatus.running ||
      (t.status == ToolCallStatus.unknown && t.finishedAt == null);

  final latest = preceding.first;
  final activeCalls = preceding.where(isActiveCall).toList();
  if (activeCalls.length > 1) {
    return ToolCallCorrelation(
      ambiguous: true,
      turnBoundaryReached: turnBoundaryReached,
    );
  }
  if (!isActiveCall(latest)) {
    return ToolCallCorrelation(
      ambiguous: activeCalls.isNotEmpty,
      turnBoundaryReached: turnBoundaryReached,
    );
  }
  return ToolCallCorrelation(
    matched: latest,
    turnBoundaryReached: turnBoundaryReached,
  );
}
