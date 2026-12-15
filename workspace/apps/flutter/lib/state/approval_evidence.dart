import '../protocol/models.dart';
import 'approval_json.dart';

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

/// Returns true when [item] represents a terminal (`DONE` / `FAILED` /
/// `CANCELLED` or finished `UNKNOWN`) tool execution that can no longer be
/// awaiting approval.
bool isToolCallTerminal(ToolCallItem item) {
  if (item.status == ToolCallStatus.done ||
      item.status == ToolCallStatus.failed) {
    return true;
  }
  if (item.status == ToolCallStatus.unknown) {
    final upper = item.rawStatus.trim().toUpperCase();
    return item.finishedAt != null ||
        upper == 'CANCELLED' ||
        upper == 'CANCELED';
  }
  return false;
}

/// Returns true when [item] is an active (running or unfinished unknown) tool call.
bool isActiveToolCall(ToolCallItem item) =>
    item.status == ToolCallStatus.running ||
    (item.status == ToolCallStatus.unknown && !isToolCallTerminal(item));

/// Correlation outcome for an approval anchor's preceding transcript prefix.
enum ApprovalPrefixOutcome {
  /// Approval anchor is not visible in the current transcript window.
  notInWindow,

  /// Approval anchor is visible, but either the anchor or its correlated
  /// preceding tool is historical, or the prefix is incomplete
  /// (`hasOlder && !turnBoundaryReached`).
  incompletePrefix,

  /// Visible live anchor with a complete prefix and multiple active tool calls.
  completeAmbiguous,

  /// Visible live anchor with a complete prefix and one non-historical
  /// preceding running tool call.
  completeMatched,

  /// Visible live anchor with a complete authoritative prefix proving NO valid
  /// preceding running tool call exists.
  completeNegative,
}

/// Classifies the transcript correlation outcome for an approval anchor,
/// tracking confirmation provenance ([anchorIsHistorical]) and correlated
/// preceding tool provenance ([toolIsHistorical]) independently.
ApprovalPrefixOutcome classifyApprovalPrefixOutcome({
  required bool hasVisibleAnchor,
  required bool anchorIsHistorical,
  bool toolIsHistorical = false,
  required ToolCallCorrelation correlation,
  required bool hasOlder,
}) {
  if (!hasVisibleAnchor) return ApprovalPrefixOutcome.notInWindow;
  final prefixComplete = !hasOlder || correlation.turnBoundaryReached;
  if (anchorIsHistorical || !prefixComplete) {
    return ApprovalPrefixOutcome.incompletePrefix;
  }
  if (correlation.ambiguous) return ApprovalPrefixOutcome.completeAmbiguous;
  if (correlation.matched != null) {
    return toolIsHistorical
        ? ApprovalPrefixOutcome.incompletePrefix
        : ApprovalPrefixOutcome.completeMatched;
  }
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
    this.staleTranscriptBlocked = false,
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

  /// When true, cached transcript rows for this thread were structurally or
  /// order-contradicted by a fresher non-mutating recovery snapshot
  /// (`updateTranscript: false`), so cached rows must not be correlated until
  /// a fresh transcript replacement arrives.
  final bool staleTranscriptBlocked;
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

  bool get hasObservedToolIdentity =>
      !toolObservationRevoked &&
      (hasToolCallId(observedToolCallId) || observedToolItemId != null);

  bool get hasReverseCallBinding =>
      hasToolCallId(reverseBoundToolCallId) || reverseBoundToolItemId != null;

  /// Returns an updated copy while keeping [terminal] and [terminalStatus]
  /// strictly monotonic and allowing nullable fields to be explicitly erased
  /// via `null`, [clearObservedTool], [clearReverseBinding], or
  /// [clearObservedMetadata].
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
    bool? staleTranscriptBlocked,
    bool clearReverseBinding = false,
    Object? reverseBoundToolItemId = _kUnset,
    Object? reverseBoundToolCallId = _kUnset,
    bool? reverseContextInvalidated,
    bool clearObservedMetadata = false,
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
        ? (clearObservedMetadata ? null : this.observedDescription)
        : observedDescription as String?;
    final nextObservedDomain =
        (observedDomain != null && observedDomain.isNotEmpty)
            ? observedDomain
            : (clearObservedMetadata ? '' : this.observedDomain);
    final nextObservedRiskLevel = identical(observedRiskLevel, _kUnset)
        ? (clearObservedMetadata ? null : this.observedRiskLevel)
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
      staleTranscriptBlocked: nextTerminal
          ? false
          : (staleTranscriptBlocked ?? this.staleTranscriptBlocked),
      reverseBoundToolItemId: nextRevBoundToolItemId,
      reverseBoundToolCallId: nextRevBoundToolCallId,
      reverseContextInvalidated:
          reverseContextInvalidated ?? this.reverseContextInvalidated,
      observedDescription: nextObservedDescription,
      observedDomain: nextObservedDomain,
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

  /// Revokes the currently observed tool attribution and invalidates any bound
  /// reverse-RPC tool context without discarding unrelated safety flags.
  ApprovalEvidence revokeObservedTool({bool? staleTranscriptBlocked}) =>
      copyWith(
        clearObservedTool: true,
        toolObservationRevoked: true,
        reverseContextInvalidated: true,
        staleTranscriptBlocked: staleTranscriptBlocked,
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
          other.staleTranscriptBlocked == staleTranscriptBlocked &&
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
        staleTranscriptBlocked,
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

/// Returns true ONLY when same-call identity between an incoming transcript
/// tool row and retained [evidence] is positively established by EITHER:
/// (a) exact non-blank `toolCallId` match (`incomingToolCallId == observedToolCallId`), OR
/// (b) compatible update of the EXACT SAME tool item (`incomingToolItemId != null &&
///     observedToolItemId != null && incomingToolItemId == observedToolItemId`,
///     with no conflicting `toolCallId` or `toolName`).
bool isSameToolCallIdentity({
  required int? incomingToolItemId,
  required String incomingToolCallId,
  required String incomingToolName,
  required ApprovalEvidence? evidence,
}) {
  if (evidence == null || evidence.toolObservationRevoked) return false;
  final incomingTool = incomingToolName.trim();
  final obsTool = evidence.observedToolName.trim();
  if (obsTool.isNotEmpty &&
      incomingTool.isNotEmpty &&
      incomingTool != obsTool) {
    return false;
  }
  final hasIncomingCallId = hasToolCallId(incomingToolCallId);
  final hasObsCallId = hasToolCallId(evidence.observedToolCallId);
  if (hasIncomingCallId && hasObsCallId) {
    return incomingToolCallId == evidence.observedToolCallId;
  }
  if (hasObsCallId && !hasIncomingCallId) {
    return false;
  }
  return incomingToolItemId != null &&
      evidence.observedToolItemId != null &&
      incomingToolItemId == evidence.observedToolItemId;
}

/// Returns true when [evidence] currently tracks a tool call matching
/// [toolItemId] or exact non-blank [toolCallId] (either as its active observed
/// tool or its non-invalidated reverse-RPC call binding).
bool evidenceTracksToolItem(
  ApprovalEvidence? evidence, {
  int? toolItemId,
  String? toolCallId,
}) {
  if (evidence == null || evidence.terminal) return false;
  final matchesObserved = !evidence.toolObservationRevoked &&
      ((toolItemId != null && evidence.observedToolItemId == toolItemId) ||
          (hasToolCallId(toolCallId) &&
              hasToolCallId(evidence.observedToolCallId) &&
              toolCallId == evidence.observedToolCallId));
  if (matchesObserved) return true;
  final matchesReverseBinding = !evidence.reverseContextInvalidated &&
      ((toolItemId != null && evidence.reverseBoundToolItemId == toolItemId) ||
          (hasToolCallId(toolCallId) &&
              hasToolCallId(evidence.reverseBoundToolCallId) &&
              toolCallId == evidence.reverseBoundToolCallId));
  return matchesReverseBinding;
}

/// Returns true when [tool] matches a tracked tool in [evidence] (by
/// `observedToolItemId` / `reverseBoundToolItemId` or exact non-blank
/// `observedToolCallId` / `reverseBoundToolCallId`) AND contradicts [evidence]
/// because:
/// 1. [tool] is terminal (`DONE` / `FAILED` / `CANCELLED`), OR
/// 2. `toolCallId` changed or was omitted against a known tracked `toolCallId`, OR
/// 3. non-blank `toolName` disagrees with retained `observedToolName`, OR
/// 4. valid `argumentsJson` disagrees with retained `observedArguments` under
///    lossless [approvalArgumentsEqual].
bool doesToolCallContradictEvidence(
  ToolCallItem tool,
  ApprovalEvidence? evidence,
) {
  if (evidence == null || evidence.terminal) return false;
  if (!evidenceTracksToolItem(
    evidence,
    toolItemId: tool.id,
    toolCallId: tool.toolCallId,
  )) {
    return false;
  }
  if (isToolCallTerminal(tool)) return true;

  final incomingHasCallId = hasToolCallId(tool.toolCallId);
  if (!evidence.toolObservationRevoked) {
    final obsHasCallId = hasToolCallId(evidence.observedToolCallId);
    if (obsHasCallId &&
        (!incomingHasCallId ||
            tool.toolCallId != evidence.observedToolCallId)) {
      return true;
    }
    final obsTool = evidence.observedToolName.trim();
    final incomingTool = tool.toolName.trim();
    if (obsTool.isNotEmpty &&
        incomingTool.isNotEmpty &&
        incomingTool != obsTool) {
      return true;
    }
    if (hasValidApprovalArguments(evidence.observedArguments) &&
        hasValidApprovalArguments(tool.argumentsJson) &&
        !approvalArgumentsEqual(
          tool.argumentsJson!,
          evidence.observedArguments!,
        )) {
      return true;
    }
  }

  if (!evidence.reverseContextInvalidated &&
      hasToolCallId(evidence.reverseBoundToolCallId)) {
    if (!incomingHasCallId ||
        tool.toolCallId != evidence.reverseBoundToolCallId) {
      return true;
    }
  }
  return false;
}

/// Returns true when the currently tracked observed/bound tool in [evidence]
/// is explicitly contradicted in [threadItems] — independently of `hasOlder`
/// or prefix completeness — because it is either:
/// 1. in a terminal status (`DONE` / `FAILED` / `CANCELLED`), OR
/// 2. demonstrably positioned AFTER the approval anchor (`toolIndex > approvalIndex`), OR
/// 3. while the approval anchor is outside the visible window (`approvalIndex < 0`),
///    a live (non-historical) tracked tool contradicts retained identity, name,
///    or lossless JSON arguments.
bool isObservedToolContradictedInTranscript({
  required List<ConversationItem>? threadItems,
  required int approvalIndex,
  required ApprovalEvidence? evidence,
  Set<int> historicalItemIds = const <int>{},
}) {
  if (threadItems == null || evidence == null || evidence.terminal) {
    return false;
  }
  for (var i = 0; i < threadItems.length; i++) {
    final row = threadItems[i];
    if (row is! ToolCallItem) continue;
    if (!evidenceTracksToolItem(
      evidence,
      toolItemId: row.id,
      toolCallId: row.toolCallId,
    )) {
      continue;
    }
    if (isToolCallTerminal(row)) return true;
    if (approvalIndex >= 0 && i > approvalIndex) return true;
    if (approvalIndex < 0 &&
        !historicalItemIds.contains(row.id) &&
        doesToolCallContradictEvidence(row, evidence)) {
      return true;
    }
  }
  return false;
}
