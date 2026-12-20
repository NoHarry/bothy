package cc.noharry.bothy.protocol

import cc.noharry.agent.appserver.protocol.A2aClientState
import cc.noharry.agent.appserver.protocol.A2aModuleState
import cc.noharry.agent.appserver.protocol.AndroidUseView
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalResolvedNotification
import cc.noharry.agent.appserver.protocol.ArtifactPreview
import cc.noharry.agent.appserver.protocol.BasicToolView
import cc.noharry.agent.appserver.protocol.ConfigChangedNotification
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ContextPanelState
import cc.noharry.agent.appserver.protocol.ContextUsage
import cc.noharry.agent.appserver.protocol.CurrentRequest
import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ExtensionSection
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.InteractionNotifications
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.InteractionRequestedNotification
import cc.noharry.agent.appserver.protocol.InteractionResolvedNotification
import cc.noharry.agent.appserver.protocol.ItemDeltaNotification
import cc.noharry.agent.appserver.protocol.ItemNotification
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.PluginNotifications
import cc.noharry.agent.appserver.protocol.Preferences
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.QuestionAskedNotification
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.RunOutcome
import cc.noharry.agent.appserver.protocol.RunResult
import cc.noharry.agent.appserver.protocol.RuntimeDemoState
import cc.noharry.agent.appserver.protocol.RuntimeSkillView
import cc.noharry.agent.appserver.protocol.ServerFeaturesParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionBoardState
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionSummaryUpdatedNotification
import cc.noharry.agent.appserver.protocol.SubagentKindView
import cc.noharry.agent.appserver.protocol.SubagentLane
import cc.noharry.agent.appserver.protocol.SubagentSettingsView
import cc.noharry.agent.appserver.protocol.SubscriptionState
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.TrajectorySnapshot
import cc.noharry.agent.appserver.protocol.TurnCompletedNotification
import cc.noharry.agent.appserver.protocol.TurnFailedNotification
import cc.noharry.agent.appserver.protocol.TurnStartedNotification
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageUpdatedNotification
import cc.noharry.agent.appserver.protocol.WorkspaceSelectionState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.latestHtmlArtifact
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull

/** Host-side Bothy domain state snapshot served via `bothy/state` alongside Protocol v3 core session and config RPCs. */
@Serializable
data class BothyHostDomainState(
    val features: Set<String> = emptySet(),
    val providerLabel: String = "",
    val configEditor: ProviderEditState = ProviderEditState(),
    val confirmationMode: ConfirmationMode = ConfirmationMode.ASK_EVERY_TIME,
    val simulated: Boolean = false,
    val stream: Boolean = true,
    val basicTools: List<BasicToolView> = emptyList(),
    val androidUse: AndroidUseView = AndroidUseView(),
    val skills: List<RuntimeSkillView> = emptyList(),
    val subagentSettings: SubagentSettingsView = SubagentSettingsView(),
    val subagentKinds: List<SubagentKindView> = emptyList(),
    val mcpProviders: List<McpProviderState> = emptyList(),
    val a2aClients: A2aModuleState = A2aModuleState(),
    val a2aClient: A2aClientState = A2aClientState(),
    val plans: List<Plan> = emptyList(),
    val planHistory: List<PlanFiring> = emptyList(),
    val planFeeds: Map<String, SubscriptionState> = emptyMap(),
    val delegations: List<DelegationView> = emptyList(),
    val memory: MemoryView = MemoryView(),
    val preferences: Preferences = Preferences(),
    val workspaceSelection: WorkspaceSelectionState = WorkspaceSelectionState(),
    val contextPanel: ContextPanelState = ContextPanelState(false, emptyList(), emptyList(), emptyList()),
    val trajectory: TrajectorySnapshot = TrajectorySnapshot(sessionId = ""),
    val offers: Map<String, Offer> = emptyMap(),
    val offerPictures: Map<String, GeneratedPicture> = emptyMap(),
    val subagents: Map<String, List<SubagentLane>> = emptyMap(),
    val subagentDeliveries: Map<String, Long> = emptyMap(),
    val usageRevision: Int = 0,
    val extensions: List<ExtensionSection> = emptyList(),
)

/** Incremental Bothy domain notification pushed by `bothy-server` over `bothy/domainChanged`. */
@Serializable
data class BothyDomainChanged(
    val domain: BothyHostDomainState? = null,
    val extension: ExtensionSection? = null,
)

/** Bothy domain-state RPCs layered cleanly beside canonical Protocol v3 session, turn, and config methods. */
object BothyStateRequests {
    val READ = RequestMethod("bothy/state", Empty.serializer(), BothyHostDomainState.serializer())
}

/** Bothy domain-state notifications emitted alongside Protocol v3 notifications. */
object BothyStateNotifications {
    val DOMAIN_CHANGED = NotificationMethod("bothy/domainChanged", BothyDomainChanged.serializer())
}

/**
 * Pure client-local state projected from Protocol v3 (`PROTOCOL_VERSION = 3`) `AppClient` RPCs/notifications
 * and Bothy's host domain views ([BothyHostDomainState]).
 */
data class BothyState(
    val connected: Boolean = true,
    val protocolVersion: Int = PROTOCOL_VERSION,
    val features: Set<String> = emptySet(),
    val config: ConfigSnapshotDto = ConfigSnapshotDto(revision = 0L),
    val activity: RunActivity = RunActivity.IDLE,
    val activityTool: String = "",
    val runtimeStatus: String = "",
    val providerLabel: String = "",
    val stream: Boolean = true,
    val simulated: Boolean = false,
    val confirmationMode: ConfirmationMode = ConfirmationMode.ASK_EVERY_TIME,
    val isRunning: Boolean = false,
    val configEditor: ProviderEditState = ProviderEditState(),
    val sessions: List<SessionSummary> = emptyList(),
    val sessionsLoading: Boolean = false,
    val activeSessionId: String = "",
    val items: List<ConversationItem> = emptyList(),
    val threadHasOlder: Map<String, Boolean> = emptyMap(),
    val tokenUsage: TokenUsageState = TokenUsageState(),
    val contextUsage: ContextUsage = ContextUsage(),
    val board: SessionBoardState = SessionBoardState(null, emptyList(), null),
    val contextPanel: ContextPanelState = ContextPanelState(false, emptyList(), emptyList(), emptyList()),
    val runtimeDemo: RuntimeDemoState = RuntimeDemoState(),
    val workspaceSelection: WorkspaceSelectionState = WorkspaceSelectionState(),
    val artifactPreview: ArtifactPreview? = null,
    val mcpProviders: List<McpProviderState> = emptyList(),
    val a2aClients: A2aModuleState = A2aModuleState(),
    val basicTools: List<BasicToolView> = emptyList(),
    val androidUse: AndroidUseView = AndroidUseView(),
    val skills: List<RuntimeSkillView> = emptyList(),
    val subagentSettings: SubagentSettingsView = SubagentSettingsView(),
    val subagentKinds: List<SubagentKindView> = emptyList(),
    val preferences: Preferences = Preferences(),
    val currentRequest: CurrentRequest? = null,
    val trajectory: TrajectorySnapshot = TrajectorySnapshot(sessionId = ""),
    val runStartedAtEpochMillis: Long? = null,
    val lastRun: RunResult? = null,
    val activeSessionCount: Int = 0,
    val a2aClient: A2aClientState = A2aClientState(),
    val plans: List<Plan> = emptyList(),
    val planHistory: List<PlanFiring> = emptyList(),
    val planFeeds: Map<String, SubscriptionState> = emptyMap(),
    val delegations: List<DelegationView> = emptyList(),
    val memory: MemoryView = MemoryView(),
    val usageRevision: Int = 0,
    val offers: Map<String, Offer> = emptyMap(),
    val offerPictures: Map<String, GeneratedPicture> = emptyMap(),
    val subagents: Map<String, List<SubagentLane>> = emptyMap(),
    val subagentDeliveries: Map<String, Long> = emptyMap(),
    val pendingApprovals: Map<String, ApprovalRequestParams> = emptyMap(),
    val pendingQuestions: List<QuestionAskedNotification> = emptyList(),
    val pendingInteractions: List<InteractionRequest> = emptyList(),
    val extensions: Map<String, ExtensionSection> = emptyMap(),
) {
    val focusedSessionId: String get() = activeSessionId
    val reasoningEffort: String? get() = config.reasoningEffort

    fun <T : Any> extension(name: String, serializer: KSerializer<T>): T? =
        extensions[name]?.value(serializer)

    fun <T : Any> withExtension(name: String, serializer: KSerializer<T>, value: T): BothyState =
        copy(extensions = extensions + (name to ExtensionSection.of(name, serializer, value)))

    fun withConfig(snapshot: ConfigSnapshotDto): BothyState {
        val nextMode = snapshot.approvalMode.toConfirmationMode()
        val updatedEditor = if (configEditor.profileOptions.isNotEmpty()) {
            configEditor.copy(
                model = snapshot.model.ifBlank { configEditor.model },
                baseUrl = snapshot.baseUrl.ifBlank { configEditor.baseUrl },
                hasApiKey = snapshot.hasApiKey,
                variant = snapshot.reasoningEffort.orEmpty(),
            )
        } else {
            snapshot.toProviderEditState()
        }
        return copy(
            config = snapshot,
            confirmationMode = nextMode,
            providerLabel = providerLabel.ifBlank { snapshot.providerId },
            configEditor = updatedEditor,
        )
    }

    fun withDomain(domain: BothyHostDomainState): BothyState = copy(
        features = features + domain.features,
        providerLabel = domain.providerLabel.ifBlank { providerLabel },
        configEditor = if (domain.configEditor.model.isNotBlank() || domain.configEditor.profileOptions.isNotEmpty()) {
            domain.configEditor.copy(variant = config.reasoningEffort ?: domain.configEditor.variant)
        } else {
            configEditor
        },
        confirmationMode = domain.confirmationMode,
        simulated = domain.simulated,
        stream = domain.stream,
        basicTools = domain.basicTools,
        androidUse = domain.androidUse,
        skills = domain.skills,
        subagentSettings = domain.subagentSettings,
        subagentKinds = domain.subagentKinds,
        mcpProviders = domain.mcpProviders,
        a2aClients = domain.a2aClients,
        a2aClient = domain.a2aClient,
        plans = domain.plans,
        planHistory = domain.planHistory,
        planFeeds = domain.planFeeds,
        delegations = domain.delegations,
        memory = domain.memory,
        preferences = domain.preferences,
        workspaceSelection = domain.workspaceSelection,
        contextPanel = domain.contextPanel,
        trajectory = domain.trajectory,
        offers = domain.offers,
        offerPictures = domain.offerPictures,
        subagents = domain.subagents,
        subagentDeliveries = domain.subagentDeliveries,
        usageRevision = domain.usageRevision,
        extensions = extensions + domain.extensions.associateBy { it.name },
    )

    fun withSessionRead(read: SessionReadResult): BothyState {
        val projected = read.items.mapNotNull { it.toConversationItem() }
        val sid = read.summary.sessionId
        val running = read.activeTurnId != null || read.summary.status == SessionStatus.RUNNING
        return copy(
            activeSessionId = sid,
            items = projected,
            threadHasOlder = threadHasOlder + (sid to read.hasMore),
            artifactPreview = latestHtmlArtifact(read.items) ?: artifactPreview,
            isRunning = running,
            activity = if (running) RunActivity.WORKING else RunActivity.IDLE,
            board = board.copy(activeSession = read.summary.toSessionSummary()),
        )
    }

    fun after(notification: JsonRpcNotification, nowMillis: Long = System.currentTimeMillis()): BothyState =
        applyBothyNotification(this, notification, nowMillis)

    companion object {
        fun fromInitialize(
            init: InitializeResult,
            config: ConfigSnapshotDto? = null,
            sessions: List<SessionSummaryDto> = emptyList(),
            focusedRead: SessionReadResult? = null,
            domain: BothyHostDomainState? = null,
        ): BothyState {
            val effectiveConfig = config ?: ConfigSnapshotDto(
                revision = init.configRevision,
                approvalMode = init.approvalMode,
                sandboxMode = init.sandboxMode,
                shellEnabled = init.shellEnabled,
                fileEditEnabled = init.fileEditEnabled,
                canonicalEndpoint = init.canonicalEndpoint,
            )
            val summaries = sessions.map { it.toSessionSummary() }
            val focusedId = focusedRead?.summary?.sessionId ?: summaries.firstOrNull()?.sessionId.orEmpty()
            var base = BothyState(
                connected = true,
                protocolVersion = init.protocolVersion,
                features = init.features,
                sessions = summaries,
                activeSessionId = focusedId,
                activeSessionCount = summaries.count { it.lifecycleStatus == "RUNNING" },
            ).withConfig(effectiveConfig)
            if (domain != null) base = base.withDomain(domain)
            if (focusedRead != null) base = base.withSessionRead(focusedRead)
            return base
        }
    }
}

/** Converts a Protocol v3 [SessionSummaryDto] to the UI [SessionSummary]. */
fun SessionSummaryDto.toSessionSummary(): SessionSummary = SessionSummary(
    sessionId = sessionId,
    title = title.orEmpty(),
    updatedAtEpochMillis = updatedAtEpochMillis,
    turnCount = headSeq.toInt().coerceAtLeast(0),
    compactedSummary = "",
    lifecycleStatus = status.name,
)

/** Converts Protocol v3 [ApprovalMode] to UI [ConfirmationMode]. */
fun ApprovalMode.toConfirmationMode(): ConfirmationMode = when (this) {
    ApprovalMode.DENY_ALL -> ConfirmationMode.DENY_ALL
    ApprovalMode.APPROVE_ALL -> ConfirmationMode.ALLOW_ALL_SESSION
    ApprovalMode.ASK -> ConfirmationMode.ASK_EVERY_TIME
}

/** Converts UI [ConfirmationMode] to Protocol v3 [ApprovalMode]. */
fun ConfirmationMode.toApprovalMode(): ApprovalMode = when (this) {
    ConfirmationMode.DENY_ALL -> ApprovalMode.DENY_ALL
    ConfirmationMode.ALLOW_ALL_SESSION -> ApprovalMode.APPROVE_ALL
    ConfirmationMode.ASK_EVERY_TIME, ConfirmationMode.ALLOW_CONFIRMED_DOMAINS -> ApprovalMode.ASK
}

/** Converts Protocol v3 [ConfigSnapshotDto] to a fallback [ProviderEditState]. */
fun ConfigSnapshotDto.toProviderEditState(): ProviderEditState {
    val provider = if (wire.contains("anthropic", ignoreCase = true) || wire.equals("messages", ignoreCase = true)) {
        ModelProvider.ANTHROPIC
    } else {
        ModelProvider.OPENAI
    }
    val endpoint = when {
        wire.contains("responses", ignoreCase = true) -> ProviderEndpoint.RESPONSES
        provider == ModelProvider.ANTHROPIC -> ProviderEndpoint.MESSAGES
        else -> ProviderEndpoint.CHAT_COMPLETIONS
    }
    return ProviderEditState(
        model = model,
        variant = reasoningEffort.orEmpty(),
        baseUrl = baseUrl,
        profileId = providerId,
        profileLabel = providerId,
        provider = provider,
        endpoint = endpoint,
        hasApiKey = hasApiKey,
    )
}

internal fun applyBothyNotification(
    state: BothyState,
    notification: JsonRpcNotification,
    nowMillis: Long,
): BothyState = when (notification.method) {
    BothyStateNotifications.DOMAIN_CHANGED.name -> applyDomainChanged(state, notification)
    ServerNotifications.CONFIG_CHANGED.name -> decode(ConfigChangedNotification.serializer(), notification)
        ?.let { state.withConfig(it.snapshot) } ?: state
    ServerNotifications.SESSION_SUMMARY_UPDATED.name -> applySummaryUpdated(state, notification)
    ServerNotifications.TURN_STARTED.name -> applyTurnStarted(state, notification, nowMillis)
    ServerNotifications.TURN_COMPLETED.name -> applyTurnCompleted(state, notification, nowMillis)
    ServerNotifications.TURN_FAILED.name -> applyTurnFailed(state, notification, nowMillis)
    ServerNotifications.ITEM_STARTED.name,
    ServerNotifications.ITEM_UPDATED.name,
    ServerNotifications.ITEM_COMPLETED.name,
    -> applyItemNotification(state, notification, nowMillis)
    ServerNotifications.ITEM_DELTA.name -> applyItemDelta(state, notification)
    ServerNotifications.USAGE_UPDATED.name -> applyUsageUpdated(state, notification)
    ServerNotifications.APPROVAL_RESOLVED.name -> applyApprovalResolved(state, notification)
    ServerNotifications.QUESTION_ASKED.name -> applyQuestionAsked(state, notification)
    PluginNotifications.FEATURES.name -> decode(ServerFeaturesParams.serializer(), notification)
        ?.let { state.copy(features = it.features) } ?: state
    InteractionNotifications.REQUESTED.name -> decode(InteractionRequestedNotification.serializer(), notification)
        ?.let { n -> state.copy(pendingInteractions = state.pendingInteractions.filterNot { it.interactionId == n.request.interactionId } + n.request) } ?: state
    InteractionNotifications.RESOLVED.name -> decode(InteractionResolvedNotification.serializer(), notification)
        ?.let { res -> state.copy(pendingInteractions = state.pendingInteractions.filterNot { it.interactionId == res.interactionId }) } ?: state
    else -> state
}

private fun applyDomainChanged(state: BothyState, notification: JsonRpcNotification): BothyState {
    val payload = decode(BothyDomainChanged.serializer(), notification) ?: return state
    var next = payload.domain?.let { state.withDomain(it) } ?: state
    payload.extension?.let { ext -> next = next.copy(extensions = next.extensions + (ext.name to ext)) }
    return next
}

private fun applySummaryUpdated(state: BothyState, notification: JsonRpcNotification): BothyState {
    val payload = decode(SessionSummaryUpdatedNotification.serializer(), notification) ?: return state
    val updated = payload.summary.toSessionSummary()
    val exists = state.sessions.any { it.sessionId == updated.sessionId }
    val nextSessions = if (exists) {
        state.sessions.map { if (it.sessionId == updated.sessionId) updated else it }
    } else {
        listOf(updated) + state.sessions
    }
    return state.copy(
        sessions = nextSessions,
        activeSessionCount = nextSessions.count { it.lifecycleStatus == "RUNNING" },
    )
}

private fun applyTurnStarted(state: BothyState, notification: JsonRpcNotification, nowMillis: Long): BothyState {
    val payload = decode(TurnStartedNotification.serializer(), notification) ?: return state
    if (state.activeSessionId.isNotEmpty() && payload.sessionId != state.activeSessionId) return state
    return state.copy(
        isRunning = true,
        activity = RunActivity.STARTING,
        activityTool = "",
        runStartedAtEpochMillis = nowMillis,
        lastRun = null,
    )
}

private fun applyTurnCompleted(state: BothyState, notification: JsonRpcNotification, nowMillis: Long): BothyState {
    val payload = decode(TurnCompletedNotification.serializer(), notification) ?: return state
    if (state.activeSessionId.isNotEmpty() && payload.sessionId != state.activeSessionId) return state
    val duration = state.runStartedAtEpochMillis?.let { (nowMillis - it).coerceAtLeast(0L) } ?: 0L
    val outcome = when (payload.status) {
        TurnStatus.INTERRUPTED -> RunOutcome.STOPPED
        TurnStatus.FAILED -> RunOutcome.FAILED
        TurnStatus.COMPLETED, TurnStatus.WAITING_FOR_ANSWER -> RunOutcome.COMPLETED
    }
    return state.copy(
        isRunning = false,
        activity = if (outcome == RunOutcome.STOPPED) RunActivity.STOPPED else RunActivity.IDLE,
        activityTool = "",
        lastRun = RunResult(outcome, duration),
    )
}

private fun applyTurnFailed(state: BothyState, notification: JsonRpcNotification, nowMillis: Long): BothyState {
    val payload = decode(TurnFailedNotification.serializer(), notification) ?: return state
    if (state.activeSessionId.isNotEmpty() && payload.sessionId != state.activeSessionId) return state
    val duration = state.runStartedAtEpochMillis?.let { (nowMillis - it).coerceAtLeast(0L) } ?: 0L
    return state.copy(
        isRunning = false,
        activity = RunActivity.FAILED,
        activityTool = "",
        runtimeStatus = payload.errorMessage,
        lastRun = RunResult(RunOutcome.FAILED, duration),
    )
}

private fun applyItemNotification(state: BothyState, notification: JsonRpcNotification, nowMillis: Long): BothyState {
    val payload = decode(ItemNotification.serializer(), notification) ?: return state
    if (state.activeSessionId.isNotEmpty() && payload.sessionId != state.activeSessionId) return state
    val projected = payload.item.toConversationItem(nowMillis) ?: return state
    val idx = state.items.indexOfFirst { it.id == projected.id }
    val nextItems = if (idx >= 0) {
        state.items.toMutableList().apply { this[idx] = projected }
    } else {
        state.items + projected
    }
    val nextArtifact = payload.item.let { dto ->
        cc.noharry.agent.appserver.protocol.view.latestHtmlArtifact(listOf(dto))
    } ?: state.artifactPreview
    val nextActivity = when (projected) {
        is ConversationItem.ToolCallItem -> if (projected.status == ToolCallStatus.RUNNING) RunActivity.RUNNING_TOOL else state.activity
        is ConversationItem.MessageItem -> if (projected.role == TranscriptRole.THINKING) RunActivity.THINKING else state.activity
        else -> state.activity
    }
    val nextTool = if (projected is ConversationItem.ToolCallItem && projected.status == ToolCallStatus.RUNNING) {
        projected.toolName
    } else {
        state.activityTool
    }
    val nextRequest = if (projected is ConversationItem.TurnHeader && projected.isTurnStart) {
        CurrentRequest(payload.turnId, projected.fullText)
    } else {
        state.currentRequest
    }
    return state.copy(
        items = nextItems,
        artifactPreview = nextArtifact,
        activity = nextActivity,
        activityTool = nextTool,
        currentRequest = nextRequest,
    )
}

private fun applyItemDelta(state: BothyState, notification: JsonRpcNotification): BothyState {
    val payload = decode(ItemDeltaNotification.serializer(), notification) ?: return state
    if (state.activeSessionId.isNotEmpty() && payload.sessionId != state.activeSessionId) return state
    val targetId = stableItemId(payload.itemId)
    val idx = state.items.indexOfFirst { it.id == targetId }
    val nextItems = if (idx >= 0) {
        val current = state.items[idx]
        if (current is ConversationItem.MessageItem) {
            state.items.toMutableList().apply { this[idx] = current.copy(content = current.content + payload.text) }
        } else {
            state.items
        }
    } else {
        state.items + ConversationItem.MessageItem(
            id = targetId,
            role = TranscriptRole.ASSISTANT,
            content = payload.text,
            rawItemId = payload.itemId,
            turnId = payload.turnId,
        )
    }
    return state.copy(items = nextItems)
}

private fun applyUsageUpdated(state: BothyState, notification: JsonRpcNotification): BothyState {
    val payload = decode(UsageUpdatedNotification.serializer(), notification) ?: return state
    if (state.activeSessionId.isNotEmpty() && payload.sessionId != state.activeSessionId) return state
    val u = payload.usage
    val delta = TokenUsageState(
        requestCount = 1,
        inputTokens = u.inputTokens,
        outputTokens = u.outputTokens,
        reasoningTokens = u.reasoningTokens,
        totalTokens = u.inputTokens + u.outputTokens,
        cachedInputTokens = u.cacheReadTokens,
        cacheWriteTokens = u.cacheWriteTokens,
        cacheHitTokens = u.cacheReadTokens,
    )
    return state.copy(tokenUsage = state.tokenUsage + delta)
}

private fun applyApprovalResolved(state: BothyState, notification: JsonRpcNotification): BothyState {
    val payload = decode(ApprovalResolvedNotification.serializer(), notification) ?: return state
    return state.copy(pendingApprovals = state.pendingApprovals - payload.approvalId)
}

private fun applyQuestionAsked(state: BothyState, notification: JsonRpcNotification): BothyState {
    val payload = decode(QuestionAskedNotification.serializer(), notification) ?: return state
    val next = state.pendingQuestions.filterNot { it.questionId == payload.questionId } + payload
    return state.copy(pendingQuestions = next)
}

private fun <T> decode(serializer: KSerializer<T>, notification: JsonRpcNotification): T? =
    runCatching { ProtocolJson.decodeFromJsonElement(serializer, notification.params ?: JsonNull) }.getOrNull()
