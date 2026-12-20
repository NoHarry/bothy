package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.AndroidUseView
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ContextUsage
import cc.noharry.agent.appserver.protocol.CurrentRequest
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpStatusView
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.ModelSettingsView
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.Preferences
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.QuestionAnswerMode
import cc.noharry.agent.appserver.protocol.QuestionAskedNotification
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.RunResult
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.TrajectorySnapshot
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UserQuestion
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.bothy.client.protocol.ApprovalItem
import cc.noharry.bothy.client.protocol.CheckpointSummaryDto
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.DesktopAcpAgentDto
import cc.noharry.bothy.client.protocol.DesktopAcpRunDto
import cc.noharry.bothy.client.protocol.DesktopProviderItemDto
import cc.noharry.bothy.client.protocol.WorktreeSummaryDto
import cc.noharry.bothy.client.protocol.isEmpty
import cc.noharry.bothy.client.protocol.isRunning
import cc.noharry.bothy.client.protocol.stableItemId
import cc.noharry.bothy.client.protocol.toConfirmationMode
import cc.noharry.bothy.client.protocol.toConversationItem
import cc.noharry.bothy.client.protocol.toProviderEditState
import cc.noharry.bothy.client.transport.DeviceStatus

/** Lifecycle phase of the transport/protocol session. */
enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

/** Server identity announced in `InitializeResult`. */
data class ServerInfo(
    val name: String = "",
    val version: String = "",
    val features: Set<String> = emptySet(),
)

/** Negotiated runtime capabilities advertised by the connected server in `initialize` / `config/changed`. */
data class NegotiatedServerCapabilities(
    val approvalMode: ApprovalMode = ApprovalMode.ASK,
    val sandboxMode: SandboxMode = SandboxMode.AUTO,
    val shellEnabled: Boolean = false,
    val fileEditEnabled: Boolean = true,
    val workspaceRoot: String? = null,
    val profileId: String = "",
    val features: Set<String> = emptySet(),
    val modelSettingsSupported: Boolean? = null,
)

/** Session-scoped composite approval key preventing cross-session `approvalId` collisions. */
data class ApprovalSessionKey(
    val sessionId: String,
    val approvalId: String,
)

/** Pair of [UserQuestion] and its current answerability mode. */
data class QuestionCardEntry(
    val question: UserQuestion,
    val mode: QuestionAnswerMode,
)

/** One enabled model entry in the composer switcher, tagged with its owning provider. */
data class ComposerModelOption(
    val providerId: String,
    val providerLabel: String,
    val model: ConfiguredModelMeta,
)

/**
 * Immutable Compose-friendly client state projected from KMP 1.0 Protocol v3 (`PROTOCOL_VERSION = 3`)
 * with full mobile parity, session-scoped approval security resolution, and desktop/swarm extensions.
 */
data class BothyState(
    val connectionPhase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val connectionGeneration: Int = 0,
    val connectionError: String? = null,
    val protocolVersion: Int = PROTOCOL_VERSION,
    val serverInfo: ServerInfo = ServerInfo(),
    val features: Set<String> = emptySet(),
    val profileId: String = "",
    val enforcedSandboxMode: SandboxMode? = null,
    val config: ConfigSnapshotDto = ConfigSnapshotDto(revision = 0L),
    val workspacePath: String? = null,
    val worktrees: List<WorktreeSummaryDto> = emptyList(),
    val swarmStatus: SwarmStatusResult? = null,
    val lastActionError: String? = null,
    val bannerMessage: String? = null,
    val deviceStatus: DeviceStatus = DeviceStatus(),
    val services: List<ServiceView> = emptyList(),
    val mcpStatus: McpStatusView = McpStatusView(),
    val usageData: UsageData? = null,
    val sessions: List<SessionSummaryDto> = emptyList(),
    val sessionsNextCursor: String? = null,
    val sessionsLoading: Boolean = false,
    val focusedSessionId: String = "",
    val items: List<ConversationItem> = emptyList(),
    val sessionCursorSeqs: Map<String, Long> = emptyMap(),
    val sessionOldestSeqs: Map<String, Long> = emptyMap(),
    val threadHasOlder: Map<String, Boolean> = emptyMap(),
    val loadingOlderThreads: Set<String> = emptySet(),
    val folded: Map<Long, Boolean> = emptyMap(),
    val transcriptRevision: Long = 0L,
    val activity: RunActivity = RunActivity.IDLE,
    val activityTool: String = "",
    val runtimeStatus: String = "",
    val isRunning: Boolean = false,
    val currentRequest: CurrentRequest? = null,
    val runStartedAtEpochMillis: Long? = null,
    val lastRun: RunResult? = null,
    val runningThreads: Map<String, String> = emptyMap(),
    val tokenUsage: TokenUsageState = TokenUsageState(),
    val contextUsage: ContextUsage = ContextUsage(),
    val mcpProviders: List<McpProviderState> = emptyList(),
    val preferences: Preferences = Preferences(),
    val memory: MemoryView = MemoryView(),
    val usageRevision: Long = 0L,
    val offers: Map<String, Offer> = emptyMap(),
    val offerPictures: Map<String, GeneratedPicture> = emptyMap(),
    val trajectory: TrajectorySnapshot = TrajectorySnapshot(sessionId = ""),
    val approvalEvidence: Map<String, ApprovalEvidence> = emptyMap(),
    val reverseApprovals: Map<String, ApprovalRequestParams> = emptyMap(),
    val dismissedApprovalIds: Set<String> = emptySet(),
    val respondingApprovalIds: Set<String> = emptySet(),
    val scopedApprovalEvidence: Map<ApprovalSessionKey, ApprovalEvidence> = emptyMap(),
    val scopedReverseApprovals: Map<ApprovalSessionKey, ApprovalRequestParams> = emptyMap(),
    val scopedDismissedApprovals: Set<ApprovalSessionKey> = emptySet(),
    val scopedRespondingApprovals: Set<ApprovalSessionKey> = emptySet(),
    val pendingQuestions: List<QuestionAskedNotification> = emptyList(),
    val pendingInteractions: List<InteractionRequest> = emptyList(),
    val dismissedInteractionIds: Set<String> = emptySet(),
    val modelSettingsCache: Map<String, ModelSettingsView> = emptyMap(),
    val modelSettingsSupported: Boolean? = null,
    val fetchedModelsByProvider: Map<String, List<String>> = emptyMap(),
    val checkpoints: List<CheckpointSummaryDto> = emptyList(),
    val swarmBoardMessages: List<BoardMessageDto> = emptyList(),
    val configuredProviders: List<DesktopProviderItemDto> = emptyList(),
    val plugins: List<PluginView> = emptyList(),
    val acpAgents: List<DesktopAcpAgentDto> = emptyList(),
    val acpServerCommandHint: String = "",
    val acpRuns: List<DesktopAcpRunDto> = emptyList(),
    val todos: List<TodoItem> = emptyList(),
    val planMode: Boolean = false,
) {
    val connected: Boolean get() = connectionPhase == ConnectionPhase.CONNECTED
    val providerLabel: String get() = config.providerId
    val simulated: Boolean get() = false
    val approvalMode: ApprovalMode get() = config.approvalMode
    val sandboxMode: SandboxMode get() = enforcedSandboxMode ?: config.sandboxMode
    val shellEnabled: Boolean get() = config.shellEnabled
    val fileEditEnabled: Boolean get() = config.fileEditEnabled
    val confirmationMode: ConfirmationMode get() = config.approvalMode.toConfirmationMode()
    val configEditor: ProviderEditState
        get() {
            val base = config.toProviderEditState()
            val fetched = fetchedModelsByProvider[base.profileId]
                ?: fetchedModelsByProvider[config.providerId]
                ?: emptyList()
            if (fetched.isEmpty()) return base
            val merged = LinkedHashSet<String>()
            if (base.model.isNotEmpty()) merged.add(base.model)
            merged.addAll(base.modelOptions)
            merged.addAll(fetched)
            return base.copy(modelOptions = merged.toList())
        }
    val reasoningEffort: String? get() = config.reasoningEffort

    /**
     * Resolves the enabled models shown in the composer model switcher for the active provider,
     * preferring the persisted per-provider catalog in [prefs] and falling back to [configEditor].
     */
    fun enabledComposerModels(prefs: AppPreferencesSnapshot): List<ConfiguredModelMeta> {
        val editor = configEditor
        val providerId = config.providerId.ifEmpty { editor.profileId }
        val activeModel = editor.model.trim()
        val catalog = prefs.providerModelCatalogs[providerId].orEmpty()
        val base = if (catalog.isNotEmpty()) {
            catalog.filter { it.enabled && it.id.isNotBlank() }
        } else {
            editor.modelOptions
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
                .map { ConfiguredModelMeta(id = it, enabled = true) }
        }
        if (activeModel.isEmpty() || base.any { it.id == activeModel }) return base
        val activeMeta = catalog.firstOrNull { it.id == activeModel }?.copy(enabled = true)
            ?: ConfiguredModelMeta(id = activeModel, enabled = true)
        return listOf(activeMeta) + base
    }

    /**
     * Collects enabled models across all configured providers so the composer switcher can switch
     * models within or across providers seamlessly.
     */
    fun allEnabledComposerModels(prefs: AppPreferencesSnapshot): List<ComposerModelOption> {
        if (configuredProviders.isEmpty()) {
            val pid = config.providerId.ifEmpty { configEditor.profileId }
            val label = services.firstOrNull { it.id.equals(pid, ignoreCase = true) }?.label ?: pid
            return enabledComposerModels(prefs).map { ComposerModelOption(pid, label, it) }
        }
        val activePid = config.providerId.ifEmpty { configEditor.profileId }
        val activeModel = config.model.trim()
        val out = mutableListOf<ComposerModelOption>()
        configuredProviders.forEach { p ->
            val label = p.label.ifBlank { p.id }
            val models = enabledModelsForConfiguredProvider(p, activePid, activeModel, prefs)
            models.forEach { m -> out += ComposerModelOption(p.id, label, m) }
        }
        return out
    }

    private fun enabledModelsForConfiguredProvider(
        provider: DesktopProviderItemDto,
        activePid: String,
        activeModel: String,
        prefs: AppPreferencesSnapshot,
    ): List<ConfiguredModelMeta> {
        val isActive = provider.id.equals(activePid, ignoreCase = true)
        val catalog = prefs.providerModelCatalogs[provider.id].orEmpty()
        val base = if (catalog.isNotEmpty()) {
            catalog.filter { it.enabled && it.id.isNotBlank() }
        } else {
            val ids = buildList {
                if (isActive && activeModel.isNotEmpty()) add(activeModel)
                if (provider.model.isNotBlank()) add(provider.model.trim())
                addAll(provider.models)
                addAll(fetchedModelsByProvider[provider.id].orEmpty())
            }.map(String::trim).filter(String::isNotEmpty).distinct()
            ids.map { ConfiguredModelMeta(id = it, enabled = true) }
        }
        if (!isActive || activeModel.isEmpty() || base.any { it.id == activeModel }) return base
        val activeMeta = catalog.firstOrNull { it.id == activeModel }?.copy(enabled = true)
            ?: ConfiguredModelMeta(id = activeModel, enabled = true)
        return listOf(activeMeta) + base
    }

    /** Server-advertised negotiated capabilities for adaptive mobile/desktop UI inspection. */
    val serverCapabilities: NegotiatedServerCapabilities
        get() = NegotiatedServerCapabilities(
            approvalMode = config.approvalMode,
            sandboxMode = enforcedSandboxMode ?: config.sandboxMode,
            shellEnabled = config.shellEnabled,
            fileEditEnabled = config.fileEditEnabled,
            workspaceRoot = workspacePath,
            profileId = profileId,
            features = features,
            modelSettingsSupported = modelSettingsSupported,
        )

    fun isFolded(item: ConversationItem): Boolean = folded[item.id] ?: item.foldedByDefault

    val hasOlderForActive: Boolean get() = threadHasOlder[focusedSessionId] == true

    val hasMoreSessions: Boolean get() = !sessionsNextCursor.isNullOrBlank()

    val isLoadingOlderForActive: Boolean get() = focusedSessionId in loadingOlderThreads

    val canLoadOlder: Boolean
        get() = connected && hasOlderForActive && items.isNotEmpty() && !isLoadingOlderForActive

    val hasModelReady: Boolean
        get() = config.hasApiKey || (
            config.baseUrl.isNotEmpty() &&
                config.model.isNotEmpty() &&
                !config.baseUrl.startsWith("http://127.0.0.1:8080")
            )

    val activeOffer: Offer?
        get() = offers[focusedSessionId]?.takeUnless { it.isEmpty }

    val activeOfferPictures: List<GeneratedPicture>
        get() = offerPictures.values.toList()

    val questionCards: List<QuestionCardEntry>
        get() {
            if (focusedSessionId.isEmpty()) return emptyList()
            return pendingQuestions
                .filter { it.sessionId == focusedSessionId }
                .map { q ->
                    QuestionCardEntry(
                        question = UserQuestion(
                            id = q.questionId,
                            runId = q.turnId,
                            sessionId = q.sessionId,
                            title = q.text,
                            options = q.choices,
                            state = "pending",
                        ),
                        mode = QuestionAnswerMode.ACTIVE,
                    )
                }
        }

    /** Looks up retained [ApprovalEvidence] scoped to `(sessionId, approvalId)`. */
    fun approvalEvidenceFor(sessionId: String, approvalId: String): ApprovalEvidence? {
        scopedApprovalEvidence[ApprovalSessionKey(sessionId, approvalId)]?.let { return it }
        return approvalEvidence[approvalId]?.takeIf { it.threadId.isEmpty() || it.threadId == sessionId }
    }

    /** Looks up an active reverse approval request scoped to `(sessionId, approvalId)`. */
    fun reverseApprovalFor(sessionId: String, approvalId: String): ApprovalRequestParams? {
        scopedReverseApprovals[ApprovalSessionKey(sessionId, approvalId)]?.let { return it }
        return reverseApprovals[approvalId]?.takeIf { it.sessionId == sessionId }
    }

    fun isApprovalTerminal(approvalId: String, sessionId: String? = null): Boolean {
        if (sessionId != null) {
            if (approvalEvidenceFor(sessionId, approvalId)?.terminal == true) return true
            if (sessionId == focusedSessionId && hasTerminalTranscriptRow(approvalId)) return true
            return false
        }
        if (approvalEvidence[approvalId]?.terminal == true) return true
        return hasTerminalTranscriptRow(approvalId)
    }

    /**
     * All live pending approvals, EVERY ONE resolved through [resolveApprovalContext] so
     * transcript contradictions, terminal tool rows, and ambiguity fail closed.
     */
    val pendingApprovals: List<PendingApproval>
        get() {
            if (!connected) return emptyList()
            return effectiveReverseApprovals().entries
                .filterNot { (key, _) -> isApprovalTerminal(key.approvalId, key.sessionId) }
                .map { (key, req) ->
                    val threadItems = if (key.sessionId == focusedSessionId) items else null
                    val prior = approvalEvidenceFor(key.sessionId, key.approvalId) ?: reverseSeedEvidence(req)
                    resolveApprovalContext(
                        pendingId = req.approvalId,
                        threadId = req.sessionId,
                        itemId = stableItemId(req.approvalId),
                        domain = req.domain,
                        mode = ConfirmationMode.ASK_EVERY_TIME,
                        alwaysAsk = req.alwaysAsk,
                        fromReverseRpc = true,
                        reverseToolName = req.tool,
                        reverseArgumentsJson = req.argumentsJson.ifEmpty { null },
                        threadItems = threadItems,
                        priorEvidence = prior,
                        hasOlder = threadHasOlder[key.sessionId] == true,
                    )
                }
        }

    private fun reverseSeedEvidence(req: ApprovalRequestParams): ApprovalEvidence? =
        if (req.callId.isBlank()) {
            null
        } else {
            ApprovalEvidence(
                pendingId = req.approvalId,
                threadId = req.sessionId,
                observedToolCallId = req.callId,
                observedToolName = req.tool,
                observedArguments = req.argumentsJson.ifEmpty { null },
                reverseBoundToolCallId = req.callId,
                observedDomain = req.domain,
            )
        }

    fun pendingApprovalById(pendingId: String, sessionId: String? = null): PendingApproval? {
        val matches = pendingApprovals.filter { it.pendingId == pendingId }
        if (sessionId != null) return matches.firstOrNull { it.threadId == sessionId }
        return matches.firstOrNull { it.threadId == focusedSessionId } ?: matches.firstOrNull()
    }

    fun isApprovalRowActionable(row: ApprovalItem): Boolean =
        connected &&
            !isApprovalTerminal(row.pendingId, focusedSessionId) &&
            pendingApprovalById(row.pendingId, focusedSessionId) != null

    val nextApprovalModal: PendingApproval?
        get() = pendingApprovals.firstOrNull { approval ->
            val key = ApprovalSessionKey(approval.threadId, approval.pendingId)
            val dismissed = key in scopedDismissedApprovals ||
                (scopedDismissedApprovals.isEmpty() && approval.pendingId in dismissedApprovalIds)
            val responding = key in scopedRespondingApprovals ||
                (scopedRespondingApprovals.isEmpty() && approval.pendingId in respondingApprovalIds)
            !dismissed && !responding
        }

    val nextInteractionModal: InteractionRequest?
        get() = pendingInteractions.firstOrNull { it.interactionId !in dismissedInteractionIds }

    fun isDeviceControlVisible(device: DeviceStatus = deviceStatus): Boolean =
        ServerFeatures.ANDROID_USE in features ||
            ServerFeatures.DEVICE_MEDIA in features ||
            device.isAndroid ||
            device.androidUseSupported ||
            device.deviceToolsSupported

    fun isThreadRunning(sessionId: String): Boolean = sessionId in runningThreads

    fun threadHasPendingApproval(sessionId: String): Boolean =
        pendingApprovals.any { it.threadId == sessionId }

    /** Applies one Protocol v3 server notification cleanly without mutating this instance. */
    fun applyNotification(notification: JsonRpcNotification): BothyState =
        applyNotificationToState(this, notification)

    private fun hasTerminalTranscriptRow(approvalId: String): Boolean = items.any { item ->
        item is ApprovalItem && item.pendingId == approvalId && item.status != ConfirmationStatus.PENDING
    }

    private fun effectiveReverseApprovals(): Map<ApprovalSessionKey, ApprovalRequestParams> {
        if (reverseApprovals.isEmpty()) return scopedReverseApprovals
        if (scopedReverseApprovals.isEmpty()) {
            return reverseApprovals.values.associateBy { ApprovalSessionKey(it.sessionId, it.approvalId) }
        }
        val merged = LinkedHashMap(scopedReverseApprovals)
        reverseApprovals.values.forEach { req ->
            val key = ApprovalSessionKey(req.sessionId, req.approvalId)
            if (key !in merged) merged[key] = req
        }
        return merged
    }

    companion object {
        /** Constructs connected initial [BothyState] from handshake, config, session list, and focused read. */
        fun fromInitialize(
            result: InitializeResult,
            connectionGeneration: Int = 0,
            config: ConfigSnapshotDto? = null,
            sessions: List<SessionSummaryDto> = emptyList(),
            focusedRead: SessionReadResult? = null,
            deviceStatus: DeviceStatus = DeviceStatus(),
            sessionsNextCursor: String? = null,
        ): BothyState {
            val effectiveConfig = config ?: defaultConfigFromInit(result)
            val focusedId = focusedRead?.summary?.sessionId ?: sessions.firstOrNull()?.sessionId.orEmpty()
            val running = collectRunningThreads(sessions, focusedRead, focusedId)
            val focusedRunning = focusedId.isNotEmpty() && focusedId in running
            val oldestSeq = focusedRead?.items?.let(::minItemSeq)
            val rawItems = focusedRead?.items?.map { it.toConversationItem() } ?: emptyList()
            val mappedItems = settleStaleRunningToolItems(rawItems, activeTurnId = focusedRead?.activeTurnId)
            return BothyState(
                connectionPhase = ConnectionPhase.CONNECTED,
                connectionGeneration = connectionGeneration,
                protocolVersion = result.protocolVersion,
                serverInfo = ServerInfo(result.serverName, result.serverVersion, result.features),
                features = result.features,
                profileId = result.profileId,
                enforcedSandboxMode = result.sandboxMode,
                config = effectiveConfig,
                workspacePath = result.workspaceRoot,
                deviceStatus = deviceStatus,
                sessions = sessions,
                sessionsNextCursor = sessionsNextCursor,
                focusedSessionId = focusedId,
                items = mappedItems,
                todos = resolveLiveTodos(mappedItems, null, focusedId),
                planMode = effectiveConfig.planMode,
                sessionCursorSeqs = focusedRead?.let { mapOf(focusedId to it.cursorSeq) } ?: emptyMap(),
                sessionOldestSeqs = if (oldestSeq != null && focusedId.isNotEmpty()) mapOf(focusedId to oldestSeq) else emptyMap(),
                threadHasOlder = if (focusedRead?.hasMore == true) mapOf(focusedId to true) else emptyMap(),
                isRunning = focusedRunning,
                activity = if (focusedRunning) RunActivity.THINKING else RunActivity.IDLE,
                runningThreads = running,
                preferences = Preferences(androidUse = initialAndroidUseView(result.features, deviceStatus)),
            )
        }
    }
}

/** Projects session-scoped maps back into flat compatibility maps with [focusedSessionId] taking priority. */
internal fun projectFlatApprovals(
    scoped: Map<ApprovalSessionKey, ApprovalRequestParams>,
    focusedSessionId: String,
): Map<String, ApprovalRequestParams> {
    val result = LinkedHashMap<String, ApprovalRequestParams>()
    scoped.entries.filter { it.key.sessionId != focusedSessionId }.forEach { (k, v) -> result[k.approvalId] = v }
    scoped.entries.filter { it.key.sessionId == focusedSessionId }.forEach { (k, v) -> result[k.approvalId] = v }
    return result
}

internal fun projectFlatEvidence(
    scoped: Map<ApprovalSessionKey, ApprovalEvidence>,
    focusedSessionId: String,
): Map<String, ApprovalEvidence> {
    val result = LinkedHashMap<String, ApprovalEvidence>()
    scoped.entries.filter { it.key.sessionId != focusedSessionId }.forEach { (k, v) -> result[k.approvalId] = v }
    scoped.entries.filter { it.key.sessionId == focusedSessionId }.forEach { (k, v) -> result[k.approvalId] = v }
    return result
}

private val PREFIXED_SEQ_ID_RE = Regex("^(?:user|steer|msg|tool|appr|q|notice|turn|ext)-(\\d+)$")
private val REASONING_SEQ_ID_RE = Regex("^(\\d+)\\.r$")

internal fun extractSeqFromItemId(rawId: String): Long? {
    if (rawId.isEmpty()) return null
    rawId.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
    REASONING_SEQ_ID_RE.matchEntire(rawId)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
    return PREFIXED_SEQ_ID_RE.matchEntire(rawId)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0L }
}

internal fun minItemSeq(items: List<SessionItemDto>): Long? =
    items.mapNotNull { dto ->
        dto.metadata["seq"]?.toLongOrNull()?.takeIf { it > 0L } ?: extractSeqFromItemId(dto.itemId)
    }.minOrNull()

internal fun deriveAndroidUseState(enabled: Boolean, device: DeviceStatus): AndroidUseState = when {
    !enabled -> AndroidUseState.OFF
    device.accessibilityConnected -> AndroidUseState.CONNECTED
    device.accessibilityEnabled -> AndroidUseState.WAITING
    else -> AndroidUseState.FAILED
}

private fun initialAndroidUseView(features: Set<String>, device: DeviceStatus): AndroidUseView {
    val supported = ServerFeatures.ANDROID_USE in features || device.androidUseSupported
    if (!supported) return AndroidUseView(enabled = false, state = AndroidUseState.OFF)
    val enabled = device.androidUseEnabled ?: (device.accessibilityConnected || device.accessibilityEnabled)
    return AndroidUseView(enabled = enabled, state = deriveAndroidUseState(enabled, device))
}

private fun defaultConfigFromInit(result: InitializeResult): ConfigSnapshotDto = ConfigSnapshotDto(
    revision = result.configRevision,
    approvalMode = result.approvalMode,
    sandboxMode = result.sandboxMode,
    shellEnabled = result.shellEnabled,
    fileEditEnabled = result.fileEditEnabled,
    canonicalEndpoint = result.canonicalEndpoint,
)

private fun collectRunningThreads(
    sessions: List<SessionSummaryDto>,
    focusedRead: SessionReadResult?,
    focusedId: String,
): Map<String, String> = buildMap {
    sessions.filter { it.isRunning }.forEach { put(it.sessionId, it.sessionId) }
    val activeTurn = focusedRead?.activeTurnId
    if (!activeTurn.isNullOrEmpty() && focusedId.isNotEmpty()) put(focusedId, activeTurn)
}
