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

/// Canonical display and state status for an [ApprovalItem], reconciled
/// monotonically against [ApprovalEvidence.terminalStatus].
///
/// Once an explicit concrete non-pending [ApprovalEvidence.terminalStatus] is
/// recorded in [evidence], it strictly dominates any incoming row status
/// (including conflicting older historical rows and stale `PENDING` updates).
ConfirmationStatus canonicalApprovalStatus(
  ConfirmationStatus rowStatus,
  ApprovalEvidence? evidence,
) {
  final recorded = evidence?.terminalStatus;
  if (recorded != null && recorded != ConfirmationStatus.pending) {
    return recorded;
  }
  return rowStatus;
}

/// Returns true when [toolCallId] is non-null and non-blank.
///
/// Non-blank call IDs are always compared **EXACTLY** without `.trim()` aliasing.
bool hasToolCallId(String? toolCallId) =>
    toolCallId != null && toolCallId.trim().isNotEmpty;

/// Correlation outcome for an approval anchor's preceding transcript prefix.
enum ApprovalPrefixOutcome {
  /// Approval anchor is not visible in the current transcript window.
  notInWindow,

  /// Approval anchor is visible, but either historical or with an incomplete
  /// prefix (`hasOlder && !turnBoundaryReached`).
  incompletePrefix,

  /// Visible live anchor with a complete prefix and multiple active tool calls.
  completeAmbiguous,

  /// Visible live anchor with a complete prefix and one preceding running call.
  completeMatched,

  /// Visible live anchor with a complete authoritative prefix proving NO valid
  /// preceding running tool call exists.
  completeNegative,
}

/// Classifies the transcript correlation outcome for an approval anchor.
ApprovalPrefixOutcome classifyApprovalPrefixOutcome({
  required bool hasVisibleAnchor,
  required bool anchorIsHistorical,
  required ToolCallCorrelation correlation,
  required bool hasOlder,
}) {
  if (!hasVisibleAnchor) return ApprovalPrefixOutcome.notInWindow;
  final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
  if (anchorIsHistorical || !prefixComplete) {
    return ApprovalPrefixOutcome.incompletePrefix;
  }
  if (correlation.ambiguous) return ApprovalPrefixOutcome.completeAmbiguous;
  if (correlation.matched != null) return ApprovalPrefixOutcome.completeMatched;
  return ApprovalPrefixOutcome.completeNegative;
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
    this.reverseItemId,
    this.observedToolItemId,
    this.observedToolCallId = '',
    this.observedToolName = '',
    this.observedArguments,
    this.observedToolFromLive = false,
    this.toolObservationRevoked = false,
    this.reverseBoundToolItemId,
    this.reverseBoundToolCallId,
    this.reverseContextInvalidated = false,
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
  final int? reverseItemId;
  final int? observedToolItemId;
  final String observedToolCallId;
  final String observedToolName;
  final String? observedArguments;
  final bool observedToolFromLive;
  final bool toolObservationRevoked;
  final int? reverseBoundToolItemId;
  final String? reverseBoundToolCallId;
  final bool reverseContextInvalidated;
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

  /// Authoritative anchor identity prioritizing live anchors over explicit
  /// reverse-request item IDs and falling back to historical anchors.
  int? get authoritativeAnchorItemId =>
      liveAnchorItemId ?? reverseItemId ?? anchorItemId;

  bool get hasObservedContext =>
      !toolObservationRevoked &&
      (hasToolCallId(observedToolCallId) ||
          observedToolName.trim().isNotEmpty ||
          hasValidApprovalArguments(observedArguments));

  bool get hasReverseCallBinding =>
      hasToolCallId(reverseBoundToolCallId) || reverseBoundToolItemId != null;

  /// Returns an updated copy while keeping [terminal] and [terminalStatus]
  /// strictly monotonic and allowing nullable fields to be explicitly erased
  /// via `null`, [clearObservedTool], or [clearReverseBinding].
  ApprovalEvidence copyWith({
    String? threadId,
    Object? anchorItemId = _kUnset,
    bool? anchorIsLive,
    Object? reverseItemId = _kUnset,
    bool clearObservedTool = false,
    Object? observedToolItemId = _kUnset,
    String? observedToolCallId,
    String? observedToolName,
    Object? observedArguments = _kUnset,
    bool? observedToolFromLive,
    bool? toolObservationRevoked,
    bool clearReverseBinding = false,
    Object? reverseBoundToolItemId = _kUnset,
    Object? reverseBoundToolCallId = _kUnset,
    bool? reverseContextInvalidated,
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
    final nextReverseItemId = identical(reverseItemId, _kUnset)
        ? this.reverseItemId
        : reverseItemId as int?;
    final nextObservedToolItemId = identical(observedToolItemId, _kUnset)
        ? (clearObservedTool ? null : this.observedToolItemId)
        : observedToolItemId as int?;
    final nextObservedToolCallId =
        observedToolCallId ?? (clearObservedTool ? '' : this.observedToolCallId);
    final nextObservedToolName =
        observedToolName ?? (clearObservedTool ? '' : this.observedToolName);
    final nextObservedArguments = identical(observedArguments, _kUnset)
        ? (clearObservedTool ? null : this.observedArguments)
        : observedArguments as String?;
    final nextObservedToolFromLive = observedToolFromLive ??
        (clearObservedTool ? false : this.observedToolFromLive);
    final nextRevBoundToolItemId = identical(reverseBoundToolItemId, _kUnset)
        ? (clearReverseBinding ? null : this.reverseBoundToolItemId)
        : reverseBoundToolItemId as int?;
    final nextRevBoundToolCallId = identical(reverseBoundToolCallId, _kUnset)
        ? (clearReverseBinding ? null : this.reverseBoundToolCallId)
        : reverseBoundToolCallId as String?;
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
      reverseItemId: nextReverseItemId,
      observedToolItemId: nextObservedToolItemId,
      observedToolCallId: nextObservedToolCallId,
      observedToolName: nextObservedToolName,
      observedArguments: nextObservedArguments,
      observedToolFromLive: nextObservedToolFromLive,
      toolObservationRevoked:
          toolObservationRevoked ?? this.toolObservationRevoked,
      reverseBoundToolItemId: nextRevBoundToolItemId,
      reverseBoundToolCallId: nextRevBoundToolCallId,
      reverseContextInvalidated:
          reverseContextInvalidated ?? this.reverseContextInvalidated,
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
    int? toolItemId,
    required String toolCallId,
    required String toolName,
    required String? argumentsJson,
    bool fromLive = false,
  }) =>
      copyWith(
        clearObservedTool: true,
        observedToolItemId: toolItemId,
        observedToolCallId: toolCallId,
        observedToolName: toolName,
        observedArguments:
            hasValidApprovalArguments(argumentsJson) ? argumentsJson : null,
        observedToolFromLive: fromLive,
        toolObservationRevoked: false,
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
          other.reverseItemId == reverseItemId &&
          other.observedToolItemId == observedToolItemId &&
          other.observedToolCallId == observedToolCallId &&
          other.observedToolName == observedToolName &&
          other.observedArguments == observedArguments &&
          other.observedToolFromLive == observedToolFromLive &&
          other.toolObservationRevoked == toolObservationRevoked &&
          other.reverseBoundToolItemId == reverseBoundToolItemId &&
          other.reverseBoundToolCallId == reverseBoundToolCallId &&
          other.reverseContextInvalidated == reverseContextInvalidated &&
          other.observedDescription == observedDescription &&
          other.observedDomain == observedDomain &&
          other.observedRiskLevel == observedRiskLevel &&
          other.ambiguous == ambiguous &&
          other.suspended == suspended &&
          other.terminal == terminal &&
          other.terminalStatus == terminalStatus;

  @override
  int get hashCode => Object.hashAll(<Object?>[
        pendingId,
        threadId,
        anchorItemId,
        anchorIsLive,
        reverseItemId,
        observedToolItemId,
        observedToolCallId,
        observedToolName,
        observedArguments,
        observedToolFromLive,
        toolObservationRevoked,
        reverseBoundToolItemId,
        reverseBoundToolCallId,
        reverseContextInvalidated,
        observedDescription,
        observedDomain,
        observedRiskLevel,
        ambiguous,
        suspended,
        terminal,
        terminalStatus,
      ]);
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

/// Returns true when [matched] is compatible with a reverse-RPC request's
/// previously bound tool call identity in [evidence].
///
/// Compares non-blank `toolCallId`s **EXACTLY** (no `.trim()` aliasing) and
/// never treats a missing `toolCallId` as proof that a previously bound call
/// identity still holds.
bool isToolCallCompatibleWithReverseBinding(
  ToolCallItem matched,
  ApprovalEvidence? evidence,
) {
  if (evidence == null) return true;
  if (evidence.reverseContextInvalidated) return false;
  if (hasToolCallId(evidence.reverseBoundToolCallId)) {
    return hasToolCallId(matched.toolCallId) &&
        matched.toolCallId == evidence.reverseBoundToolCallId;
  }
  if (evidence.reverseBoundToolItemId != null) {
    return matched.id == evidence.reverseBoundToolItemId;
  }
  return true;
}

/// Chooses the authoritative anchor index for [pendingId] in [threadItems].
///
/// Prioritizes live rows (non-historical, and matching [liveAnchorItemId] first)
/// over historical rows. When [liveAnchorItemId] is known and off-window, never
/// falls back to a historical duplicate row (returns `-1`). When no live anchor
/// exists and an explicit nonzero [reverseItemId] is recorded, historical rows
/// with `item.id != reverseItemId` are never adopted.
int findApprovalAnchorIndex(
  List<ConversationItem>? threadItems,
  String pendingId, {
  Set<int> historicalItemIds = const <int>{},
  int? liveAnchorItemId,
  int? reverseItemId,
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

  // 5.5. Explicit nonzero reverseItemId constrains historical correlation:
  //      only a matching itemId may correlate; different historical rows never match.
  if (reverseItemId != null && reverseItemId != 0) {
    final revPending = threadItems.lastIndexWhere(
      (ConversationItem i) =>
          i is ApprovalItem &&
          i.pendingId == pendingId &&
          i.status == ConfirmationStatus.pending &&
          i.id == reverseItemId,
    );
    if (revPending >= 0) return revPending;
    return -1;
  }

  // 6. Fallback when no live anchor or explicit reverseItemId exists: historical rows.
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
/// [evidence], merging missing fields ONLY when exact non-blank toolCallId,
/// tool name, and lossless JSON arguments are mutually compatible.
///
/// When [fromToolCallRow] is true (incoming data comes from a transcript
/// `ToolCallItem` row rather than a wire reverse-RPC request without a call-ID
/// field), a missing `toolCallId` NEVER inherits prior arguments or call ID
/// from a previously observed named call.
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
  bool fromToolCallRow = false,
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
  if (evidence.toolObservationRevoked) {
    return (
      toolCallId: nextCallId,
      toolName: nextTool,
      argumentsJson: nextArgs,
      domain: nextDomain,
      conflict: false,
    );
  }
  var conflict = false;

  final hasIncomingCallId = hasToolCallId(nextCallId);
  final hasObsCallId = hasToolCallId(evidence.observedToolCallId);
  final revTool = nextTool.trim();
  final obsTool = evidence.observedToolName.trim();
  final revHasArgs = hasValidApprovalArguments(nextArgs);
  final obsHasArgs = hasValidApprovalArguments(evidence.observedArguments);

  // Compare non-blank toolCallIds EXACTLY (no `.trim()` aliasing).
  if (hasObsCallId &&
      hasIncomingCallId &&
      nextCallId != evidence.observedToolCallId) {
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

  // A transcript ToolCallItem row with a missing toolCallId cannot prove it is
  // the same previously bound call and must never borrow prior arguments/IDs.
  final missingRowCallIdAgainstKnown =
      fromToolCallRow && hasObsCallId && !hasIncomingCallId;

  if (!conflict) {
    if (!hasIncomingCallId && hasObsCallId && !missingRowCallIdAgainstKnown) {
      nextCallId = evidence.observedToolCallId;
    }
    if (revTool.isEmpty && obsTool.isNotEmpty && !missingRowCallIdAgainstKnown) {
      nextTool = evidence.observedToolName;
    }
    if (!revHasArgs && obsHasArgs && !missingRowCallIdAgainstKnown) {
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
/// letting historical duplicates replace a known live anchor or explicit
/// reverseItemId), reconciles historical hydration against retained live
/// observations even when `prefixComplete == true`, revokes prior observations
/// on authoritative `completeNegative` prefixes, prevents earlier reverse
/// requests from supplying arguments to different tool calls, and clears
/// latched ambiguity ONLY on a non-historical anchor with a complete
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
        reverseItemId: priorEvidence?.reverseItemId,
      );
  final hasVisibleAnchor = threadItems != null &&
      approvalIndex >= 0 &&
      approvalIndex < threadItems.length;
  final anchorIsHistorical =
      hasVisibleAnchor && historicalItemIds.contains(threadItems[approvalIndex].id);
  final effectiveItemId = hasVisibleAnchor
      ? threadItems[approvalIndex].id
      : (priorEvidence?.authoritativeAnchorItemId ?? itemId);

  if (!fromReverseRpc) {
    final correlation = hasVisibleAnchor
        ? correlatePrecedingToolCall(threadItems, approvalIndex: approvalIndex)
        : const ToolCallCorrelation();
    final outcome = classifyApprovalPrefixOutcome(
      hasVisibleAnchor: hasVisibleAnchor,
      anchorIsHistorical: anchorIsHistorical,
      correlation: correlation,
      hasOlder: hasOlder,
    );
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    var toolCallId = correlation.matched?.toolCallId ?? '';
    var toolName = correlation.matched?.toolName ?? '';
    var argumentsJson = correlation.matched?.argumentsJson;
    var effectiveDomain = domain;
    var computedAmbiguous = correlation.ambiguous;

    if (anchorIsHistorical && priorEvidence?.toolObservationRevoked == true) {
      // Historical hydration cannot resurrect context revoked by live completeNegative.
      toolCallId = '';
      toolName = '';
      argumentsJson = null;
    } else {
      final shouldReconcileWithEvidence = priorEvidence != null &&
          outcome != ApprovalPrefixOutcome.completeNegative &&
          (!prefixComplete ||
              (anchorIsHistorical && priorEvidence.observedToolFromLive));
      if (!computedAmbiguous && shouldReconcileWithEvidence) {
        if (correlation.matched != null) {
          final merged = reconcileApprovalWithEvidence(
            toolCallId: toolCallId,
            toolName: toolName,
            argumentsJson: argumentsJson,
            domain: effectiveDomain,
            evidence: priorEvidence,
            fromToolCallRow: true,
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
    }

    final canClearPrior = outcome == ApprovalPrefixOutcome.completeMatched &&
        !computedAmbiguous;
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

  final reverseAlreadyInvalidated =
      priorEvidence?.reverseContextInvalidated == true;
  var toolCallId = '';
  var toolName = reverseAlreadyInvalidated ? '' : reverseToolName;
  var argumentsJson = reverseAlreadyInvalidated ? null : reverseArgumentsJson;
  var effectiveDomain = domain;
  var computedAmbiguous = false;
  var canClearPrior = false;

  void adoptRetainedEvidenceOnly() {
    if (priorEvidence != null &&
        !priorAmbiguous &&
        priorEvidence.hasObservedContext) {
      toolCallId = priorEvidence.observedToolCallId;
      toolName = priorEvidence.observedToolName;
      argumentsJson = priorEvidence.observedArguments;
      if (effectiveDomain.trim().isEmpty &&
          priorEvidence.observedDomain.trim().isNotEmpty) {
        effectiveDomain = priorEvidence.observedDomain;
      }
    } else {
      toolCallId = '';
      toolName = '';
      argumentsJson = null;
    }
  }

  void applyEvidenceMerge({
    required bool fromToolCallRow,
    bool clearArgsOnConflict = false,
  }) {
    if (priorEvidence == null) return;
    final merged = reconcileApprovalWithEvidence(
      toolCallId: toolCallId,
      toolName: toolName,
      argumentsJson: argumentsJson,
      domain: effectiveDomain,
      evidence: priorEvidence,
      fromToolCallRow: fromToolCallRow,
    );
    if (merged.conflict) {
      computedAmbiguous = true;
      if (clearArgsOnConflict) argumentsJson = null;
    } else {
      toolCallId = merged.toolCallId;
      toolName = merged.toolName;
      argumentsJson = merged.argumentsJson;
      effectiveDomain = merged.domain;
    }
  }

  if (hasVisibleAnchor) {
    final correlation = correlatePrecedingToolCall(
      threadItems,
      approvalIndex: approvalIndex,
    );
    final outcome = classifyApprovalPrefixOutcome(
      hasVisibleAnchor: true,
      anchorIsHistorical: anchorIsHistorical,
      correlation: correlation,
      hasOlder: hasOlder,
    );
    final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
    if (correlation.ambiguous) {
      computedAmbiguous = true;
    } else if (correlation.matched != null) {
      final matched = correlation.matched!;
      final reverseCompatibleWithMatched = !reverseAlreadyInvalidated &&
          isToolCallCompatibleWithReverseBinding(matched, priorEvidence);
      final shouldReconcileWithEvidence = priorEvidence != null &&
          (!prefixComplete ||
              (anchorIsHistorical && priorEvidence.observedToolFromLive));

      if (anchorIsHistorical && priorEvidence?.toolObservationRevoked == true) {
        if (reverseAlreadyInvalidated) {
          toolCallId = '';
          toolName = '';
          argumentsJson = null;
        }
      } else if (!reverseCompatibleWithMatched) {
        // Earlier reverse request was bound to a different call (or invalidated):
        // NEVER mix stale reverse arguments with the correlated tool call.
        toolCallId = matched.toolCallId;
        toolName = matched.toolName;
        argumentsJson = matched.argumentsJson;
        if (anchorIsHistorical) {
          if (priorEvidence != null && priorEvidence.observedToolFromLive) {
            applyEvidenceMerge(fromToolCallRow: true, clearArgsOnConflict: true);
          } else if (!reverseAlreadyInvalidated) {
            computedAmbiguous = true;
            argumentsJson = null;
          }
        } else if (shouldReconcileWithEvidence) {
          applyEvidenceMerge(fromToolCallRow: true, clearArgsOnConflict: true);
        }
      } else {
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
        if (!computedAmbiguous && shouldReconcileWithEvidence) {
          applyEvidenceMerge(fromToolCallRow: true);
        }
        if (!computedAmbiguous &&
            outcome == ApprovalPrefixOutcome.completeMatched) {
          canClearPrior = true;
        }
      }
    } else if (outcome == ApprovalPrefixOutcome.completeNegative) {
      // Authoritative live prefix proves no valid preceding running tool exists:
      // NEVER restore invalidated prior observedTool; discard bound reverse args.
      if (reverseAlreadyInvalidated ||
          priorEvidence?.hasReverseCallBinding == true) {
        toolCallId = '';
        toolName = '';
        argumentsJson = null;
      }
    } else if (reverseAlreadyInvalidated) {
      adoptRetainedEvidenceOnly();
    } else {
      applyEvidenceMerge(fromToolCallRow: false);
    }
  } else if (reverseAlreadyInvalidated) {
    adoptRetainedEvidenceOnly();
  } else {
    applyEvidenceMerge(fromToolCallRow: false);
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
