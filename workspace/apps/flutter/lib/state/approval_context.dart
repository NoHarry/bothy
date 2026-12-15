import 'dart:convert';

import '../protocol/models.dart';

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

/// Pure, single-source approval context resolver shared by `BothyState`,
/// `BothyStore.decideApproval()`, and `ApprovalSheet`.
///
/// Whenever a matching `ApprovalItem(pendingId)` row exists in [threadItems],
/// ALWAYS evaluates preceding transcript ambiguity and rejects conflicting
/// tool names or conflicting non-empty arguments — even when the reverse RPC
/// payload itself is complete.
///
/// When [priorContextAmbiguous] is true (latched earlier while the anchor was
/// present), ambiguity stays sticky whenever the anchor leaves the current
/// window or [hasOlder] hides earlier items in the same turn; it clears ONLY
/// when the anchor is present, its preceding turn prefix is complete, and a
/// single unambiguous matching preceding tool call resolves cleanly.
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
  bool hasOlder = false,
}) {
  final approvalIndex = explicitApprovalIndex ??
      _findApprovalAnchorIndex(threadItems, pendingId);
  final effectiveItemId =
      (threadItems != null && approvalIndex >= 0 && approvalIndex < threadItems.length)
          ? threadItems[approvalIndex].id
          : itemId;

  if (!fromReverseRpc) {
    final correlation = (threadItems != null && approvalIndex >= 0)
        ? correlatePrecedingToolCall(threadItems, approvalIndex: approvalIndex)
        : const ToolCallCorrelation();
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    final canClearPrior = threadItems != null &&
        approvalIndex >= 0 &&
        !correlation.ambiguous &&
        correlation.matched != null &&
        prefixComplete;
    final contextAmbiguous =
        correlation.ambiguous || (priorContextAmbiguous && !canClearPrior);
    return PendingApproval(
      pendingId: pendingId,
      threadId: threadId,
      itemId: effectiveItemId,
      domain: domain,
      mode: mode,
      toolName: contextAmbiguous ? '' : (correlation.matched?.toolName ?? ''),
      argumentsJson:
          contextAmbiguous ? null : correlation.matched?.argumentsJson,
      alwaysAsk: alwaysAsk,
      fromReverseRpc: false,
      contextAmbiguous: contextAmbiguous,
    );
  }

  var toolName = reverseToolName;
  var argumentsJson = reverseArgumentsJson;
  var computedAmbiguous = false;
  var canClearPrior = false;

  if (threadItems != null && approvalIndex >= 0) {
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
      if (!computedAmbiguous && prefixComplete) {
        canClearPrior = true;
      }
    }
  }

  final contextAmbiguous =
      computedAmbiguous || (priorContextAmbiguous && !canClearPrior);

  return PendingApproval(
    pendingId: pendingId,
    threadId: threadId,
    itemId: effectiveItemId,
    domain: domain,
    mode: mode,
    toolName: toolName,
    argumentsJson: argumentsJson,
    alwaysAsk: alwaysAsk,
    fromReverseRpc: true,
    contextAmbiguous: contextAmbiguous,
  );
}

int _findApprovalAnchorIndex(
  List<ConversationItem>? threadItems,
  String pendingId,
) {
  if (threadItems == null) return -1;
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
