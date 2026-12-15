import '../protocol/interaction_models.dart';
import '../protocol/json_rpc.dart';
import '../protocol/models.dart';
import '../protocol/settings_models.dart';
import '../transport/device_bridge.dart';
import 'bothy_reducer.dart';

/// Lifecycle phase of the transport/protocol session.
enum ConnectionPhase { disconnected, connecting, connected, error }

/// Unified pending tool approval reconciled from reverse RPC `approval/request`
/// and/or pending transcript `ApprovalItem` rows (with correlated `ToolCallItem` context).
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

  /// True when enough tool context is known to let the user make an informed approval.
  bool get hasEssentialContext => toolName.trim().isNotEmpty;
}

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
    this.trajectory = const TrajectorySnapshot(),
    this.extensions = const <String, ExtensionSection>{},
    this.reverseApprovals = const <String, ApprovalRequest>{},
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
  final TrajectorySnapshot trajectory;
  final Map<String, ExtensionSection> extensions;

  final Map<String, ApprovalRequest> reverseApprovals;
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

  /// Generated pictures scoped to the active session/offers (excluding unrelated A2A tasks
  /// and images already rendered inside [activeOffer] cards).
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
    final activeKeys = <String>{
      activeThreadId,
      if (offer != null && offer.turnId.isNotEmpty) offer.turnId,
      for (final item in items) ...<String>[
        if (item.turnId != null && item.turnId!.isNotEmpty) item.turnId!,
        if (item is ToolCallItem && item.toolCallId.isNotEmpty) item.toolCallId,
      ],
    };
    final result = <GeneratedPicture>[];
    for (final entry in offerPictures.entries) {
      final ref = entry.value.reference;
      if (ref != null && cardRefs.contains(ref)) continue;
      final belongsToActive = activeKeys.contains(entry.key) ||
          (ref != null && ref.contains('/$activeThreadId/'));
      if (belongsToActive) {
        result.add(entry.value);
      }
    }
    return result;
  }

  List<QuestionCardEntry> get questionCards {
    if (activeThreadId.isEmpty || trajectory.sessionId != activeThreadId) {
      return const <QuestionCardEntry>[];
    }
    final activeRunId = isRunning ? currentRequest?.requestId : null;
    return trajectory.questionCards(activeRunId);
  }

  List<PendingApproval> get pendingApprovals {
    final byId = <String, PendingApproval>{};
    for (final req in reverseApprovals.values) {
      var toolName = req.toolName;
      var argumentsJson = req.argumentsJson;
      if (toolName.trim().isEmpty || argumentsJson == null) {
        final threadItems = req.threadId == activeThreadId
            ? items
            : followedThreads[req.threadId];
        if (threadItems != null) {
          final approvalIndex = threadItems.indexWhere(
            (ConversationItem i) =>
                i is ApprovalItem && i.pendingId == req.pendingId,
          );
          final turnId = approvalIndex >= 0 ? threadItems[approvalIndex].turnId : null;
          final matched = _correlateToolCall(
            threadItems,
            approvalIndex: approvalIndex,
            turnId: turnId,
            domain: req.domain,
          );
          if (toolName.trim().isEmpty && matched != null) {
            toolName = matched.toolName;
          }
          if ((argumentsJson == null || argumentsJson.trim().isEmpty) &&
              matched != null) {
            argumentsJson = matched.argumentsJson;
          }
        }
      }
      byId[req.pendingId] = PendingApproval(
        pendingId: req.pendingId,
        threadId: req.threadId,
        itemId: req.itemId,
        domain: req.domain,
        mode: req.mode,
        toolName: toolName,
        argumentsJson: argumentsJson,
        alwaysAsk: req.alwaysAsk,
        fromReverseRpc: true,
      );
    }
    for (var i = 0; i < items.length; i++) {
      final item = items[i];
      if (item is ApprovalItem &&
          item.status == ConfirmationStatus.pending &&
          !byId.containsKey(item.pendingId)) {
        final matched = _correlateToolCall(
          items,
          approvalIndex: i,
          turnId: item.turnId,
          domain: item.domain,
        );
        byId[item.pendingId] = PendingApproval(
          pendingId: item.pendingId,
          threadId: activeThreadId,
          itemId: item.id,
          domain: item.domain,
          mode: item.mode,
          toolName: matched?.toolName ?? '',
          argumentsJson: matched?.argumentsJson,
          alwaysAsk: item.alwaysAsk,
          fromReverseRpc: false,
        );
      }
    }
    return byId.values.toList();
  }

  PendingApproval? pendingApprovalById(String pendingId) {
    for (final approval in pendingApprovals) {
      if (approval.pendingId == pendingId) return approval;
    }
    return null;
  }

  PendingApproval? get nextApprovalModal {
    for (final approval in pendingApprovals) {
      if (!dismissedApprovalIds.contains(approval.pendingId)) return approval;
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
  }) {
    final snapshot = result.snapshot;
    final initialItems = snapshot.thread.threadId == snapshot.activeThreadId
        ? snapshot.thread.items
        : const <ConversationItem>[];
    final terminalIds = <String>{
      for (final item in initialItems)
        if (item is ApprovalItem && item.status != ConfirmationStatus.pending)
          item.pendingId,
    };
    final preservedReverse = <String, ApprovalRequest>{
      for (final entry in initialReverseApprovals.entries)
        if (!terminalIds.contains(entry.key)) entry.key: entry.value,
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
    );
    for (final section in snapshot.sections) {
      state = state.withSection(section);
    }
    return state;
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

  BothyState withThreadSelected(ThreadSnapshot thread) {
    final nextFollowed = Map<String, List<ConversationItem>>.from(followedThreads);
    if (nextFollowed.containsKey(thread.threadId)) {
      nextFollowed[thread.threadId] = thread.items;
    }
    final terminalIds = <String>{
      for (final item in thread.items)
        if (item is ApprovalItem && item.status != ConfirmationStatus.pending)
          item.pendingId,
    };
    var nextReverse = reverseApprovals;
    var nextResponding = respondingApprovalIds;
    if (terminalIds.isNotEmpty) {
      nextReverse = Map<String, ApprovalRequest>.from(reverseApprovals)
        ..removeWhere((String id, ApprovalRequest _) => terminalIds.contains(id));
      nextResponding = Set<String>.from(respondingApprovalIds)
        ..removeAll(terminalIds);
    }
    return copyWith(
      activeThreadId: thread.threadId,
      items: thread.items,
      folded: thread.threadId == activeThreadId ? folded : const <int, bool>{},
      followedThreads: nextFollowed,
      threadHasOlder: <String, bool>{
        ...threadHasOlder,
        thread.threadId: thread.hasOlder,
      },
      reverseApprovals: nextReverse,
      respondingApprovalIds: nextResponding,
    );
  }

  BothyState withApprovalResolved(ApprovalResolved resolved) {
    final nextReverse = Map<String, ApprovalRequest>.from(reverseApprovals)
      ..remove(resolved.pendingId);
    final nextDismissed = Set<String>.from(dismissedApprovalIds)
      ..remove(resolved.pendingId);
    final nextResponding = Set<String>.from(respondingApprovalIds)
      ..remove(resolved.pendingId);
    final updatedItems = items.map((ConversationItem item) {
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
    return copyWith(
      reverseApprovals: nextReverse,
      dismissedApprovalIds: nextDismissed,
      respondingApprovalIds: nextResponding,
      items: updatedItems,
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
    TrajectorySnapshot? trajectory,
    Map<String, ExtensionSection>? extensions,
    Map<String, ApprovalRequest>? reverseApprovals,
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
        trajectory: trajectory ?? this.trajectory,
        extensions: extensions ?? this.extensions,
        reverseApprovals: reverseApprovals ?? this.reverseApprovals,
        dismissedApprovalIds: dismissedApprovalIds ?? this.dismissedApprovalIds,
        respondingApprovalIds:
            respondingApprovalIds ?? this.respondingApprovalIds,
        pendingInteractions: pendingInteractions ?? this.pendingInteractions,
        dismissedInteractionIds:
            dismissedInteractionIds ?? this.dismissedInteractionIds,
      );

  static ToolCallItem? _correlateToolCall(
    List<ConversationItem> threadItems, {
    required int approvalIndex,
    required String? turnId,
    required String domain,
  }) {
    final candidates = <(int, ToolCallItem)>[];
    if (turnId != null && turnId.isNotEmpty) {
      for (var i = 0; i < threadItems.length; i++) {
        final item = threadItems[i];
        if (item is ToolCallItem && item.turnId == turnId) {
          candidates.add((i, item));
        }
      }
    } else {
      final start =
          approvalIndex >= 0 ? approvalIndex : threadItems.length - 1;
      for (var i = start; i >= 0; i--) {
        final item = threadItems[i];
        if (item is UserMessageItem) break;
        if (item is ToolCallItem) candidates.add((i, item));
      }
      if (candidates.isEmpty && approvalIndex >= 0) {
        for (var i = approvalIndex + 1; i < threadItems.length; i++) {
          final item = threadItems[i];
          if (item is UserMessageItem) break;
          if (item is ToolCallItem) candidates.add((i, item));
        }
      }
    }
    if (candidates.isEmpty) return null;

    final lowerDomain = domain.trim().toLowerCase();
    bool matchesDomain(ToolCallItem t) =>
        lowerDomain.isNotEmpty &&
        t.toolName.toLowerCase().contains(lowerDomain);

    ToolCallItem? pickNearest(Iterable<(int, ToolCallItem)> list) {
      final itemsList = list.toList();
      if (itemsList.isEmpty) return null;
      if (approvalIndex < 0) return itemsList.last.$2;
      itemsList.sort(((int, ToolCallItem) a, (int, ToolCallItem) b) {
        final da = (a.$1 - approvalIndex).abs();
        final db = (b.$1 - approvalIndex).abs();
        return da.compareTo(db);
      });
      return itemsList.first.$2;
    }

    final running = candidates.where(
      ((int, ToolCallItem) c) => c.$2.status == ToolCallStatus.running,
    );
    final runningDomain =
        running.where(((int, ToolCallItem) c) => matchesDomain(c.$2));
    final pending = candidates.where(
      ((int, ToolCallItem) c) => c.$2.finishedAt == null,
    );
    final pendingDomain =
        pending.where(((int, ToolCallItem) c) => matchesDomain(c.$2));

    return pickNearest(runningDomain) ??
        pickNearest(running) ??
        pickNearest(pendingDomain) ??
        pickNearest(pending);
  }
}
