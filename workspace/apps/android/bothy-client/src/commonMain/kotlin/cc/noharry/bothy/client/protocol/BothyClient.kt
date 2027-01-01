package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.CapabilityRequests
import cc.noharry.agent.appserver.protocol.ClientNotifications
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsParams
import cc.noharry.agent.appserver.protocol.ConfigReloadParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.InteractionRequests
import cc.noharry.agent.appserver.protocol.InteractionRespondParams
import cc.noharry.agent.appserver.protocol.InteractionResponse
import cc.noharry.agent.appserver.protocol.McpRequests
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpStatusView
import cc.noharry.agent.appserver.protocol.McpToolsView
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.MemoryWriteResult
import cc.noharry.agent.appserver.protocol.ModelSettingsParams
import cc.noharry.agent.appserver.protocol.ModelSettingsRequests
import cc.noharry.agent.appserver.protocol.ModelSettingsSaveParams
import cc.noharry.agent.appserver.protocol.ModelSettingsView
import cc.noharry.agent.appserver.protocol.NameEnabledParams
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageReadResult
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.PictureReadParams
import cc.noharry.agent.appserver.protocol.PictureReadResult
import cc.noharry.agent.appserver.protocol.PictureRequests
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.protocol.ServerRequests
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionDeleteParams
import cc.noharry.agent.appserver.protocol.SessionExportMetricsParams
import cc.noharry.agent.appserver.protocol.SessionExportMetricsResult
import cc.noharry.agent.appserver.protocol.SessionForkParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionSubscribeParams
import cc.noharry.agent.appserver.protocol.SessionSubscribeResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionUnsubscribeParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.SwarmCloseParams
import cc.noharry.agent.appserver.protocol.SwarmCloseResult
import cc.noharry.agent.appserver.protocol.SwarmPostParams
import cc.noharry.agent.appserver.protocol.SwarmPostResult
import cc.noharry.agent.appserver.protocol.SwarmStatusParams
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.TurnInterruptParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartResult
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.bothy.client.transport.BothyTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

typealias ApprovalRequestHandler = suspend (ApprovalRequestParams) -> ApprovalDecision?
typealias ManagedApprovalRequestHandler = (ApprovalRequestParams, ReverseRpcResponder) -> Unit

/** Client identity announced during Protocol v3 `initialize`. */
data class ClientInfo(
    val name: String = "bothy-mobile",
    val version: String = BOTHY_CLIENT_VERSION,
    val title: String = "Bothy",
)

/**
 * Handshake capability policy negotiated during `initialize` (`MOBILE` vs `DESKTOP` or custom).
 *
 * Desktop profiles permit `allowShell = true` and `minSandboxMode = SandboxMode.OFF` so servers
 * like `DesktopProfileHost` / `DesktopBrokerLauncher` do not reject the handshake ceiling.
 */
data class ClientInitPolicy(
    val clientInfo: ClientInfo = ClientInfo(),
    val ceiling: ConnectionCeilingDto = MOBILE_CEILING,
    val capabilities: Set<String> = DEFAULT_CAPABILITIES,
) {
    companion object {
        val DEFAULT_CAPABILITIES: Set<String> = setOf("approvals", "questions")
        val MOBILE_CEILING: ConnectionCeilingDto = ConnectionCeilingDto(
            interactive = true,
            maxApprovalMode = ApprovalMode.APPROVE_ALL,
            allowShell = false,
            allowFileEdit = true,
            minSandboxMode = SandboxMode.AUTO,
        )
        val DESKTOP_CEILING: ConnectionCeilingDto = ConnectionCeilingDto(
            interactive = true,
            maxApprovalMode = ApprovalMode.APPROVE_ALL,
            allowShell = true,
            allowFileEdit = true,
            minSandboxMode = SandboxMode.OFF,
        )
        val MOBILE: ClientInitPolicy = ClientInitPolicy(
            clientInfo = ClientInfo(name = "bothy-mobile", version = BOTHY_CLIENT_VERSION, title = "Bothy Mobile"),
            ceiling = MOBILE_CEILING,
            capabilities = DEFAULT_CAPABILITIES,
        )
        val DESKTOP: ClientInitPolicy = ClientInitPolicy(
            clientInfo = ClientInfo(name = "bothy-desktop", version = BOTHY_CLIENT_VERSION, title = "Bothy Desktop"),
            ceiling = DESKTOP_CEILING,
            capabilities = DEFAULT_CAPABILITIES,
        )
    }
}

/** Result of [BothyClient.startHandshake], returning `InitializeResult` plus buffered early notifications. */
data class ConnectHandshake(
    val initializeResult: InitializeResult,
    val earlyNotifications: List<JsonRpcNotification>,
)

/** Request params for `cards/read` (`CardsPlugin`). */
@Serializable
data class CardsReadParams(val sessionId: String? = null)

/** Response payload for `cards/read` (`CardsPlugin`). */
@Serializable
data class CardsReadResult(
    val offer: Offer? = null,
    val offers: Map<String, Offer> = emptyMap(),
)

/** One Android device tool server status entry returned by `deviceTools/list` (`DeviceToolsPlugin`). */
@Serializable
data class DeviceToolServerStatusDto(
    val id: String,
    val title: String = "",
    val enabled: Boolean = false,
    val notificationAccessGranted: Boolean? = null,
)

/** Response payload for `deviceTools/list` (`DeviceToolsPlugin`). */
@Serializable
data class DeviceToolsListResultDto(
    val servers: List<DeviceToolServerStatusDto> = emptyList(),
)

/**
 * High-level typed RPC client for KMP 1.0 `agent-app-protocol` v3 (`PROTOCOL_VERSION = 3`)
 * with full mobile plugin routes and optional desktop/swarm extensions.
 */
class BothyClient(
    transport: BothyTransport,
    val initPolicy: ClientInitPolicy = ClientInitPolicy.MOBILE,
    val clientInfo: ClientInfo = initPolicy.clientInfo,
    val ceiling: ConnectionCeilingDto = initPolicy.ceiling,
    val capabilities: Set<String> = initPolicy.capabilities,
    private val externalOnNotification: ((JsonRpcNotification) -> Unit)? = null,
    onClosed: (() -> Unit)? = null,
    onError: ((Throwable) -> Unit)? = null,
    defaultTimeoutMs: Long = BothyRpcPeer.DEFAULT_TIMEOUT_MS,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val notificationMutex = Mutex()
    private var bufferDepth: Int = 1
    private val bufferedNotifications = mutableListOf<JsonRpcNotification>()

    val peer: BothyRpcPeer = BothyRpcPeer(
        transport = transport,
        onNotification = ::handleNotification,
        onClosed = onClosed,
        onError = onError,
        defaultTimeoutMs = defaultTimeoutMs,
        dispatcher = dispatcher,
    )

    var onApprovalRequest: ApprovalRequestHandler? = null
    var onManagedApprovalRequest: ManagedApprovalRequestHandler? = null

    val isClosed: Boolean get() = peer.isClosed

    init {
        peer.registerManagedHandler(ServerRequests.APPROVAL_REQUEST.name, ::handleManagedApproval)
    }

    /**
     * Executes `initialize`. When [deferLiveNotifications] is true, notifications continue
     * buffering in strict FIFO order until [resumeNotificationsAfterSnapshot] atomically installs
     * the hydrated snapshot and replays buffered events.
     */
    suspend fun startHandshake(
        deferLiveNotifications: Boolean = false,
        pinnedEndpoint: String? = null,
    ): ConnectHandshake {
        val effectiveCeiling = if (pinnedEndpoint != null) ceiling.copy(pinnedEndpoint = pinnedEndpoint) else ceiling
        val params = InitializeParams(
            clientName = clientInfo.name,
            clientVersion = clientInfo.version,
            ceiling = effectiveCeiling,
            capabilities = capabilities,
        )
        val raw = peer.requestRaw(
            ClientRequests.INITIALIZE.name,
            ProtocolJson.encodeToJsonElement(InitializeParams.serializer(), params),
        )
        val initResult = decodeInitializeResult(raw)
        if (deferLiveNotifications) {
            return ConnectHandshake(initializeResult = initResult, earlyNotifications = emptyList())
        }
        val buffered = notificationMutex.withLock {
            bufferDepth = (bufferDepth - 1).coerceAtLeast(0)
            bufferedNotifications.toList().also { bufferedNotifications.clear() }
        }
        return ConnectHandshake(initializeResult = initResult, earlyNotifications = buffered)
    }

    /**
     * Atomically hands all notifications buffered since connection open to [installAndReplay]
     * under [notificationMutex] and then enables live notification delivery, preventing initial
     * snapshot writes from ever overwriting live events.
     */
    suspend fun resumeNotificationsAfterSnapshot(installAndReplay: (List<JsonRpcNotification>) -> Unit) {
        notificationMutex.withLock {
            val buffered = bufferedNotifications.toList()
            bufferedNotifications.clear()
            try {
                installAndReplay(buffered)
            } finally {
                bufferDepth = (bufferDepth - 1).coerceAtLeast(0)
            }
        }
    }

    /**
     * Buffers incoming notifications across an asynchronous snapshot read/subscribe ([load]) and
     * atomically delivers them in strict FIFO order to [installAndReplay] before resuming live delivery.
     */
    suspend fun <T> withBufferedNotifications(
        load: suspend () -> T,
        installAndReplay: (T, List<JsonRpcNotification>) -> Unit,
    ): T {
        notificationMutex.withLock { bufferDepth++ }
        val loaded = try {
            load()
        } catch (error: Throwable) {
            releaseBufferOnFailure()
            throw error
        }
        notificationMutex.withLock {
            val drained = bufferedNotifications.toList()
            bufferedNotifications.clear()
            try {
                installAndReplay(loaded, drained)
            } finally {
                bufferDepth = (bufferDepth - 1).coerceAtLeast(0)
            }
        }
        return loaded
    }

    /** Completes handshake with `initialized` notification and optional `app/inFront`. */
    suspend fun finishHandshake(inFront: Boolean = true) {
        peer.notify(ClientNotifications.INITIALIZED, Empty)
        runCatching { setAppInFront(inFront) }
    }

    /** Closes the underlying peer and cancels internal scopes. */
    suspend fun close() {
        peer.close()
        scope.cancel()
    }

    /** Sends an arbitrary typed `agent-app-protocol` [RequestMethod]. */
    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P, timeoutMs: Long? = null): R =
        peer.request(method, params, timeoutMs)

    // --- Canonical Protocol v3 Sessions ---

    suspend fun listSessions(
        limit: Int = 50,
        cursor: String? = null,
        workspaceId: String? = null,
    ): SessionPageDto = peer.request(
        ClientRequests.SESSION_LIST,
        SessionListParams(workspaceId = workspaceId, cursor = cursor, limit = limit),
    )

    suspend fun createSession(
        title: String? = null,
        scene: String? = null,
        workspaceId: String? = null,
        approvalMode: ApprovalMode? = null,
    ): SessionSummaryDto = peer.request(
        ClientRequests.SESSION_CREATE,
        SessionCreateParams(title = title, scene = scene, workspaceId = workspaceId, approvalMode = approvalMode),
    )

    suspend fun openSession(sessionId: String): SessionSummaryDto =
        peer.request(ClientRequests.SESSION_OPEN, SessionOpenParams(sessionId = sessionId))

    suspend fun readSession(
        sessionId: String,
        beforeSeq: Long? = null,
        afterSeq: Long? = null,
        limit: Int = 100,
    ): SessionReadResult = peer.request(
        ClientRequests.SESSION_READ,
        SessionReadParams(sessionId = sessionId, beforeSeq = beforeSeq, afterSeq = afterSeq, limit = limit),
    )

    suspend fun forkSession(
        sessionId: String,
        atTurnId: String? = null,
        title: String? = null,
    ): SessionSummaryDto = peer.request(
        ClientRequests.SESSION_FORK,
        SessionForkParams(sessionId = sessionId, atTurnId = atTurnId, title = title),
    )

    suspend fun updateSessionMetadata(params: SessionUpdateMetadataParams): SessionSummaryDto =
        peer.request(ClientRequests.SESSION_UPDATE_METADATA, params)

    suspend fun subscribeSession(
        sessionId: String,
        afterSeq: Long? = null,
        focus: Boolean = true,
    ): SessionSubscribeResult {
        val raw = peer.requestRaw(
            ClientRequests.SESSION_SUBSCRIBE.name,
            ProtocolJson.encodeToJsonElement(
                SessionSubscribeParams.serializer(),
                SessionSubscribeParams(sessionId = sessionId, afterSeq = afterSeq, focus = focus),
            ),
        )
        return decodeSubscribeResult(raw, sessionId)
    }

    suspend fun unsubscribeSession(sessionId: String) {
        peer.requestRaw(
            ClientRequests.SESSION_UNSUBSCRIBE.name,
            ProtocolJson.encodeToJsonElement(SessionUnsubscribeParams.serializer(), SessionUnsubscribeParams(sessionId)),
        )
    }

    suspend fun deleteSession(sessionId: String): Boolean {
        val raw = peer.requestRaw(
            ClientRequests.SESSION_DELETE.name,
            ProtocolJson.encodeToJsonElement(SessionDeleteParams.serializer(), SessionDeleteParams(sessionId)),
        )
        return (raw as? JsonObject)?.get("deleted")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false
    }

    suspend fun exportMetrics(sessionId: String): SessionExportMetricsResult =
        peer.request(ClientRequests.SESSION_EXPORT_METRICS, SessionExportMetricsParams(sessionId))

    // --- Canonical Protocol v3 Turns, Approvals, Questions & Interactions ---

    suspend fun startTurn(
        sessionId: String,
        inputText: String,
        reasoningEffort: String? = null,
        approvalMode: ApprovalMode? = null,
        maxRounds: Int? = null,
        metadata: Map<String, String> = emptyMap(),
    ): TurnStartResult {
        val params = TurnStartParams(
            sessionId = sessionId,
            inputText = inputText,
            approvalMode = approvalMode,
            maxRounds = maxRounds,
            metadata = metadata,
            reasoningEffort = reasoningEffort,
        )
        val raw = peer.requestRaw(
            ClientRequests.TURN_START.name,
            ProtocolJson.encodeToJsonElement(TurnStartParams.serializer(), params),
        )
        return decodeTurnStartResult(raw, sessionId)
    }

    suspend fun steerTurn(sessionId: String, text: String): TurnSteerResult =
        peer.request(ClientRequests.TURN_STEER, TurnSteerParams(sessionId = sessionId, text = text))

    suspend fun interruptTurn(sessionId: String, reason: String? = null): Boolean {
        val raw = peer.requestRaw(
            ClientRequests.TURN_INTERRUPT.name,
            ProtocolJson.encodeToJsonElement(TurnInterruptParams.serializer(), TurnInterruptParams(sessionId, reason)),
        )
        return (raw as? JsonObject)?.get("interrupted")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false
    }

    suspend fun respondApproval(
        sessionId: String,
        approvalId: String,
        decision: ApprovalDecision,
        reason: String? = null,
    ): Boolean {
        val raw = peer.requestRaw(
            ClientRequests.APPROVAL_RESPOND.name,
            ProtocolJson.encodeToJsonElement(
                ApprovalRespondParams.serializer(),
                ApprovalRespondParams(sessionId, approvalId, decision, reason),
            ),
        )
        return (raw as? JsonObject)?.get("accepted")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false
    }

    suspend fun answerQuestion(
        sessionId: String,
        questionId: String,
        answerText: String,
    ): Boolean {
        val raw = peer.requestRaw(
            ClientRequests.QUESTION_ANSWER.name,
            ProtocolJson.encodeToJsonElement(
                QuestionAnswerParams.serializer(),
                QuestionAnswerParams(sessionId, questionId, answerText),
            ),
        )
        return (raw as? JsonObject)?.get("accepted")?.let { (it as? JsonPrimitive)?.booleanOrNull } ?: false
    }

    suspend fun respondInteraction(interactionId: String, response: InteractionResponse) {
        peer.request(InteractionRequests.RESPOND, InteractionRespondParams(interactionId, response))
    }

    // --- Canonical Protocol v3 Config ---

    suspend fun getConfig(): ConfigSnapshotDto = decodeConfigSnapshot(peer.requestRaw(ClientRequests.CONFIG_GET.name))

    suspend fun setConfigOption(key: String, value: JsonElement): ConfigSnapshotDto = decodeConfigSnapshot(
        peer.requestRaw(
            ClientRequests.CONFIG_SET_OPTION.name,
            ProtocolJson.encodeToJsonElement(ConfigSetOptionParams.serializer(), ConfigSetOptionParams(key, value)),
        ),
    )

    suspend fun setConfigOption(key: String, value: String?): ConfigSnapshotDto =
        setConfigOption(key, value?.let(::JsonPrimitive) ?: JsonNull)

    suspend fun setConfigModel(
        model: String,
        providerId: String? = null,
        setActive: Boolean = true,
    ): ConfigSnapshotDto = decodeConfigSnapshot(
        peer.requestRaw(
            ClientRequests.CONFIG_SET_MODEL.name,
            ProtocolJson.encodeToJsonElement(
                ConfigSetModelParams.serializer(),
                ConfigSetModelParams(providerId = providerId, model = model, setActive = setActive),
            ),
        ),
    )

    suspend fun connectProvider(
        baseUrl: String,
        providerId: String? = null,
        wire: String? = null,
        model: String? = null,
        apiKey: String? = null,
        headers: Map<String, String> = emptyMap(),
        setActive: Boolean = true,
    ): ConfigSnapshotDto = decodeConfigSnapshot(
        peer.requestRaw(
            ClientRequests.CONFIG_CONNECT.name,
            ProtocolJson.encodeToJsonElement(
                ConfigConnectParams.serializer(),
                ConfigConnectParams(
                    providerId = providerId,
                    baseUrl = baseUrl,
                    wire = wire,
                    model = model,
                    apiKey = apiKey,
                    headers = headers,
                    setActive = setActive,
                ),
            ),
        ),
    )

    suspend fun fetchConfigModels(
        providerId: String? = null,
        baseUrl: String? = null,
    ): List<String> {
        val raw = peer.requestRaw(
            ClientRequests.CONFIG_FETCH_MODELS.name,
            ProtocolJson.encodeToJsonElement(
                ConfigFetchModelsParams.serializer(),
                ConfigFetchModelsParams(providerId = providerId, baseUrl = baseUrl),
            ),
            timeoutMs = FETCH_MODELS_TIMEOUT_MS,
        )
        val array = (raw as? JsonObject)?.get("models") as? JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }

    suspend fun reloadConfig(force: Boolean = false): ConfigSnapshotDto = decodeConfigSnapshot(
        peer.requestRaw(
            ClientRequests.CONFIG_RELOAD.name,
            ProtocolJson.encodeToJsonElement(ConfigReloadParams.serializer(), ConfigReloadParams(force)),
        ),
    )

    // --- Mobile & First-Party Plugin Extension Routes ---

    suspend fun setAppInFront(on: Boolean) {
        peer.request(FeatureRequests.APP_IN_FRONT, FlagParams(on))
    }

    suspend fun notifyLanguageChanged() {
        peer.request(FeatureRequests.LANGUAGE_CHANGED, Empty)
    }

    suspend fun listServices(): List<ServiceView> = peer.request(ServiceRequests.LIST, Empty).services

    suspend fun setAndroidUse(on: Boolean) {
        peer.request(CapabilityRequests.SET_ANDROID_USE, FlagParams(on))
    }

    suspend fun setBasicTool(name: String, enabled: Boolean) {
        peer.request(CapabilityRequests.SET_BASIC_TOOL, NameEnabledParams(name, enabled))
    }

    suspend fun setSkillEnabled(id: String, enabled: Boolean) {
        peer.request(CapabilityRequests.SET_SKILL, EnabledParams(id, enabled))
    }

    suspend fun listDeviceTools(): List<DeviceToolServerStatusDto> {
        val raw = peer.requestRaw(DEVICE_TOOLS_LIST)
        return ProtocolJson.decodeFromJsonElement(DeviceToolsListResultDto.serializer(), raw).servers
    }

    suspend fun setDeviceToolEnabled(id: String, enabled: Boolean) {
        peer.requestRaw(
            DEVICE_TOOLS_SET_ENABLED,
            ProtocolJson.encodeToJsonElement(EnabledParams.serializer(), EnabledParams(id, enabled)),
        )
    }

    suspend fun readCards(sessionId: String? = null): CardsReadResult {
        val raw = peer.requestRaw(
            CARDS_READ_METHOD,
            ProtocolJson.encodeToJsonElement(CardsReadParams.serializer(), CardsReadParams(sessionId)),
        )
        return runCatching { ProtocolJson.decodeFromJsonElement(CardsReadResult.serializer(), raw) }
            .getOrDefault(CardsReadResult())
    }

    suspend fun readModelSettings(
        profile: ProviderEditState,
        models: List<String>,
    ): List<ModelSettingsView> = peer.request(
        ModelSettingsRequests.MODELS_READ,
        ModelSettingsParams(profile = profile, models = models),
    ).models

    suspend fun saveModelSettings(
        profile: ProviderEditState,
        models: List<ModelSettingsView>,
    ) {
        peer.request(
            ModelSettingsRequests.MODELS_SAVE,
            ModelSettingsSaveParams(profile = profile, models = models),
        )
    }

    suspend fun readMcpStatus(): McpStatusView = peer.request(McpRequests.STATUS, Empty)

    suspend fun listMcpTools(providerId: String): McpToolsView =
        peer.request(McpRequests.TOOLS, IdParams(providerId))

    suspend fun setMcpEnabled(id: String, enabled: Boolean) {
        peer.request(SettingsRequests.MCP_SET_ENABLED, EnabledParams(id, enabled))
    }

    suspend fun saveMcpServer(draft: McpServerDraft): SaveResult =
        peer.request(SettingsRequests.MCP_SAVE, draft)

    suspend fun deleteMcpServer(id: String) {
        peer.request(SettingsRequests.MCP_DELETE, IdParams(id))
    }

    suspend fun readMemory(): MemoryView =
        ProtocolJson.decodeFromJsonElement(MemoryView.serializer(), peer.requestRaw(MEMORY_READ_METHOD))

    suspend fun setMemoryEnabled(on: Boolean) {
        peer.request(MemoryRequests.SET_ENABLED, FlagParams(on))
    }

    suspend fun writeMemory(
        category: MemoryCategory,
        content: String,
        id: String? = null,
    ): MemoryWriteResult = peer.request(MemoryRequests.WRITE, MemoryWriteParams(category, content, id))

    suspend fun deleteMemory(id: String) {
        peer.request(MemoryRequests.DELETE, IdParams(id))
    }

    suspend fun clearMemory(): Boolean = peer.request(MemoryRequests.CLEAR, Empty).done

    suspend fun readUsage(): UsageData = peer.request(UsageRequests.READ, Empty)

    suspend fun readPage(reference: String): PageReadResult =
        peer.request(PageRequests.READ, PageReadParams(reference))

    suspend fun readPicture(reference: String): PictureReadResult =
        peer.request(PictureRequests.READ, PictureReadParams(reference))

    suspend fun listPlugins(): List<PluginView> = peer.request(PluginRequests.LIST, Empty).plugins

    suspend fun clearData(also: List<String> = emptyList()): Boolean =
        peer.request(SettingsRequests.DATA_CLEAR, DataClearParams(also)).cleared

    // --- Optional Desktop & Swarm Extension Routes ---

    suspend fun workspaceStatus(): WorkspaceStatusDto =
        peer.request(DesktopClientMethods.WORKSPACE_STATUS, Empty)

    suspend fun undoTurn(params: TurnUndoParams): TurnUndoResult =
        peer.request(DesktopClientMethods.TURN_UNDO, params)

    suspend fun listCheckpoints(sessionId: String? = null, limit: Int = 50): CheckpointListResult =
        peer.request(DesktopClientMethods.CHECKPOINT_LIST, CheckpointListParams(sessionId, limit))

    suspend fun listWorktrees(swarmId: String? = null): WorktreeListResult =
        peer.request(DesktopClientMethods.WORKTREE_LIST, WorktreeListParams(swarmId))

    suspend fun diffWorktree(workspaceId: String, maxBytes: Int = 65_536): WorktreeDiffResult =
        peer.request(DesktopClientMethods.WORKTREE_DIFF, WorktreeDiffParams(workspaceId, maxBytes))

    suspend fun integrateWorktree(workspaceId: String, confirm: Boolean = false): WorktreeIntegrateResult =
        peer.request(DesktopClientMethods.WORKTREE_INTEGRATE, WorktreeIntegrateParams(workspaceId, confirm))

    suspend fun discardWorktree(workspaceId: String, confirm: Boolean = false): WorktreeDiscardResult =
        peer.request(DesktopClientMethods.WORKTREE_DISCARD, WorktreeDiscardParams(workspaceId, confirm))

    suspend fun listDesktopProviders(): DesktopProvidersListResult =
        peer.request(DesktopClientMethods.PROVIDERS_LIST, Empty)

    suspend fun deleteDesktopProvider(providerId: String): DesktopProviderDeleteResult =
        peer.request(DesktopClientMethods.PROVIDER_DELETE, DesktopProviderDeleteParams(providerId))

    suspend fun listDesktopAcpAgents(): DesktopAcpAgentsListResult =
        peer.request(DesktopAcpClientMethods.AGENTS_LIST, Empty)

    suspend fun saveDesktopAcpAgent(params: DesktopAcpAgentSaveParams): DesktopAcpAgentDto =
        peer.request(DesktopAcpClientMethods.AGENT_SAVE, params)

    suspend fun deleteDesktopAcpAgent(id: String): DesktopAcpAgentDeleteResult =
        peer.request(DesktopAcpClientMethods.AGENT_DELETE, DesktopAcpAgentDeleteParams(id))

    suspend fun listDesktopAcpRuns(): DesktopAcpRunsListResult =
        peer.request(DesktopAcpClientMethods.RUNS_LIST, Empty)

    suspend fun startDesktopAcpRun(params: DesktopAcpRunStartParams): DesktopAcpRunDto =
        peer.request(DesktopAcpClientMethods.RUN_START, params)

    suspend fun cancelDesktopAcpRun(runId: String): DesktopAcpRunCancelResult =
        peer.request(DesktopAcpClientMethods.RUN_CANCEL, DesktopAcpRunCancelParams(runId))

    suspend fun respondDesktopAcpPermission(params: DesktopAcpPermissionRespondParams): DesktopAcpPermissionRespondResult =
        peer.request(DesktopAcpClientMethods.PERMISSION_RESPOND, params)

    suspend fun swarmLaunch(params: DesktopSwarmLaunchParams): DesktopSwarmLaunchResult =
        peer.request(DesktopClientMethods.SWARM_LAUNCH, params)

    suspend fun swarmStatus(sessionId: String): SwarmStatusResult =
        peer.request(ClientRequests.SWARM_STATUS, SwarmStatusParams(sessionId))

    suspend fun swarmBoard(sessionId: String, afterSeq: Long? = null, limit: Int = 100): SwarmBoardResult =
        peer.request(ClientRequests.SWARM_BOARD, SwarmBoardParams(sessionId, afterSeq, limit))

    suspend fun swarmPost(sessionId: String, body: String, directedTo: String? = null): SwarmPostResult =
        peer.request(ClientRequests.SWARM_POST, SwarmPostParams(sessionId, body, directedTo))

    suspend fun swarmClose(sessionId: String, memberId: String? = null, reason: String? = null): SwarmCloseResult =
        peer.request(ClientRequests.SWARM_CLOSE, SwarmCloseParams(sessionId, memberId, reason))

    // --- Internal Handshake & Reverse Approval Dispatch ---

    private suspend fun handleNotification(notification: JsonRpcNotification) {
        notificationMutex.withLock {
            if (bufferDepth > 0) {
                bufferedNotifications += notification
                return
            }
            externalOnNotification?.invoke(notification)
        }
    }

    private suspend fun releaseBufferOnFailure() {
        notificationMutex.withLock {
            bufferDepth = (bufferDepth - 1).coerceAtLeast(0)
            if (bufferDepth == 0 && bufferedNotifications.isNotEmpty()) {
                val drained = bufferedNotifications.toList()
                bufferedNotifications.clear()
                drained.forEach { externalOnNotification?.invoke(it) }
            }
        }
    }

    private fun handleManagedApproval(request: JsonRpcRequest, responder: ReverseRpcResponder) {
        val ask = decodeApprovalRequest(request.params)
        val managed = onManagedApprovalRequest
        if (managed != null) {
            managed(ask, responder)
            return
        }
        scope.launch { handleSimpleApproval(ask, responder) }
    }

    private suspend fun handleSimpleApproval(ask: ApprovalRequestParams, responder: ReverseRpcResponder) {
        val handler = onApprovalRequest
        if (handler == null) {
            runCatching {
                responder.respondError(JsonRpcErrorCodes.METHOD_NOT_FOUND, "No approval handler registered.")
            }
            return
        }
        try {
            val decision = handler(ask)
            if (decision == null) {
                runCatching { responder.respondError(JsonRpcErrorCodes.REJECTED, "Approval not decided locally.") }
                return
            }
            responder.respondResult(
                buildJsonObject {
                    put("sessionId", ask.sessionId)
                    put("approvalId", ask.approvalId)
                    put("decision", decision.name)
                },
            )
        } catch (error: BothyRpcException) {
            runCatching { responder.respondError(error.code, error.message, error.data) }
        } catch (error: Throwable) {
            runCatching { responder.respondError(JsonRpcErrorCodes.INTERNAL_ERROR, error.toString()) }
        }
    }

    companion object {
        private const val FETCH_MODELS_TIMEOUT_MS = 30_000L
        private const val DEVICE_TOOLS_LIST = "deviceTools/list"
        private const val DEVICE_TOOLS_SET_ENABLED = "deviceTools/setEnabled"
        private const val CARDS_READ_METHOD = "cards/read"
        private const val MEMORY_READ_METHOD = "memory/read"
    }
}

private fun decodeInitializeResult(raw: JsonElement): InitializeResult =
    runCatching { ProtocolJson.decodeFromJsonElement(InitializeResult.serializer(), raw) }.getOrElse {
        val obj = raw as? JsonObject ?: JsonObject(emptyMap())
        InitializeResult(
            protocolVersion = obj.longOrNull("protocolVersion")?.toInt() ?: PROTOCOL_VERSION,
            serverName = obj.stringOrEmpty("serverName"),
            serverVersion = obj.stringOrEmpty("serverVersion"),
            features = (obj["features"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet()
                ?: emptySet(),
            configRevision = obj.longOrNull("configRevision") ?: 0L,
            canonicalEndpoint = obj.stringOrNull("canonicalEndpoint"),
            profileId = obj.stringOrEmpty("profileId"),
            workspaceRoot = obj.stringOrNull("workspaceRoot"),
            approvalMode = parseApprovalMode(obj.stringOrNull("approvalMode")),
            sandboxMode = parseSandboxMode(obj.stringOrNull("sandboxMode")),
            shellEnabled = (obj["shellEnabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
            fileEditEnabled = (obj["fileEditEnabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
        )
    }

private fun decodeConfigSnapshot(raw: JsonElement): ConfigSnapshotDto =
    runCatching { ProtocolJson.decodeFromJsonElement(ConfigSnapshotDto.serializer(), raw) }.getOrElse {
        val obj = raw as? JsonObject ?: JsonObject(emptyMap())
        ConfigSnapshotDto(
            revision = obj.longOrNull("revision") ?: 0L,
            providerId = obj.stringOrEmpty("providerId"),
            model = obj.stringOrEmpty("model"),
            baseUrl = obj.stringOrEmpty("baseUrl"),
            wire = obj.stringOrEmpty("wire"),
            canonicalEndpoint = obj.stringOrNull("canonicalEndpoint"),
            approvalMode = parseApprovalMode(obj.stringOrNull("approvalMode")),
            sandboxMode = parseSandboxMode(obj.stringOrNull("sandboxMode")),
            shellEnabled = (obj["shellEnabled"] as? JsonPrimitive)?.booleanOrNull ?: false,
            fileEditEnabled = (obj["fileEditEnabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
            hasApiKey = (obj["hasApiKey"] as? JsonPrimitive)?.booleanOrNull ?: false,
            headerKeys = (obj["headerKeys"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?: emptyList(),
            cliPinned = (obj["cliPinned"] as? JsonPrimitive)?.booleanOrNull ?: false,
            reasoningEffort = obj.stringOrNull("reasoningEffort"),
            planMode = (obj["planMode"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

private fun decodeSubscribeResult(raw: JsonElement, fallbackSessionId: String): SessionSubscribeResult =
    runCatching { ProtocolJson.decodeFromJsonElement(SessionSubscribeResult.serializer(), raw) }.getOrElse {
        val obj = raw as? JsonObject ?: JsonObject(emptyMap())
        SessionSubscribeResult(
            sessionId = obj.stringOrNull("sessionId") ?: fallbackSessionId,
            cursorSeq = obj.longOrNull("cursorSeq") ?: 0L,
            activeTurnId = obj.stringOrNull("activeTurnId"),
        )
    }

private fun decodeTurnStartResult(raw: JsonElement, fallbackSessionId: String): TurnStartResult =
    runCatching { ProtocolJson.decodeFromJsonElement(TurnStartResult.serializer(), raw) }.getOrElse {
        val obj = raw as? JsonObject ?: JsonObject(emptyMap())
        TurnStartResult(
            sessionId = obj.stringOrNull("sessionId") ?: fallbackSessionId,
            turnId = obj.stringOrEmpty("turnId"),
            configRevision = obj.longOrNull("configRevision") ?: 0L,
        )
    }

internal fun decodeApprovalRequest(raw: JsonElement?): ApprovalRequestParams {
    if (raw != null) {
        runCatching { return ProtocolJson.decodeFromJsonElement(ApprovalRequestParams.serializer(), raw) }
    }
    val obj = raw as? JsonObject ?: JsonObject(emptyMap())
    return ApprovalRequestParams(
        sessionId = obj.stringOrEmpty("sessionId"),
        turnId = obj.stringOrEmpty("turnId"),
        approvalId = obj.stringOrEmpty("approvalId"),
        callId = obj.stringOrEmpty("callId"),
        tool = obj.stringOrNull("tool") ?: obj.stringOrEmpty("toolName"),
        argumentsJson = obj.stringOrEmpty("argumentsJson"),
        domain = obj.stringOrEmpty("domain"),
        reason = obj.stringOrEmpty("reason"),
        alwaysAsk = (obj["alwaysAsk"] as? JsonPrimitive)?.booleanOrNull ?: false,
        expiresAtEpochMillis = obj.longOrNull("expiresAtEpochMillis"),
    )
}

internal fun parseApprovalMode(raw: String?): ApprovalMode =
    ApprovalMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ApprovalMode.ASK

internal fun parseSandboxMode(raw: String?): SandboxMode =
    SandboxMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SandboxMode.AUTO
