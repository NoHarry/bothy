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

/// Immutable client-local UI state projected from KMP 1.0 Protocol v3 (`PROTOCOL_VERSION = 3`).
class BothyState {
  const BothyState({
    this.connectionPhase = ConnectionPhase.disconnected,
    this.connectionGeneration = 0,
    this.connectionError,
    this.protocolVersion = kProtocolVersion,
    this.serverInfo = const ServerInfo(name: ''),
    this.features = const <String>{},
    this.config = const ConfigSnapshotDto(),
    this.sessions = const <SessionSummary>[],
    this.sessionsLoading = false,
    this.focusedSessionId = '',
    this.items = const <ConversationItem>[],
    this.sessionCursorSeqs = const <String, int>{},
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
    this.runningThreads = const <String, String>{},
    this.tokenUsage = const TokenUsageState(),
    this.contextUsage = const ContextUsage(),
    this.mcpProviders = const <McpProviderState>[],
    this.preferences = const Preferences(),
    this.memory = const MemoryView(),
    this.usageRevision = 0,
    this.offers = const <String, Offer>{},
    this.offerPictures = const <String, GeneratedPicture>{},
    this.trajectory = const TrajectorySnapshot(),
    this.approvalEvidence = const <String, ApprovalEvidence>{},
    this.reverseApprovals = const <String, ApprovalRequest>{},
    this.dismissedApprovalIds = const <String>{},
    this.respondingApprovalIds = const <String>{},
    this.pendingQuestions = const <QuestionAsked>[],
    this.pendingInteractions = const <InteractionRequest>[],
    this.dismissedInteractionIds = const <String>{},
  });

  final ConnectionPhase connectionPhase;
  final int connectionGeneration;
  final String? connectionError;
  final int protocolVersion;
  final ServerInfo serverInfo;
  final Set<String> features;
  final ConfigSnapshotDto config;

  final List<SessionSummary> sessions;
  final bool sessionsLoading;
  final String focusedSessionId;
  final List<ConversationItem> items;
  final Map<String, int> sessionCursorSeqs;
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
  final Map<String, String> runningThreads;

  final TokenUsageState tokenUsage;
  final ContextUsage contextUsage;
  final List<McpProviderState> mcpProviders;
  final Preferences preferences;
  final MemoryView memory;
  final int usageRevision;
  final Map<String, Offer> offers;
  final Map<String, GeneratedPicture> offerPictures;
  final TrajectorySnapshot trajectory;

  final Map<String, ApprovalEvidence> approvalEvidence;
  final Map<String, ApprovalRequest> reverseApprovals;
  final Set<String> dismissedApprovalIds;
  final Set<String> respondingApprovalIds;
  final List<QuestionAsked> pendingQuestions;
  final List<InteractionRequest> pendingInteractions;
  final Set<String> dismissedInteractionIds;

  bool get connected => connectionPhase == ConnectionPhase.connected;
  String get providerLabel => config.providerId;
  bool get simulated => false;
  ConfirmationMode get confirmationMode => config.approvalMode.toConfirmationMode();
  ProviderEditState get configEditor => config.toProviderEditState();
  String? get reasoningEffort => config.reasoningEffort;

  bool isFolded(ConversationItem item) =>
      folded[item.id] ?? item.foldedByDefault;

  bool get hasOlderForActive => threadHasOlder[focusedSessionId] == true;

  bool get isLoadingOlderForActive =>
      loadingOlderThreads.contains(focusedSessionId);

  bool get canLoadOlder =>
      connected &&
      hasOlderForActive &&
      items.isNotEmpty &&
      !isLoadingOlderForActive;

  bool get hasModelReady =>
      config.hasApiKey ||
      (config.baseUrl.isNotEmpty &&
          config.model.isNotEmpty &&
          !config.baseUrl.startsWith('http://127.0.0.1:8080'));

  Offer? get activeOffer {
    final offer = offers[focusedSessionId];
    return (offer == null || offer.isEmpty) ? null : offer;
  }

  List<GeneratedPicture> get activeOfferPictures => const <GeneratedPicture>[];

  List<QuestionCardEntry> get questionCards {
    if (focusedSessionId.isEmpty) return const <QuestionCardEntry>[];
    final entries = <QuestionCardEntry>[];
    for (final q in pendingQuestions) {
      if (q.sessionId != focusedSessionId) continue;
      entries.add(
        QuestionCardEntry(
          question: UserQuestion(
            id: q.questionId,
            runId: q.turnId,
            sessionId: q.sessionId,
            title: q.text,
            options: q.choices,
            state: 'pending',
          ),
          mode: QuestionAnswerMode.active,
        ),
      );
    }
    return entries;
  }

  bool isApprovalTerminal(String approvalId) {
    if (approvalEvidence[approvalId]?.terminal == true) return true;
    for (final item in items) {
      if (item is ApprovalItem &&
          item.pendingId == approvalId &&
          item.status != ConfirmationStatus.pending) {
        return true;
      }
    }
    return false;
  }

  List<PendingApproval> get pendingApprovals {
    if (!connected) return const <PendingApproval>[];
    final result = <PendingApproval>[];
    for (final req in reverseApprovals.values) {
      if (isApprovalTerminal(req.approvalId)) continue;
      result.add(
        PendingApproval(
          pendingId: req.approvalId,
          threadId: req.sessionId,
          itemId: req.itemId,
          domain: req.domain,
          mode: req.mode,
          toolCallId: req.callId,
          toolName: req.toolName,
          argumentsJson: req.argumentsJson,
          alwaysAsk: req.alwaysAsk,
          fromReverseRpc: true,
        ),
      );
    }
    return result;
  }

  PendingApproval? pendingApprovalById(String pendingId) {
    for (final approval in pendingApprovals) {
      if (approval.pendingId == pendingId) return approval;
    }
    return null;
  }

  bool isApprovalRowActionable(ApprovalItem row) {
    if (!connected || isApprovalTerminal(row.pendingId)) return false;
    return pendingApprovalById(row.pendingId) != null;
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

  bool isThreadRunning(String sessionId) => runningThreads.containsKey(sessionId);

  bool threadHasPendingApproval(String sessionId) =>
      pendingApprovals.any((PendingApproval a) => a.threadId == sessionId);

  factory BothyState.fromInitialize(
    InitializeResult result, {
    int connectionGeneration = 0,
    ConfigSnapshotDto? config,
    List<SessionSummary> sessions = const <SessionSummary>[],
    SessionReadResult? focusedRead,
  }) {
    final effectiveConfig = config ??
        ConfigSnapshotDto(
          revision: result.configRevision,
          approvalMode: result.approvalMode,
          sandboxMode: result.sandboxMode,
          shellEnabled: result.shellEnabled,
          fileEditEnabled: result.fileEditEnabled,
          canonicalEndpoint: result.canonicalEndpoint,
        );
    final focusedId = focusedRead?.summary.sessionId ??
        (sessions.isNotEmpty ? sessions.first.sessionId : '');
    final running = <String, String>{
      for (final s in sessions)
        if (s.isRunning) s.sessionId: s.sessionId,
      if (focusedRead?.activeTurnId != null && focusedId.isNotEmpty)
        focusedId: focusedRead!.activeTurnId!,
    };
    return BothyState(
      connectionPhase: ConnectionPhase.connected,
      connectionGeneration: connectionGeneration,
      protocolVersion: result.protocolVersion,
      serverInfo: result.serverInfo,
      features: result.features,
      config: effectiveConfig,
      sessions: sessions,
      focusedSessionId: focusedId,
      items: focusedRead?.items ?? const <ConversationItem>[],
      sessionCursorSeqs: focusedRead != null
          ? <String, int>{focusedId: focusedRead.cursorSeq}
          : const <String, int>{},
      threadHasOlder: focusedRead?.hasMore == true
          ? <String, bool>{focusedId: true}
          : const <String, bool>{},
      isRunning: focusedId.isNotEmpty && running.containsKey(focusedId),
      activity: (focusedId.isNotEmpty && running.containsKey(focusedId))
          ? RunActivity.thinking
          : RunActivity.idle,
      runningThreads: running,
    );
  }

  BothyState applyNotification(JsonRpcNotification notification) =>
      applyNotificationToState(this, notification);

  BothyState copyWith({
    ConnectionPhase? connectionPhase,
    int? connectionGeneration,
    String? connectionError,
    bool clearConnectionError = false,
    int? protocolVersion,
    ServerInfo? serverInfo,
    Set<String>? features,
    ConfigSnapshotDto? config,
    List<SessionSummary>? sessions,
    bool? sessionsLoading,
    String? focusedSessionId,
    List<ConversationItem>? items,
    Map<String, int>? sessionCursorSeqs,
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
    Map<String, String>? runningThreads,
    TokenUsageState? tokenUsage,
    ContextUsage? contextUsage,
    List<McpProviderState>? mcpProviders,
    Preferences? preferences,
    MemoryView? memory,
    int? usageRevision,
    Map<String, Offer>? offers,
    Map<String, GeneratedPicture>? offerPictures,
    TrajectorySnapshot? trajectory,
    Map<String, ApprovalEvidence>? approvalEvidence,
    Map<String, ApprovalRequest>? reverseApprovals,
    Set<String>? dismissedApprovalIds,
    Set<String>? respondingApprovalIds,
    List<QuestionAsked>? pendingQuestions,
    List<InteractionRequest>? pendingInteractions,
    Set<String>? dismissedInteractionIds,
  }) =>
      BothyState(
        connectionPhase: connectionPhase ?? this.connectionPhase,
        connectionGeneration: connectionGeneration ?? this.connectionGeneration,
        connectionError: clearConnectionError
            ? null
            : (connectionError ?? this.connectionError),
        protocolVersion: protocolVersion ?? this.protocolVersion,
        serverInfo: serverInfo ?? this.serverInfo,
        features: features ?? this.features,
        config: config ?? this.config,
        sessions: sessions ?? this.sessions,
        sessionsLoading: sessionsLoading ?? this.sessionsLoading,
        focusedSessionId: focusedSessionId ?? this.focusedSessionId,
        items: items ?? this.items,
        sessionCursorSeqs: sessionCursorSeqs ?? this.sessionCursorSeqs,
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
        runningThreads: runningThreads ?? this.runningThreads,
        tokenUsage: tokenUsage ?? this.tokenUsage,
        contextUsage: contextUsage ?? this.contextUsage,
        mcpProviders: mcpProviders ?? this.mcpProviders,
        preferences: preferences ?? this.preferences,
        memory: memory ?? this.memory,
        usageRevision: usageRevision ?? this.usageRevision,
        offers: offers ?? this.offers,
        offerPictures: offerPictures ?? this.offerPictures,
        trajectory: trajectory ?? this.trajectory,
        approvalEvidence: approvalEvidence ?? this.approvalEvidence,
        reverseApprovals: reverseApprovals ?? this.reverseApprovals,
        dismissedApprovalIds: dismissedApprovalIds ?? this.dismissedApprovalIds,
        respondingApprovalIds:
            respondingApprovalIds ?? this.respondingApprovalIds,
        pendingQuestions: pendingQuestions ?? this.pendingQuestions,
        pendingInteractions: pendingInteractions ?? this.pendingInteractions,
        dismissedInteractionIds:
            dismissedInteractionIds ?? this.dismissedInteractionIds,
      );
}
