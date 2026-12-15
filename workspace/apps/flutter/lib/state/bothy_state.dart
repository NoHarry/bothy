import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import '../protocol/settings_models.dart';
import '../transport/device_bridge.dart';
import 'approval_context.dart';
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
    this.reverseApprovals = const <String, ApprovalRequest>{},
    this.terminalApprovalIds = const <String>{},
    this.suspendedApprovalIds = const <String>{},
    this.ambiguousApprovalIds = const <String>{},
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

  final Map<String, ApprovalRequest> reverseApprovals;
  final Set<String> terminalApprovalIds;
  final Set<String> suspendedApprovalIds;
  final Set<String> ambiguousApprovalIds;
  final Map<String, PendingApproval> retainedPendingApprovals;
  final Set<String> dismissedApprovalIds;
  final Set<String> respondingApprovalIds;
  final List<InteractionRequest> pendingInteractions;
  final Set<String> dismissedInteractionIds;

  bool get connected => connectionPhase == ConnectionPhase.connected;

  bool isFolded(ConversationItem item) =>
      folded[item.id] ?? item.foldedByDefault;

  bool get hasOlderForActive => threadHasOlder[activeThreadId] == true;

  bool get isLoadingOlderForActive =>
      loadingOlderThreads.contains(activeThreadId);

  bool get canLoadOlder =>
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

  /// True when [pendingId] currently has a live pending `ApprovalItem` row in
  /// the transcript of [threadId] (or [activeThreadId] when omitted/empty).
  bool hasLivePendingApprovalRow(String pendingId, {String? threadId}) {
    final rows = (threadId == null ||
            threadId.isEmpty ||
            threadId == activeThreadId)
        ? items
        : followedThreads[threadId];
    if (rows == null) return false;
    return rows.any(
      (ConversationItem item) =>
          item is ApprovalItem &&
          item.pendingId == pendingId &&
          item.status == ConfirmationStatus.pending,
    );
  }

  /// True when [pendingId] has already reached a terminal state in this connection generation.
  bool isApprovalTerminal(String pendingId) {
    if (terminalApprovalIds.contains(pendingId)) return true;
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
    final byId = <String, PendingApproval>{};
    for (final req in reverseApprovals.values) {
      if (isApprovalTerminal(req.pendingId) ||
          suspendedApprovalIds.contains(req.pendingId)) {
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
        priorContextAmbiguous: ambiguousApprovalIds.contains(req.pendingId),
        hasOlder: threadHasOlder[effectiveThreadId] == true,
      );
    }
    for (var i = 0; i < items.length; i++) {
      final item = items[i];
      if (item is ApprovalItem &&
          item.status == ConfirmationStatus.pending &&
          !isApprovalTerminal(item.pendingId) &&
          !suspendedApprovalIds.contains(item.pendingId) &&
          !byId.containsKey(item.pendingId)) {
        byId[item.pendingId] = resolveApprovalContext(
          pendingId: item.pendingId,
          threadId: activeThreadId,
          itemId: item.id,
          domain: item.domain,
          mode: item.mode,
          alwaysAsk: item.alwaysAsk,
          fromReverseRpc: false,
          threadItems: items,
          explicitApprovalIndex: i,
          priorContextAmbiguous: ambiguousApprovalIds.contains(item.pendingId),
          hasOlder: threadHasOlder[activeThreadId] == true,
        );
      }
    }
    for (final retained in retainedPendingApprovals.values) {
      if (isApprovalTerminal(retained.pendingId) ||
          suspendedApprovalIds.contains(retained.pendingId) ||
          byId.containsKey(retained.pendingId)) {
        continue;
      }
      final visibleThread = retained.threadId.isEmpty ||
          retained.threadId == activeThreadId ||
          followedThreads.containsKey(retained.threadId);
      if (!visibleThread) continue;
      final isAmbiguous = retained.contextAmbiguous ||
          ambiguousApprovalIds.contains(retained.pendingId);
      byId[retained.pendingId] = isAmbiguous && !retained.contextAmbiguous
          ? PendingApproval(
              pendingId: retained.pendingId,
              threadId: retained.threadId,
              itemId: retained.itemId,
              domain: retained.domain,
              mode: retained.mode,
              toolName: '',
              argumentsJson: null,
              alwaysAsk: retained.alwaysAsk,
              fromReverseRpc: retained.fromReverseRpc,
              contextAmbiguous: true,
            )
          : retained;
    }
    return byId.values.toList();
  }

  /// Returns a state whose [ambiguousApprovalIds] latches every currently
  /// ambiguous pending approval while pruning terminal/untracked IDs and
  /// clearing an entry only when its live anchor resolves unambiguously.
  BothyState withLatchedAmbiguity() {
    final currentPending = pendingApprovals;
    final livePendingRowIds = <String>{
      for (final item in items)
        if (item is ApprovalItem && item.status == ConfirmationStatus.pending)
          item.pendingId,
      for (final rows in followedThreads.values)
        for (final item in rows)
          if (item is ApprovalItem && item.status == ConfirmationStatus.pending)
            item.pendingId,
    };
    final nextAmbiguous = Set<String>.from(ambiguousApprovalIds)
      ..removeWhere(
        (String id) =>
            isApprovalTerminal(id) ||
            (!reverseApprovals.containsKey(id) &&
                !suspendedApprovalIds.contains(id) &&
                !retainedPendingApprovals.containsKey(id) &&
                !livePendingRowIds.contains(id)),
      );
    for (final approval in currentPending) {
      if (approval.contextAmbiguous) {
        nextAmbiguous.add(approval.pendingId);
      } else {
        nextAmbiguous.remove(approval.pendingId);
      }
    }
    if (nextAmbiguous.length == ambiguousApprovalIds.length &&
        nextAmbiguous.containsAll(ambiguousApprovalIds)) {
      return this;
    }
    return copyWith(ambiguousApprovalIds: nextAmbiguous);
  }

  PendingApproval? pendingApprovalById(String pendingId) {
    for (final approval in pendingApprovals) {
      if (approval.pendingId == pendingId) return approval;
    }
    return null;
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
  }) {
    final snapshot = result.snapshot;
    final initialItems = snapshot.thread.threadId == snapshot.activeThreadId
        ? snapshot.thread.items
        : const <ConversationItem>[];
    final terminalIds = <String>{
      ...initialTerminalApprovalIds,
      for (final item in initialItems)
        if (item is ApprovalItem && item.status != ConfirmationStatus.pending)
          item.pendingId,
    };
    final preservedReverse = <String, ApprovalRequest>{
      for (final entry in initialReverseApprovals.entries)
        if (!terminalIds.contains(entry.key) &&
            (entry.value.threadId.isEmpty ||
                entry.value.threadId == snapshot.activeThreadId))
          entry.key: entry.value,
    };
    var state = BothyState(
      connectionPhase: ConnectionPhase.connected,
      connectionGeneration: connectionGeneration,
      protocolVersion: result.protocolVersion,
      serverInfo: result.serverInfo,
      features: result.serverInfo.features,
      sessions: snapshot.threads,
      sessionsLoading: snapshot.threadsLoading,
      activeThreadId: snapshot.activeThreadId,
      items: initialItems,
      threadHasOlder: snapshot.thread.hasOlder
          ? <String, bool>{snapshot.thread.threadId: true}
          : const <String, bool>{},
      reverseApprovals: preservedReverse,
      terminalApprovalIds: terminalIds,
    );
    for (final section in snapshot.sections) {
      state = state.withSection(section);
    }
    return state.withLatchedAmbiguity();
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
  }) {
    final priorPending = pendingApprovals;
    final nextAmbiguous = Set<String>.from(ambiguousApprovalIds);
    for (final approval in priorPending) {
      if (approval.contextAmbiguous) {
        nextAmbiguous.add(approval.pendingId);
      }
    }

    var nextItems = thread.items;
    var nextHasOlder = thread.hasOlder;
    if (preserveLoadedOlderPrefix &&
        thread.threadId == activeThreadId &&
        thread.hasOlder &&
        thread.items.isNotEmpty &&
        items.isNotEmpty) {
      final boundaryIdx = items.indexWhere(
        (ConversationItem i) => i.id == thread.items.first.id,
      );
      if (boundaryIdx > 0) {
        final snapshotIds = thread.items.map((ConversationItem i) => i.id).toSet();
        final olderPrefix = items
            .sublist(0, boundaryIdx)
            .where((ConversationItem i) => !snapshotIds.contains(i.id))
            .toList();
        if (olderPrefix.isNotEmpty) {
          nextItems = <ConversationItem>[...olderPrefix, ...thread.items];
          nextHasOlder = threadHasOlder[thread.threadId] ?? thread.hasOlder;
        }
      }
    }

    final nextFollowed = Map<String, List<ConversationItem>>.from(followedThreads);
    if (nextFollowed.containsKey(thread.threadId)) {
      nextFollowed[thread.threadId] = nextItems;
    }
    final pendingInSnapshot = <String>{
      for (final item in nextItems)
        if (item is ApprovalItem && item.status == ConfirmationStatus.pending)
          item.pendingId,
    };
    final nextTerminal = Set<String>.from(terminalApprovalIds);
    for (final item in nextItems) {
      if (item is ApprovalItem && item.status != ConfirmationStatus.pending) {
        nextTerminal.add(item.pendingId);
      }
    }
    bool canInferAbsenceFor(String id) =>
        allowAbsenceInference &&
        !thread.hasOlder &&
        (knownPendingIdsAtStart == null || knownPendingIdsAtStart.contains(id));

    final nextReverse = <String, ApprovalRequest>{};
    final nextSuspended = Set<String>.from(suspendedApprovalIds);
    if (isFresh) {
      nextSuspended.removeAll(pendingInSnapshot);
    }
    final droppedIds = <String>{};
    for (final entry in reverseApprovals.entries) {
      final id = entry.key;
      final req = entry.value;
      if (nextTerminal.contains(id)) {
        droppedIds.add(id);
        continue;
      }
      if (req.threadId == thread.threadId) {
        if (!pendingInSnapshot.contains(id) && canInferAbsenceFor(id)) {
          // Fresh non-paged snapshot of this thread no longer has pendingId as pending.
          nextTerminal.add(id);
          droppedIds.add(id);
          continue;
        }
        nextReverse[id] = req;
      } else if (nextFollowed.containsKey(req.threadId)) {
        nextReverse[id] = req;
      } else {
        // Switching away from an unfollowed thread: drop live reverse handle so
        // an approval resolved while viewing another thread cannot stay actionable.
        droppedIds.add(id);
      }
    }

    final nextRetained = <String, PendingApproval>{};
    for (final entry in retainedPendingApprovals.entries) {
      final id = entry.key;
      final retained = entry.value;
      if (nextTerminal.contains(id) ||
          pendingInSnapshot.contains(id) ||
          nextReverse.containsKey(id)) {
        continue;
      }
      final belongsToSelected = retained.threadId == thread.threadId ||
          (retained.threadId.isEmpty && thread.threadId == activeThreadId);
      if (belongsToSelected) {
        if (canInferAbsenceFor(id)) {
          nextTerminal.add(id);
          droppedIds.add(id);
        } else {
          nextRetained[id] = retained;
        }
      } else if (nextFollowed.containsKey(retained.threadId)) {
        nextRetained[id] = retained;
      } else {
        droppedIds.add(id);
      }
    }
    final refreshingVisibleThread = thread.threadId == activeThreadId ||
        followedThreads.containsKey(thread.threadId);
    if (refreshingVisibleThread) {
      for (final approval in priorPending) {
        final belongsToSelected = approval.threadId == thread.threadId ||
            (approval.threadId.isEmpty && thread.threadId == activeThreadId);
        if (!belongsToSelected ||
            approval.fromReverseRpc ||
            nextReverse.containsKey(approval.pendingId) ||
            nextTerminal.contains(approval.pendingId) ||
            nextSuspended.contains(approval.pendingId) ||
            pendingInSnapshot.contains(approval.pendingId)) {
          continue;
        }
        if (thread.hasOlder || !canInferAbsenceFor(approval.pendingId)) {
          nextRetained[approval.pendingId] = approval;
        } else {
          nextTerminal.add(approval.pendingId);
          droppedIds.add(approval.pendingId);
        }
      }
    }

    nextSuspended
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    nextAmbiguous
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    nextRetained.removeWhere(
      (String id, _) => droppedIds.contains(id) || nextTerminal.contains(id),
    );
    final nextDismissed = Set<String>.from(dismissedApprovalIds)
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    final nextResponding = Set<String>.from(respondingApprovalIds)
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    return copyWith(
      activeThreadId: thread.threadId,
      items: nextItems,
      folded: thread.threadId == activeThreadId ? folded : const <int, bool>{},
      followedThreads: nextFollowed,
      threadHasOlder: <String, bool>{
        ...threadHasOlder,
        thread.threadId: nextHasOlder,
      },
      reverseApprovals: nextReverse,
      terminalApprovalIds: nextTerminal,
      suspendedApprovalIds: nextSuspended,
      ambiguousApprovalIds: nextAmbiguous,
      retainedPendingApprovals: nextRetained,
      dismissedApprovalIds: nextDismissed,
      respondingApprovalIds: nextResponding,
    ).withLatchedAmbiguity();
  }

  /// Reconciles approvals against a [ThreadSnapshot] strictly by freshness.
  ///
  /// Explicitly terminal confirmation rows in [thread] are always applied,
  /// whereas absence-based terminalization is ONLY allowed when:
  /// - [allowAbsenceInference] is true (transcript & approval revisions did not move),
  /// - `thread.hasOlder` is false (complete non-paged snapshot),
  /// - `pendingId` existed in [knownPendingIdsAtStart] (did not arrive mid-read), and
  /// - [targetPendingId] is either null or matches `pendingId` (targeted recovery).
  ///
  /// Unsuspension NEVER happens on stale snapshots (`!isFresh`), targeted
  /// recovery reads (`targetPendingId != null`), or snapshots that do not
  /// actually replace/incorporate the pending row into the thread transcript.
  BothyState reconcileSnapshotApprovals(
    ThreadSnapshot thread, {
    bool updateTranscript = false,
    bool allowAbsenceInference = true,
    bool isFresh = true,
    Set<String>? knownPendingIdsAtStart,
    String? targetPendingId,
  }) {
    if (updateTranscript && thread.threadId == activeThreadId) {
      return withThreadSelected(
        thread,
        allowAbsenceInference: allowAbsenceInference,
        isFresh: isFresh,
        knownPendingIdsAtStart: knownPendingIdsAtStart,
        preserveLoadedOlderPrefix: true,
      );
    }
    final pendingInSnapshot = <String>{
      for (final item in thread.items)
        if (item is ApprovalItem && item.status == ConfirmationStatus.pending)
          item.pendingId,
    };
    final terminalStatuses = <String, ConfirmationStatus>{
      for (final item in thread.items)
        if (item is ApprovalItem && item.status != ConfirmationStatus.pending)
          item.pendingId: item.status,
    };
    bool canInferAbsenceFor(String id) =>
        allowAbsenceInference &&
        !thread.hasOlder &&
        (knownPendingIdsAtStart == null || knownPendingIdsAtStart.contains(id)) &&
        (targetPendingId == null || targetPendingId == id);

    final nextTerminal = <String>{...terminalApprovalIds, ...terminalStatuses.keys};
    final nextReverse = Map<String, ApprovalRequest>.from(reverseApprovals);
    final nextSuspended = Set<String>.from(suspendedApprovalIds);
    final nextRetained =
        Map<String, PendingApproval>.from(retainedPendingApprovals);
    final droppedIds = <String>{};
    for (final entry in reverseApprovals.entries) {
      final id = entry.key;
      if (nextTerminal.contains(id)) {
        nextReverse.remove(id);
        droppedIds.add(id);
      } else if (entry.value.threadId == thread.threadId &&
          !pendingInSnapshot.contains(id) &&
          canInferAbsenceFor(id)) {
        nextTerminal.add(id);
        nextReverse.remove(id);
        droppedIds.add(id);
      }
    }
    for (final entry in retainedPendingApprovals.entries) {
      final id = entry.key;
      final retained = entry.value;
      final belongsToTarget = retained.threadId == thread.threadId ||
          (retained.threadId.isEmpty && thread.threadId == activeThreadId);
      if (nextTerminal.contains(id)) {
        nextRetained.remove(id);
        droppedIds.add(id);
      } else if (belongsToTarget &&
          !pendingInSnapshot.contains(id) &&
          canInferAbsenceFor(id)) {
        nextTerminal.add(id);
        nextRetained.remove(id);
        droppedIds.add(id);
      }
    }
    var nextItems = items;
    if (thread.threadId == activeThreadId) {
      var changed = false;
      final updated = items.map((ConversationItem item) {
        if (item is ApprovalItem && item.status == ConfirmationStatus.pending) {
          final terminalStatus = terminalStatuses[item.pendingId];
          if (terminalStatus != null) {
            changed = true;
            return ApprovalItem(
              id: item.id,
              pendingId: item.pendingId,
              domain: item.domain,
              mode: item.mode,
              status: terminalStatus,
              createdAt: item.createdAt,
              resolvedAt: item.resolvedAt,
              alwaysAsk: item.alwaysAsk,
              turnId: item.turnId,
              at: item.at,
            );
          }
          if (!pendingInSnapshot.contains(item.pendingId) &&
              canInferAbsenceFor(item.pendingId)) {
            nextTerminal.add(item.pendingId);
            droppedIds.add(item.pendingId);
          }
        }
        return item;
      }).toList();
      if (changed) nextItems = updated;
    }
    final nextFollowed = Map<String, List<ConversationItem>>.from(followedThreads);
    final replacedFollowedTranscript = thread.threadId != activeThreadId &&
        nextFollowed.containsKey(thread.threadId) &&
        isFresh &&
        allowAbsenceInference &&
        !thread.hasOlder &&
        targetPendingId == null;
    if (replacedFollowedTranscript) {
      nextFollowed[thread.threadId] = thread.items;
      nextSuspended.removeAll(pendingInSnapshot);
      nextRetained.removeWhere((String id, _) => pendingInSnapshot.contains(id));
    }
    nextSuspended
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    final nextAmbiguous = Set<String>.from(ambiguousApprovalIds)
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    nextRetained.removeWhere(
      (String id, _) => droppedIds.contains(id) || nextTerminal.contains(id),
    );
    final nextDismissed = Set<String>.from(dismissedApprovalIds)
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    final nextResponding = Set<String>.from(respondingApprovalIds)
      ..removeAll(droppedIds)
      ..removeAll(nextTerminal);
    return copyWith(
      items: nextItems,
      followedThreads: nextFollowed,
      reverseApprovals: nextReverse,
      terminalApprovalIds: nextTerminal,
      suspendedApprovalIds: nextSuspended,
      ambiguousApprovalIds: nextAmbiguous,
      retainedPendingApprovals: nextRetained,
      dismissedApprovalIds: nextDismissed,
      respondingApprovalIds: nextResponding,
    ).withLatchedAmbiguity();
  }

  BothyState withApprovalResolved(ApprovalResolved resolved) {
    final nextTerminal = <String>{...terminalApprovalIds, resolved.pendingId};
    final nextReverse = Map<String, ApprovalRequest>.from(reverseApprovals)
      ..remove(resolved.pendingId);
    final nextSuspended = Set<String>.from(suspendedApprovalIds)
      ..remove(resolved.pendingId);
    final nextAmbiguous = Set<String>.from(ambiguousApprovalIds)
      ..remove(resolved.pendingId);
    final nextRetained =
        Map<String, PendingApproval>.from(retainedPendingApprovals)
          ..remove(resolved.pendingId);
    final nextDismissed = Set<String>.from(dismissedApprovalIds)
      ..remove(resolved.pendingId);
    final nextResponding = Set<String>.from(respondingApprovalIds)
      ..remove(resolved.pendingId);
    List<ConversationItem> markResolved(List<ConversationItem> list) =>
        list.map((ConversationItem item) {
          if (item is ApprovalItem && item.pendingId == resolved.pendingId) {
            return ApprovalItem(
              id: item.id,
              pendingId: item.pendingId,
              domain: item.domain,
              mode: item.mode,
              status: resolved.status,
              createdAt: item.createdAt,
              resolvedAt: item.resolvedAt,
              alwaysAsk: item.alwaysAsk,
              turnId: item.turnId,
              at: item.at,
            );
          }
          return item;
        }).toList();
    final updatedItems = markResolved(items);
    final updatedFollowed = <String, List<ConversationItem>>{
      for (final entry in followedThreads.entries)
        entry.key: markResolved(entry.value),
    };
    return copyWith(
      reverseApprovals: nextReverse,
      terminalApprovalIds: nextTerminal,
      suspendedApprovalIds: nextSuspended,
      ambiguousApprovalIds: nextAmbiguous,
      retainedPendingApprovals: nextRetained,
      dismissedApprovalIds: nextDismissed,
      respondingApprovalIds: nextResponding,
      items: updatedItems,
      followedThreads: updatedFollowed,
    );
  }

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
    Map<String, ApprovalRequest>? reverseApprovals,
    Set<String>? terminalApprovalIds,
    Set<String>? suspendedApprovalIds,
    Set<String>? ambiguousApprovalIds,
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
        reverseApprovals: reverseApprovals ?? this.reverseApprovals,
        terminalApprovalIds: terminalApprovalIds ?? this.terminalApprovalIds,
        suspendedApprovalIds:
            suspendedApprovalIds ?? this.suspendedApprovalIds,
        ambiguousApprovalIds:
            ambiguousApprovalIds ?? this.ambiguousApprovalIds,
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
