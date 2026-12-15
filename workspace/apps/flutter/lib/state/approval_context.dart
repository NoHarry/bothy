import 'dart:convert';

import '../protocol/models.dart';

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
    this.observedToolName = '',
    this.observedArguments,
    this.observedDescription,
    this.observedDomain = '',
    this.observedRiskLevel,
    this.ambiguous = false,
    this.suspended = false,
    this.terminal = false,
  });

  final String pendingId;
  final String threadId;
  final int? anchorItemId;
  final String observedToolName;
  final String? observedArguments;
  final String? observedDescription;
  final String observedDomain;
  final String? observedRiskLevel;
  final bool ambiguous;
  final bool suspended;
  final bool terminal;

  bool get hasObservedContext =>
      observedToolName.trim().isNotEmpty ||
      hasValidApprovalArguments(observedArguments);

  /// Returns an updated copy while keeping [terminal] strictly monotonic
  /// (once `true` in a connection generation, it can never revert to `false`).
  ApprovalEvidence copyWith({
    String? threadId,
    int? anchorItemId,
    String? observedToolName,
    String? observedArguments,
    String? observedDescription,
    String? observedDomain,
    String? observedRiskLevel,
    bool? ambiguous,
    bool? suspended,
    bool? terminal,
  }) {
    final nextTerminal = this.terminal || (terminal ?? false);
    return ApprovalEvidence(
      pendingId: pendingId,
      threadId: (threadId != null && threadId.isNotEmpty)
          ? threadId
          : this.threadId,
      anchorItemId: anchorItemId ?? this.anchorItemId,
      observedToolName: observedToolName ?? this.observedToolName,
      observedArguments: observedArguments ?? this.observedArguments,
      observedDescription: observedDescription ?? this.observedDescription,
      observedDomain: (observedDomain != null && observedDomain.isNotEmpty)
          ? observedDomain
          : this.observedDomain,
      observedRiskLevel: observedRiskLevel ?? this.observedRiskLevel,
      ambiguous: nextTerminal ? false : (ambiguous ?? this.ambiguous),
      suspended: nextTerminal ? false : (suspended ?? this.suspended),
      terminal: nextTerminal,
    );
  }

  ApprovalEvidence markTerminal({String? threadId, int? anchorItemId}) =>
      copyWith(
        threadId: threadId,
        anchorItemId: anchorItemId,
        terminal: true,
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
          other.observedToolName == observedToolName &&
          other.observedArguments == observedArguments &&
          other.observedDescription == observedDescription &&
          other.observedDomain == observedDomain &&
          other.observedRiskLevel == observedRiskLevel &&
          other.ambiguous == ambiguous &&
          other.suspended == suspended &&
          other.terminal == terminal;

  @override
  int get hashCode => Object.hash(
        pendingId,
        threadId,
        anchorItemId,
        observedToolName,
        observedArguments,
        observedDescription,
        observedDomain,
        observedRiskLevel,
        ambiguous,
        suspended,
        terminal,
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

/// Compares two non-empty argument payloads semantically as JSON when possible,
/// falling back to trimmed string equality.
bool approvalArgumentsEqual(String a, String b) {
  final trimA = a.trim();
  final trimB = b.trim();
  if (trimA == trimB) return true;
  try {
    return _jsonDeepEquals(jsonDecode(trimA), jsonDecode(trimB));
  } on FormatException {
    return false;
  }
}

bool _jsonDeepEquals(Object? a, Object? b) {
  if (identical(a, b)) return true;
  if (a is Map<Object?, Object?> && b is Map<Object?, Object?>) {
    if (a.length != b.length) return false;
    for (final entry in a.entries) {
      if (!b.containsKey(entry.key)) return false;
      if (!_jsonDeepEquals(entry.value, b[entry.key])) return false;
    }
    return true;
  }
  if (a is List<Object?> && b is List<Object?>) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (!_jsonDeepEquals(a[i], b[i])) return false;
    }
    return true;
  }
  return a == b;
}

/// Chooses the durable anchor index for [pendingId] in [threadItems], preferring
/// the latest pending durable (`id > 0`) row over ephemeral (`id <= 0`) rows.
int findApprovalAnchorIndex(
  List<ConversationItem>? threadItems,
  String pendingId,
) {
  if (threadItems == null) return -1;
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

({String toolName, String? argumentsJson, String domain, bool conflict})
    _reconcileWithEvidence({
  required String toolName,
  required String? argumentsJson,
  required String domain,
  required ApprovalEvidence? evidence,
}) {
  if (evidence == null) {
    return (
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: domain,
      conflict: false,
    );
  }
  var nextTool = toolName;
  var nextArgs = argumentsJson;
  final nextDomain = domain.trim().isNotEmpty
      ? domain
      : (evidence.observedDomain.trim().isNotEmpty
          ? evidence.observedDomain
          : domain);
  var conflict = false;

  final revTool = nextTool.trim();
  final obsTool = evidence.observedToolName.trim();
  final revHasArgs = hasValidApprovalArguments(nextArgs);
  final obsHasArgs = hasValidApprovalArguments(evidence.observedArguments);

  if (obsTool.isNotEmpty && revTool.isNotEmpty && revTool != obsTool) {
    conflict = true;
  }
  if (obsHasArgs &&
      revHasArgs &&
      !approvalArgumentsEqual(nextArgs!, evidence.observedArguments!)) {
    conflict = true;
  }
  if (!conflict) {
    if (revTool.isEmpty && obsTool.isNotEmpty) {
      nextTool = evidence.observedToolName;
    }
    if (!revHasArgs && obsHasArgs) {
      nextArgs = evidence.observedArguments;
    }
  }
  return (
    toolName: nextTool,
    argumentsJson: nextArgs,
    domain: nextDomain,
    conflict: conflict,
  );
}

/// Pure, single-source approval context resolver shared by `BothyState`,
/// `BothyStore.decideApproval()`, and `ApprovalSheet`.
///
/// Whenever a matching `ApprovalItem(pendingId)` row exists in [threadItems],
/// ALWAYS evaluates preceding transcript ambiguity and rejects conflicting
/// tool names or conflicting non-empty arguments — even when the reverse RPC
/// payload itself is complete.
///
/// When the anchor is outside the current window (or [hasOlder] hides earlier
/// items in the same turn), compares reverse RPC payloads against retained
/// [priorEvidence] (`ApprovalEvidence`) using semantic JSON equality:
/// - Any tool-name or argument contradiction latches `contextAmbiguous = true`.
/// - Missing reverse fields are merged ONLY from compatible retained evidence.
/// - Latched `priorAmbiguous` clears ONLY when the anchor is present, its
///   preceding turn prefix is complete (`!hasOlder || turnBoundaryReached`),
///   and a single unambiguous matching preceding tool call resolves cleanly.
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
  int? explicitApprovalIndex,
  bool priorContextAmbiguous = false,
  ApprovalEvidence? priorEvidence,
  bool hasOlder = false,
}) {
  final priorAmbiguous = priorContextAmbiguous || (priorEvidence?.ambiguous ?? false);
  final approvalIndex = explicitApprovalIndex ??
      findApprovalAnchorIndex(threadItems, pendingId);
  final hasVisibleAnchor = threadItems != null &&
      approvalIndex >= 0 &&
      approvalIndex < threadItems.length;
  final effectiveItemId = hasVisibleAnchor
      ? threadItems[approvalIndex].id
      : (priorEvidence?.anchorItemId ?? itemId);

  if (!fromReverseRpc) {
    final correlation = hasVisibleAnchor
        ? correlatePrecedingToolCall(threadItems, approvalIndex: approvalIndex)
        : const ToolCallCorrelation();
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    var toolName = correlation.matched?.toolName ?? '';
    var argumentsJson = correlation.matched?.argumentsJson;
    var effectiveDomain = domain;
    var computedAmbiguous = correlation.ambiguous;

    if (!computedAmbiguous && !prefixComplete && priorEvidence != null) {
      if (correlation.matched != null) {
        final merged = _reconcileWithEvidence(
          toolName: toolName,
          argumentsJson: argumentsJson,
          domain: effectiveDomain,
          evidence: priorEvidence,
        );
        computedAmbiguous = merged.conflict;
        toolName = merged.toolName;
        argumentsJson = merged.argumentsJson;
        effectiveDomain = merged.domain;
      } else if (!priorAmbiguous && priorEvidence.hasObservedContext) {
        toolName = priorEvidence.observedToolName;
        argumentsJson = priorEvidence.observedArguments;
        if (effectiveDomain.trim().isEmpty &&
            priorEvidence.observedDomain.trim().isNotEmpty) {
          effectiveDomain = priorEvidence.observedDomain;
        }
      }
    }

    final canClearPrior = hasVisibleAnchor &&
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
      toolName: contextAmbiguous ? '' : toolName,
      argumentsJson: contextAmbiguous ? null : argumentsJson,
      alwaysAsk: alwaysAsk,
      fromReverseRpc: false,
      contextAmbiguous: contextAmbiguous,
    );
  }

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
        // Conflicting toolName between reverse RPC and anchored transcript tool call.
        computedAmbiguous = true;
      } else if (!revHasArgs) {
        argumentsJson = matched.argumentsJson;
      } else if (matchedHasArgs &&
          !approvalArgumentsEqual(argumentsJson!, matched.argumentsJson!)) {
        // Conflicting non-empty arguments between reverse RPC and anchored transcript tool call.
        computedAmbiguous = true;
      }
      if (!computedAmbiguous && !prefixComplete && priorEvidence != null) {
        final merged = _reconcileWithEvidence(
          toolName: toolName,
          argumentsJson: argumentsJson,
          domain: effectiveDomain,
          evidence: priorEvidence,
        );
        if (merged.conflict) {
          computedAmbiguous = true;
        } else {
          toolName = merged.toolName;
          argumentsJson = merged.argumentsJson;
          effectiveDomain = merged.domain;
        }
      }
      if (!computedAmbiguous && prefixComplete) {
        canClearPrior = true;
      }
    } else if (priorEvidence != null) {
      // Anchor is visible with no matching preceding tool call: reconcile reverse
      // RPC against retained prior evidence to preserve context or catch conflicts.
      final merged = _reconcileWithEvidence(
        toolName: toolName,
        argumentsJson: argumentsJson,
        domain: effectiveDomain,
        evidence: priorEvidence,
      );
      if (merged.conflict) {
        computedAmbiguous = true;
      } else {
        toolName = merged.toolName;
        argumentsJson = merged.argumentsJson;
        effectiveDomain = merged.domain;
      }
    }
  } else if (priorEvidence != null) {
    // Anchor row is outside the current transcript window: reconcile reverse RPC
    // against retained safety evidence — NEVER discard conflicting context!
    final merged = _reconcileWithEvidence(
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: effectiveDomain,
      evidence: priorEvidence,
    );
    if (merged.conflict) {
      computedAmbiguous = true;
    } else {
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
