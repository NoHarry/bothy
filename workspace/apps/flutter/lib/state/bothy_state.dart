import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import '../protocol/settings_models.dart';
import '../transport/device_bridge.dart';
import 'approval_context.dart';
import 'bothy_approval_reconciler.dart';
import 'bothy_reducer.dart';

export 'approval_context.dart';

/// Lifecycle phase of the transport/protocol session.
enum ConnectionPhase { disconnected, connecting, connected, error }

/// Immutable, server-authoritative UI state mirroring Kotlin `ServerState`.
class BothyState {
  const BothyState({
    this.connectionPhase = ConnectionPhase.disconnected,
    this.connectionGeneration = 0,
    this.connectionError,
    this.isIosRuntimePending = false,
    this.protocolVersion = 1,
    this.serverInfo = const ServerInfo(name: ''),
    this.features = const <String>{},
    this.sessions = const <SessionSummary>[],
    this.sessionsLoading = false,
    this.activeThreadId = '',
    this.items = const <ConversationItem>[],
    this.followedThreads = const <String, List<ConversationItem>>{},
    this.historicalItemIds = const <String, Set<int>>{},
    this.threadHasOlder = const <String, bool>{},
    this.loadingOlderThreads = const <String>{},
    this.folded = const <int, bool>{},
    this.activity = RunActivity.idle,
    this.activityTool = '',
    this.runtimeStatus = '',
    this.isRunning = false,
    this.currentRequest,
    this.runStartedAtEpochMillis,
    this.lastRun,
    this.activeSessionCount = 0,
    this.maxActiveSessions = 8,
    this.runningThreads = const <String, String>{},
    this.providerLabel = '',
    this.stream = false,
    this.streamStateUncertain = false,
    this.uncertainStreamTarget,
    this.simulated = false,
    this.configSource = '',
    this.confirmationMode = ConfirmationMode.askEveryTime,
    this.configEditor = const ProviderEditState(),
    this.tokenUsage = const TokenUsageState(),
    this.contextUsage = const ContextUsage(),
    this.mcpProviders = const <McpProviderState>[],
    this.preferences = const Preferences(),
    this.memory = const MemoryView(),
    this.usageRevision = 0,
    this.offers = const <String, Offer>{},
    this.offerPictures = const <String, GeneratedPicture>{},
    this.requestOwners = const <String, String>{},
    this.conflictedRequestIds = const <String>{},
    this.trajectory = const TrajectorySnapshot(),
    this.extensions = const <String, ExtensionSection>{},
    this.approvalEvidence = const <String, ApprovalEvidence>{},
    this.reverseApprovals = const <String, ApprovalRequest>{},
    this.retainedPendingApprovals = const <String, PendingApproval>{},
    this.dismissedApprovalIds = const <String>{},
    this.respondingApprovalIds = const <String>{},
    this.pendingInteractions = const <InteractionRequest>[],
    this.dismissedInteractionIds = const <String>{},
  });

  final ConnectionPhase connectionPhase;
  final int connectionGeneration;
  final String? connectionError;
  final bool isIosRuntimePending;
  final int protocolVersion;
  final ServerInfo serverInfo;
  final Set<String> features;

  final List<SessionSummary> sessions;
  final bool sessionsLoading;
  final String activeThreadId;
  final List<ConversationItem> items;
  final Map<String, List<ConversationItem>> followedThreads;

  /// Per-thread item IDs introduced solely by `thread/readOlder` or preserved
  /// older prefixes (cleared only by fresh live `item/started`/`item/updated`
  /// or fresh raw snapshots).
  final Map<String, Set<int>> historicalItemIds;
  final Map<String, bool> threadHasOlder;
  final Set<String> loadingOlderThreads;
  final Map<int, bool> folded;

  final RunActivity activity;
  final String activityTool;
  final String runtimeStatus;
  final bool isRunning;
  final CurrentRequest? currentRequest;
  final int? runStartedAtEpochMillis;
  final RunResult? lastRun;
  final int activeSessionCount;
  final int maxActiveSessions;
  final Map<String, String> runningThreads;

  final String providerLabel;
  final bool stream;
  final bool streamStateUncertain;
  final bool? uncertainStreamTarget;
  final bool simulated;
  final String configSource;
  final ConfirmationMode confirmationMode;
  final ProviderEditState configEditor;

  final TokenUsageState tokenUsage;
  final ContextUsage contextUsage;
  final List<McpProviderState> mcpProviders;
  final Preferences preferences;
  final MemoryView memory;
  final int usageRevision;
  final Map<String, Offer> offers;
  final Map<String, GeneratedPicture> offerPictures;
  final Map<String, String> requestOwners;
  final Set<String> conflictedRequestIds;
  final TrajectorySnapshot trajectory;
  final Map<String, ExtensionSection> extensions;

  /// Connection-generation-scoped safety evidence keyed by `pendingId`,
  /// strictly separated from live actionability and reverse-responder ownership.
  final Map<String, ApprovalEvidence> approvalEvidence;
  final Map<String, ApprovalRequest> reverseApprovals;
  final Map<String, PendingApproval> retainedPendingApprovals;
  final Set<String> dismissedApprovalIds;
  final Set<String> respondingApprovalIds;
  final List<InteractionRequest> pendingInteractions;
  final Set<String> dismissedInteractionIds;

  bool get connected => connectionPhase == ConnectionPhase.connected;

  Set<String> get terminalApprovalIds => <String>{
        for (final entry in approvalEvidence.entries)
          if (entry.value.terminal) entry.key,
      };

  Set<String> get suspendedApprovalIds => <String>{
        for (final entry in approvalEvidence.entries)
          if (entry.value.suspended && !entry.value.terminal) entry.key,
      };

  Set<String> get ambiguousApprovalIds => <String>{
        for (final entry in approvalEvidence.entries)
          if (entry.value.ambiguous && !entry.value.terminal) entry.key,
      };

  bool isApprovalSuspended(String pendingId) {
    final ev = approvalEvidence[pendingId];
    return ev != null && ev.suspended && !ev.terminal;
  }

  bool isFolded(ConversationItem item) =>
      folded[item.id] ?? item.foldedByDefault;

  bool get hasOlderForActive => threadHasOlder[activeThreadId] == true;

  bool get isLoadingOlderForActive =>
      loadingOlderThreads.contains(activeThreadId);

  bool get canLoadOlder =>
      connected &&
      protocolVersion >= 2 &&
      hasOlderForActive &&
      items.isNotEmpty &&
      !isLoadingOlderForActive;

  bool get hasModelReady {
    if (simulated) return true;
    if (configEditor.hasApiKey) return true;
    return configEditor.profileOptions
        .any((ProviderProfileOption p) => p.selected && p.ready);
  }

  Offer? get activeOffer {
    final offer = offers[activeThreadId];
    if (offer == null || offer.isEmpty) return null;
    return offer;
  }

  /// Generated pictures scoped strictly to authoritative single-session request
  /// ownership for the active session (never inferred from tool-call IDs, turn/thread
  /// IDs, path substrings, or contradictory focus-switch completions; conflicted
  /// requests are hidden, and images already attached to [activeOffer] cards are excluded).
  List<GeneratedPicture> get activeOfferPictures {
    if (activeThreadId.isEmpty || offerPictures.isEmpty) {
      return const <GeneratedPicture>[];
    }
    final offer = activeOffer;
    final cardRefs = <String>{
      if (offer != null)
        for (final card in offer.cards) ...<String>[
          if (card.image != null && card.image!.isNotEmpty) card.image!,
          for (final item in card.items)
            if (item.image != null && item.image!.isNotEmpty) item.image!,
        ],
    };
    final result = <GeneratedPicture>[];
    for (final entry in offerPictures.entries) {
      final requestId = entry.key;
      if (conflictedRequestIds.contains(requestId)) continue;
      final ref = entry.value.reference;
      if (ref != null && cardRefs.contains(ref)) continue;

      final owner = requestOwners[requestId];
      final runningOwner = _uniqueRunningOwnerFor(requestId);
      if (runningOwner == _kConflictedRunningOwner) continue;
      if (owner != null) {
        if (owner == activeThreadId &&
            (runningOwner == null || runningOwner == activeThreadId)) {
          result.add(entry.value);
        }
      } else if (runningOwner == activeThreadId) {
        result.add(entry.value);
      }
    }
    return result;
  }

  static const String _kConflictedRunningOwner = '\u0000conflict';

  String? _uniqueRunningOwnerFor(String requestId) {
    String? found;
    for (final entry in runningThreads.entries) {
      if (entry.value != requestId) continue;
      if (found != null && found != entry.key) {
        return _kConflictedRunningOwner;
      }
      found = entry.key;
    }
    return found;
  }

  List<QuestionCardEntry> get questionCards {
    if (activeThreadId.isEmpty || trajectory.sessionId != activeThreadId) {
      return const <QuestionCardEntry>[];
    }
    final activeRunId = isRunning ? currentRequest?.requestId : null;
    return trajectory.questionCards(activeRunId);
  }

  Set<int> historicalItemIdsForThread(String threadId) =>
      historicalItemIds[threadId] ?? const <int>{};

  bool isHistoricalItem(String threadId, int itemId) =>
      historicalItemIds[threadId]?.contains(itemId) == true;

  /// True when [pendingId] currently has a live (non-historical) pending
  /// `ApprovalItem` row in the transcript of [threadId] (or [activeThreadId]).
  bool hasLivePendingApprovalRow(String pendingId, {String? threadId}) {
    final effectiveThreadId = (threadId == null || threadId.isEmpty)
        ? activeThreadId
        : threadId;
    final rows = effectiveThreadId == activeThreadId
        ? items
        : followedThreads[effectiveThreadId];
    if (rows == null) return false;
    final histIds = historicalItemIdsForThread(effectiveThreadId);
    return rows.any(
      (ConversationItem item) =>
          item is ApprovalItem &&
          item.pendingId == pendingId &&
          item.status == ConfirmationStatus.pending &&
          !histIds.contains(item.id),
    );
  }

  /// True when [pendingId] has already reached a terminal state in this connection generation.
  bool isApprovalTerminal(String pendingId) {
    if (approvalEvidence[pendingId]?.terminal == true) return true;
    for (final item in items) {
      if (item is ApprovalItem &&
          item.pendingId == pendingId &&
          item.status != ConfirmationStatus.pending) {
        return true;
      }
    }
    for (final threadItems in followedThreads.values) {
      for (final item in threadItems) {
        if (item is ApprovalItem &&
            item.pendingId == pendingId &&
            item.status != ConfirmationStatus.pending) {
          return true;
        }
      }
    }
    return false;
  }

  List<PendingApproval> get pendingApprovals {
    if (!connected) return const <PendingApproval>[];
    final byId = <String, PendingApproval>{};
    for (final req in reverseApprovals.values) {
      if (isApprovalTerminal(req.pendingId) ||
          isApprovalSuspended(req.pendingId)) {
        continue;
      }
      final threadItems =
          (req.threadId.isEmpty || req.threadId == activeThreadId)
              ? items
              : followedThreads[req.threadId];
      final effectiveThreadId =
          req.threadId.isEmpty ? activeThreadId : req.threadId;
      byId[req.pendingId] = resolveApprovalContext(
        pendingId: req.pendingId,
        threadId: req.threadId,
        itemId: req.itemId,
        domain: req.domain,
        mode: req.mode,
        alwaysAsk: req.alwaysAsk,
        fromReverseRpc: true,
        reverseToolName: req.toolName,
        reverseArgumentsJson: req.argumentsJson,
        threadItems: threadItems,
        historicalItemIds: historicalItemIdsForThread(effectiveThreadId),
        priorEvidence: approvalEvidence[req.pendingId],
        hasOlder: threadHasOlder[effectiveThreadId] == true,
      );
    }
    final activeHistoricalIds = historicalItemIdsForThread(activeThreadId);
    for (var i = 0; i < items.length; i++) {
      final item = items[i];
      if (item is ApprovalItem &&
          item.status == ConfirmationStatus.pending &&
          !isApprovalTerminal(item.pendingId) &&
          !isApprovalSuspended(item.pendingId) &&
          !byId.containsKey(item.pendingId)) {
        final ev = approvalEvidence[item.pendingId];
        final anchorIndex = findApprovalAnchorIndex(
          items,
          item.pendingId,
          historicalItemIds: activeHistoricalIds,
          liveAnchorItemId: ev?.liveAnchorItemId,
          reverseItemId: ev?.reverseItemId,
        );
        if (anchorIndex < 0) {
          // Only historical duplicate(s) are visible while a known live anchor
          // is off-window; never let a historical duplicate replace it.
          continue;
        }
        final anchor = items[anchorIndex] is ApprovalItem
            ? items[anchorIndex] as ApprovalItem
            : item;
        byId[item.pendingId] = resolveApprovalContext(
          pendingId: anchor.pendingId,
          threadId: activeThreadId,
          itemId: anchor.id,
          domain: anchor.domain,
          mode: anchor.mode,
          alwaysAsk: anchor.alwaysAsk,
          fromReverseRpc: false,
          threadItems: items,
          historicalItemIds: activeHistoricalIds,
          explicitApprovalIndex: anchorIndex,
          priorEvidence: ev,
          hasOlder: threadHasOlder[activeThreadId] == true,
        );
      }
    }
    for (final retained in retainedPendingApprovals.values) {
      if (isApprovalTerminal(retained.pendingId) ||
          isApprovalSuspended(retained.pendingId) ||
          byId.containsKey(retained.pendingId)) {
        continue;
      }
      final visibleThread = retained.threadId.isEmpty ||
          retained.threadId == activeThreadId ||
          followedThreads.containsKey(retained.threadId);
      if (!visibleThread) continue;
      final ev = approvalEvidence[retained.pendingId];
      final retainedEffectiveThreadId =
          retained.threadId.isEmpty ? activeThreadId : retained.threadId;
      final retainedThreadRows = retainedEffectiveThreadId == activeThreadId
          ? items
          : followedThreads[retainedEffectiveThreadId];
      final contradicted = isObservedToolContradictedInTranscript(
        threadItems: retainedThreadRows,
        approvalIndex: -1,
        evidence: ev,
        historicalItemIds: historicalItemIdsForThread(retainedEffectiveThreadId),
      );
      final priorAmbiguous =
          retained.contextAmbiguous || (ev?.ambiguous ?? false);
      var isAmbiguous = priorAmbiguous;
      var toolCallId = retained.toolCallId;
      var toolName = retained.toolName;
      var args = retained.argumentsJson;
      var domain = retained.domain;
      if (ev?.toolObservationRevoked == true ||
          ev?.staleTranscriptBlocked == true ||
          contradicted) {
        toolCallId = '';
        toolName = '';
        args = null;
      } else if (!isAmbiguous && ev != null) {
        final merged = reconcileApprovalWithEvidence(
          toolCallId: toolCallId,
          toolName: toolName,
          argumentsJson: args,
          domain: domain,
          evidence: ev,
        );
        if (merged.conflict) {
          isAmbiguous = true;
        } else {
          toolCallId = merged.toolCallId;
          toolName = merged.toolName;
          args = merged.argumentsJson;
          domain = merged.domain;
        }
      }
      byId[retained.pendingId] = PendingApproval(
        pendingId: retained.pendingId,
        threadId: retained.threadId,
        itemId: ev?.authoritativeAnchorItemId ?? retained.itemId,
        domain: domain,
        mode: retained.mode,
        toolCallId: isAmbiguous ? '' : toolCallId,
        toolName: isAmbiguous ? '' : toolName,
        argumentsJson: isAmbiguous ? null : args,
        alwaysAsk: retained.alwaysAsk,
        fromReverseRpc: retained.fromReverseRpc,
        contextAmbiguous: isAmbiguous,
      );
    }
    return byId.values.toList();
  }

  /// Synchronizes connection-generation-scoped [approvalEvidence] from current
  /// transcript rows and resolved pending approvals.
  BothyState withSyncedApprovalEvidence() =>
      syncApprovalEvidenceForState(this);

  /// Alias retained for callers expecting ambiguity latching terminology.
  BothyState withLatchedAmbiguity() => syncApprovalEvidenceForState(this);

  PendingApproval? pendingApprovalById(String pendingId) {
    for (final approval in pendingApprovals) {
      if (approval.pendingId == pendingId) return approval;
    }
    return null;
  }

  /// True only when a displayed transcript [ApprovalItem] row matches the
  /// effective actionable [PendingApproval] anchor (`effective.itemId == 0`
  /// or `effective.itemId == row.id`) and is neither terminal nor suspended.
  bool isApprovalRowActionable(ApprovalItem row) {
    if (!connected) return false;
    final evidence = approvalEvidence[row.pendingId];
    final effectiveStatus = canonicalApprovalStatus(row.status, evidence);
    if (effectiveStatus != ConfirmationStatus.pending ||
        evidence?.terminal == true ||
        isApprovalTerminal(row.pendingId) ||
        isApprovalSuspended(row.pendingId)) {
      return false;
    }
    final effective = pendingApprovalById(row.pendingId);
    if (effective == null) return false;
    return effective.itemId == 0 || effective.itemId == row.id;
  }

  PendingApproval? get nextApprovalModal {
    for (final approval in pendingApprovals) {
      if (!dismissedApprovalIds.contains(approval.pendingId) &&
          !respondingApprovalIds.contains(approval.pendingId)) {
        return approval;
      }
    }
    return null;
  }

  InteractionRequest? get nextInteractionModal {
    for (final request in pendingInteractions) {
      if (!dismissedInteractionIds.contains(request.interactionId)) {
        return request;
      }
    }
    return null;
  }

  bool isDeviceControlVisible(DeviceStatus device) =>
      features.contains(ServerFeatures.androidUse) ||
      features.contains(ServerFeatures.deviceMedia) ||
      device.isAndroid ||
      device.androidUseSupported ||
      device.deviceToolsSupported;

  bool isThreadRunning(String threadId) => runningThreads.containsKey(threadId);

  bool threadHasPendingApproval(String threadId) =>
      pendingApprovals.any((PendingApproval a) => a.threadId == threadId);

  factory BothyState.fromInitialize(
    InitializeResult result, {
    int connectionGeneration = 0,
    Map<String, ApprovalRequest> initialReverseApprovals =
        const <String, ApprovalRequest>{},
    Set<String> initialTerminalApprovalIds = const <String>{},
    Map<String, ApprovalEvidence> initialApprovalEvidence =
        const <String, ApprovalEvidence>{},
  }) {
    final snapshot = result.snapshot;
    final initialItems = snapshot.thread.threadId == snapshot.activeThreadId
        ? snapshot.thread.items
        : const <ConversationItem>[];
    final evidence = Map<String, ApprovalEvidence>.from(initialApprovalEvidence);
    for (final id in initialTerminalApprovalIds) {
      evidence[id] =
          (evidence[id] ?? ApprovalEvidence(pendingId: id)).markTerminal();
    }
    for (final item in initialItems) {
      if (item is ApprovalItem && item.pendingId.isNotEmpty) {
        final prev = evidence[item.pendingId];
        if (item.status != ConfirmationStatus.pending) {
          evidence[item.pendingId] =
              (prev ?? ApprovalEvidence(pendingId: item.pendingId)).markTerminal(
            threadId: snapshot.activeThreadId,
            anchorItemId: item.id,
            status: item.status,
          );
        } else if (prev == null || !prev.terminal) {
          evidence[item.pendingId] =
              (prev ?? ApprovalEvidence(pendingId: item.pendingId)).copyWith(
            threadId: snapshot.activeThreadId,
            anchorItemId: nextLiveAnchorId(prev, item.id),
            anchorIsLive: true,
            observedDomain: item.domain,
          );
        }
      }
    }
    final normalizedInitialItems =
        normalizeTerminalApprovalRows(initialItems, evidence);
    final preservedReverse = <String, ApprovalRequest>{};
    for (final entry in initialReverseApprovals.entries) {
      if (evidence[entry.key]?.terminal == true) continue;
      if (entry.value.threadId.isNotEmpty &&
          entry.value.threadId != snapshot.activeThreadId) {
        continue;
      }
      preservedReverse[entry.key] = entry.value;
      final prev = evidence[entry.key];
      final reqItemId = entry.value.itemId != 0 ? entry.value.itemId : null;
      if (prev == null) {
        evidence[entry.key] = ApprovalEvidence(
          pendingId: entry.key,
          threadId: entry.value.threadId.isEmpty
              ? snapshot.activeThreadId
              : entry.value.threadId,
          anchorItemId: reqItemId,
          reverseItemId: reqItemId,
          observedDomain: entry.value.domain,
        );
      } else {
        evidence[entry.key] = prev.copyWith(
          threadId: entry.value.threadId.isEmpty
              ? snapshot.activeThreadId
              : entry.value.threadId,
          anchorItemId: prev.anchorItemId ?? reqItemId,
          reverseItemId: reqItemId ?? prev.reverseItemId,
          observedDomain: entry.value.domain,
        );
      }
    }
    var state = BothyState(
      connectionPhase: ConnectionPhase.connected,
      connectionGeneration: connectionGeneration,
      protocolVersion: result.protocolVersion,
      serverInfo: result.serverInfo,
      features: result.serverInfo.features,
      sessions: snapshot.threads,
      sessionsLoading: snapshot.threadsLoading,
      activeThreadId: snapshot.activeThreadId,
      items: normalizedInitialItems,
      threadHasOlder: snapshot.thread.hasOlder
          ? <String, bool>{snapshot.thread.threadId: true}
          : const <String, bool>{},
      approvalEvidence: evidence,
      reverseApprovals: preservedReverse,
    );
    for (final section in snapshot.sections) {
      state = state.withSection(section);
    }
    return state.withSyncedApprovalEvidence();
  }

  BothyState withSection(StateSection section) =>
      applySectionToState(this, section);

  BothyState applyNotification(JsonRpcNotification notification) =>
      applyNotificationToState(this, notification);

  BothyState withOlderPage(
    ThreadSnapshot page,
    List<JsonRpcNotification> missed,
  ) =>
      applyOlderPageToState(this, page, missed);

  BothyState withThreadSelected(
    ThreadSnapshot thread, {
    bool allowAbsenceInference = true,
    bool isFresh = true,
    Set<String>? knownPendingIdsAtStart,
    bool preserveLoadedOlderPrefix = false,
  }) =>
      applyThreadSelectedToState(
        this,
        thread,
        allowAbsenceInference: allowAbsenceInference,
        isFresh: isFresh,
        knownPendingIdsAtStart: knownPendingIdsAtStart,
        preserveLoadedOlderPrefix: preserveLoadedOlderPrefix,
      );

  /// Reconciles approvals against a [ThreadSnapshot] strictly by freshness.
  /// [allowTargetContradictions] permits explicit negative evidence for an
  /// unchanged recovery target even when unrelated state has advanced.
  BothyState reconcileSnapshotApprovals(
    ThreadSnapshot thread, {
    bool updateTranscript = false,
    bool allowAbsenceInference = true,
    bool isFresh = true,
    Set<String>? knownPendingIdsAtStart,
    String? targetPendingId,
    bool allowTargetContradictions = false,
  }) =>
      reconcileSnapshotApprovalsForState(
        this,
        thread,
        updateTranscript: updateTranscript,
        allowAbsenceInference: allowAbsenceInference,
        isFresh: isFresh,
        knownPendingIdsAtStart: knownPendingIdsAtStart,
        targetPendingId: targetPendingId,
        allowTargetContradictions: allowTargetContradictions,
      );

  BothyState withApprovalResolved(ApprovalResolved resolved) =>
      applyApprovalResolvedToState(this, resolved);

  BothyState copyWith({
    ConnectionPhase? connectionPhase,
    int? connectionGeneration,
    String? connectionError,
    bool clearConnectionError = false,
    bool? isIosRuntimePending,
    int? protocolVersion,
    ServerInfo? serverInfo,
    Set<String>? features,
    List<SessionSummary>? sessions,
    bool? sessionsLoading,
    String? activeThreadId,
    List<ConversationItem>? items,
    Map<String, List<ConversationItem>>? followedThreads,
    Map<String, Set<int>>? historicalItemIds,
    Map<String, bool>? threadHasOlder,
    Set<String>? loadingOlderThreads,
    Map<int, bool>? folded,
    RunActivity? activity,
    String? activityTool,
    String? runtimeStatus,
    bool? isRunning,
    CurrentRequest? currentRequest,
    bool clearCurrentRequest = false,
    int? runStartedAtEpochMillis,
    bool clearRunStartedAt = false,
    RunResult? lastRun,
    bool clearLastRun = false,
    int? activeSessionCount,
    int? maxActiveSessions,
    Map<String, String>? runningThreads,
    String? providerLabel,
    bool? stream,
    bool? streamStateUncertain,
    bool? uncertainStreamTarget,
    bool clearUncertainStreamTarget = false,
    bool? simulated,
    String? configSource,
    ConfirmationMode? confirmationMode,
    ProviderEditState? configEditor,
    TokenUsageState? tokenUsage,
    ContextUsage? contextUsage,
    List<McpProviderState>? mcpProviders,
    Preferences? preferences,
    MemoryView? memory,
    int? usageRevision,
    Map<String, Offer>? offers,
    Map<String, GeneratedPicture>? offerPictures,
    Map<String, String>? requestOwners,
    Set<String>? conflictedRequestIds,
    TrajectorySnapshot? trajectory,
    Map<String, ExtensionSection>? extensions,
    Map<String, ApprovalEvidence>? approvalEvidence,
    Map<String, ApprovalRequest>? reverseApprovals,
    Map<String, PendingApproval>? retainedPendingApprovals,
    Set<String>? dismissedApprovalIds,
    Set<String>? respondingApprovalIds,
    List<InteractionRequest>? pendingInteractions,
    Set<String>? dismissedInteractionIds,
  }) =>
      BothyState(
        connectionPhase: connectionPhase ?? this.connectionPhase,
        connectionGeneration: connectionGeneration ?? this.connectionGeneration,
        connectionError: clearConnectionError
            ? null
            : (connectionError ?? this.connectionError),
        isIosRuntimePending: isIosRuntimePending ?? this.isIosRuntimePending,
        protocolVersion: protocolVersion ?? this.protocolVersion,
        serverInfo: serverInfo ?? this.serverInfo,
        features: features ?? this.features,
        sessions: sessions ?? this.sessions,
        sessionsLoading: sessionsLoading ?? this.sessionsLoading,
        activeThreadId: activeThreadId ?? this.activeThreadId,
        items: items ?? this.items,
        followedThreads: followedThreads ?? this.followedThreads,
        historicalItemIds: historicalItemIds ?? this.historicalItemIds,
        threadHasOlder: threadHasOlder ?? this.threadHasOlder,
        loadingOlderThreads: loadingOlderThreads ?? this.loadingOlderThreads,
        folded: folded ?? this.folded,
        activity: activity ?? this.activity,
        activityTool: activityTool ?? this.activityTool,
        runtimeStatus: runtimeStatus ?? this.runtimeStatus,
        isRunning: isRunning ?? this.isRunning,
        currentRequest:
            clearCurrentRequest ? null : (currentRequest ?? this.currentRequest),
        runStartedAtEpochMillis: clearRunStartedAt
            ? null
            : (runStartedAtEpochMillis ?? this.runStartedAtEpochMillis),
        lastRun: clearLastRun ? null : (lastRun ?? this.lastRun),
        activeSessionCount: activeSessionCount ?? this.activeSessionCount,
        maxActiveSessions: maxActiveSessions ?? this.maxActiveSessions,
        runningThreads: runningThreads ?? this.runningThreads,
        providerLabel: providerLabel ?? this.providerLabel,
        stream: stream ?? this.stream,
        streamStateUncertain:
            streamStateUncertain ?? this.streamStateUncertain,
        uncertainStreamTarget: clearUncertainStreamTarget
            ? null
            : (uncertainStreamTarget ?? this.uncertainStreamTarget),
        simulated: simulated ?? this.simulated,
        configSource: configSource ?? this.configSource,
        confirmationMode: confirmationMode ?? this.confirmationMode,
        configEditor: configEditor ?? this.configEditor,
        tokenUsage: tokenUsage ?? this.tokenUsage,
        contextUsage: contextUsage ?? this.contextUsage,
        mcpProviders: mcpProviders ?? this.mcpProviders,
        preferences: preferences ?? this.preferences,
        memory: memory ?? this.memory,
        usageRevision: usageRevision ?? this.usageRevision,
        offers: offers ?? this.offers,
        offerPictures: offerPictures ?? this.offerPictures,
        requestOwners: requestOwners ?? this.requestOwners,
        conflictedRequestIds:
            conflictedRequestIds ?? this.conflictedRequestIds,
        trajectory: trajectory ?? this.trajectory,
        extensions: extensions ?? this.extensions,
        approvalEvidence: approvalEvidence ?? this.approvalEvidence,
        reverseApprovals: reverseApprovals ?? this.reverseApprovals,
        retainedPendingApprovals:
            retainedPendingApprovals ?? this.retainedPendingApprovals,
        dismissedApprovalIds: dismissedApprovalIds ?? this.dismissedApprovalIds,
        respondingApprovalIds:
            respondingApprovalIds ?? this.respondingApprovalIds,
        pendingInteractions: pendingInteractions ?? this.pendingInteractions,
        dismissedInteractionIds:
            dismissedInteractionIds ?? this.dismissedInteractionIds,
      );
}

/// Picks the preferred pending [ApprovalItem] per `pendingId` from [rows],
/// preferring durable rows (`id > 0`) over ephemeral rows (`id <= 0`).
Map<String, ApprovalItem> pickPreferredPendingRows(List<ConversationItem> rows) {
  final result = <String, ApprovalItem>{};
  for (final item in rows) {
    if (item is ApprovalItem &&
        item.pendingId.isNotEmpty &&
        item.status == ConfirmationStatus.pending) {
      final existing = result[item.pendingId];
      if (existing == null || item.id > 0 || existing.id <= 0) {
        result[item.pendingId] = item;
      }
    }
  }
  return result;
}
