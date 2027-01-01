@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ContextUsage
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.McpStatusView
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.bothy.client.protocol.BothyClient
import cc.noharry.bothy.client.protocol.BothyRpcException
import cc.noharry.bothy.client.protocol.BothyRpcPeer
import cc.noharry.bothy.client.protocol.ClientInfo
import cc.noharry.bothy.client.protocol.ClientInitPolicy
import cc.noharry.bothy.client.protocol.ConcurrentMap
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.JsonRpcErrorOrigin
import cc.noharry.bothy.client.protocol.ReverseRpcResponder
import cc.noharry.bothy.client.protocol.stringOrEmpty
import cc.noharry.bothy.client.protocol.toConversationItem
import cc.noharry.bothy.client.transport.BothyTransport
import cc.noharry.bothy.client.transport.ConnectionState
import cc.noharry.bothy.client.transport.DeviceBridgeException
import cc.noharry.bothy.client.transport.DeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.client.transport.NoOpDeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.TcpLineTransport
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

typealias BothyTransportFactory = suspend () -> BothyTransport

/** Outcome of an action executed with action-scoped error ownership via [BothyStore.runScopedAction]. */
data class ScopedActionResult<T>(
    val value: T,
    val error: String? = null,
)

internal class ScopedActionErrorSink : AbstractCoroutineContextElement(Key) {
    var lastError: String? = null

    companion object Key : CoroutineContext.Key<ScopedActionErrorSink>
}

internal data class ApprovalHandleKey(
    val generation: Int,
    val sessionId: String,
    val approvalId: String,
)

internal class PendingReverseApprovalHandle(
    val generation: Int,
    val request: ApprovalRequestParams,
    val responder: ReverseRpcResponder,
    var settling: Boolean = false,
)

private data class SessionLoadBundle(
    val read: SessionReadResult,
    val offers: Map<String, Offer>,
)

/**
 * Reactive pure-KMP state store for Protocol v3 backed by [StateFlow] with ~32ms conflated
 * streaming delta batching, serialized connection lifecycle, snapshot-before-replay notification
 * ordering, canonical endpoint re-binding, and atomic `(generation, sessionId, approvalId)` approvals.
 */
class BothyStore(
    private val transportFactory: BothyTransportFactory? = null,
    internal val deviceBridge: DeviceCapabilitiesBridge = NoOpDeviceCapabilitiesBridge(),
    internal val preferences: AppPreferences? = null,
    private val initPolicy: ClientInitPolicy = ClientInitPolicy.MOBILE,
    private val clientInfo: ClientInfo = initPolicy.clientInfo,
    private val requestTimeoutMs: Long = BothyRpcPeer.DEFAULT_TIMEOUT_MS,
    private val deltaFlushIntervalMs: Long = DEFAULT_DELTA_FLUSH_MS,
    internal val defaultScene: String = DEFAULT_SCENE,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    internal val storeDispatcher: CoroutineDispatcher = dispatcher
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)

    private val lifecycleMutex = Mutex()
    private val focusMutex = Mutex()
    internal val approvalMutex = Mutex()
    internal val cacheMutex = Mutex()

    private val latestState = AtomicReference(BothyState())
    private val stateFlow = MutableStateFlow(BothyState())
    private val deltaFlushScheduled = AtomicBoolean(false)
    private val deltaFlushJob = AtomicReference<Job?>(null)

    internal val disposed = AtomicBoolean(false)
    private val inFront = AtomicBoolean(true)
    internal val connectGen = AtomicInt(0)
    internal val selectionEpochCounter = AtomicInt(0)
    internal val dataEpochCounter = AtomicInt(0)
    internal val transcriptRevCounter = AtomicLong(0L)
    internal val boundCanonicalEndpoint = AtomicReference<String?>(null)

    internal val activeClient = AtomicReference<BothyClient?>(null)
    private val connectingClient = AtomicReference<BothyClient?>(null)
    internal val approvalHandles = ConcurrentMap<ApprovalHandleKey, PendingReverseApprovalHandle>()
    internal val pageCache = LinkedHashMap<String, String>()
    internal val pictureCache = LinkedHashMap<String, ByteArray>()

    /** Observable Compose-friendly state stream with conflated ~32ms streaming delta batching. */
    val state: StateFlow<BothyState> = stateFlow.asStateFlow()

    /** Latest committed state snapshot (always includes un-flushed streaming deltas). */
    val currentState: BothyState get() = latestState.load()
    val deviceStatus: DeviceStatus get() = currentState.deviceStatus
    val services: List<ServiceView> get() = currentState.services
    val mcpStatus: McpStatusView get() = currentState.mcpStatus
    val usageData: UsageData? get() = currentState.usageData
    val lastActionError: String? get() = currentState.lastActionError
    val connectionGeneration: Int get() = connectGen.load()
    val selectionEpoch: Int get() = selectionEpochCounter.load()
    val dataEpoch: Int get() = dataEpochCounter.load()
    val transcriptRevision: Long get() = transcriptRevCounter.load()

    fun clearActionError() {
        if (currentState.lastActionError == null) return
        updateStateImmediate { it.copy(lastActionError = null) }
    }

    fun consumeLastActionError(): String? {
        val current = currentState.lastActionError ?: return null
        updateStateImmediate { it.copy(lastActionError = null) }
        return current
    }

    fun dismissBanner() {
        if (currentState.bannerMessage == null) return
        updateStateImmediate { it.copy(bannerMessage = null) }
    }

    /** Executes [action] capturing any store action error in [ScopedActionResult.error] instead of global state. */
    suspend fun <T> runScopedAction(action: suspend () -> T): ScopedActionResult<T> {
        val sink = ScopedActionErrorSink()
        val value = withContext(sink) { action() }
        return ScopedActionResult(value = value, error = sink.lastError)
    }

    /** Opens a serialized connection generation, executes Protocol v3 handshake, and hydrates initial state. */
    suspend fun connect() {
        connectInternal(pinnedEndpoint = null, preferredSessionId = null, throwOnError = false)
    }

    /** Reconnects and re-handshakes on canonical endpoint change while restoring the active thread. */
    internal suspend fun reconnectForEndpointChange(newEndpoint: String) {
        lifecycleMutex.withLock {
            if (disposed.load()) return
            if (boundCanonicalEndpoint.load() == newEndpoint && currentState.connected) return
            val generation = connectGen.fetchAndAdd(1) + 1
            val restoreSessionId = currentState.focusedSessionId.takeIf { it.isNotEmpty() }
            connectOnce(
                generation = generation,
                pinnedEndpoint = newEndpoint,
                preferredSessionId = restoreSessionId,
                throwOnError = true,
            )
        }
    }

    /** Disconnects cleanly, failing closed on any pending reverse approvals without approving. */
    suspend fun disconnect() {
        val generation = connectGen.fetchAndAdd(1) + 1
        connectingClient.load()?.let { scope.launch { runCatching { it.close() } } }
        lifecycleMutex.withLock {
            tearDownClient()
            boundCanonicalEndpoint.store(null)
            if (disposed.load() || generation != connectGen.load()) return
            clearGenerationCaches()
            selectionEpochCounter.fetchAndAdd(1)
            setStateImmediate(
                BothyState(
                    connectionPhase = ConnectionPhase.DISCONNECTED,
                    connectionGeneration = generation,
                    deviceStatus = currentState.deviceStatus,
                ),
            )
        }
    }

    suspend fun setAppInFront(on: Boolean) {
        inFront.store(on)
        if (on) scope.launch { refreshDeviceStatus() }
        val client = activeClient.load()
        if (client == null || !currentState.connected) return
        try {
            client.setAppInFront(on)
        } catch (_: Throwable) {
            // Ignore transient lifecycle errors while reconnecting.
        }
    }

    suspend fun notifyLanguageChanged(): Boolean {
        val client = activeClient.load()
        if (client == null || !currentState.connected) return false
        return guardAction { client.notifyLanguageChanged() }
    }

    // --- Sessions, Turns & Transcript ---

    suspend fun startNewThread(scene: String = defaultScene): Boolean = guardAction {
        val client = requireClient()
        val created = client.createSession(scene = scene)
        focusSession(client, created.sessionId)
        refreshSessions()
    }

    suspend fun selectThread(sessionId: String): Boolean = guardAction {
        focusSession(requireClient(), sessionId)
    }

    suspend fun refreshActiveThread(): Boolean {
        val sid = currentState.focusedSessionId
        if (sid.isEmpty()) return false
        return guardAction { resyncSession(sid, resubscribe = false) }
    }

    suspend fun refreshSessions() {
        val client = activeClient.load()
        val generation = connectGen.load()
        if (client == null || !currentState.connected) return
        try {
            val page = client.listSessions()
            if (disposed.load() || generation != connectGen.load()) return
            updateStateImmediate { it.copy(sessions = page.items, sessionsNextCursor = page.nextCursor, sessionsLoading = false) }
        } catch (_: Throwable) {
            // Keep last known session list on transient error.
        }
    }

    suspend fun deleteThread(sessionId: String): Boolean = guardAction {
        val client = requireClient()
        client.deleteSession(sessionId)
        refreshSessions()
        if (currentState.focusedSessionId == sessionId) {
            val nextId = currentState.sessions.firstOrNull()?.sessionId.orEmpty()
            if (nextId.isNotEmpty()) {
                focusSession(client, nextId)
            } else {
                clearFocusedSelection()
            }
        }
    }

    suspend fun sendMessage(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return guardAction {
            val client = requireClient()
            var sid = currentState.focusedSessionId
            var created: SessionSummaryDto? = null
            if (sid.isEmpty()) {
                created = client.createSession(scene = defaultScene)
                sid = created.sessionId
                focusSession(client, sid)
            }
            val autoTitled = maybeAutoTitleOnSend(client, sid, trimmed, created)
            if (created != null && !autoTitled) scope.launch { refreshSessions() }
            val optimisticId = appendOptimisticUserMessage(sid, trimmed, steering = false)
            try {
                val started = client.startTurn(
                    sessionId = sid,
                    inputText = trimmed,
                    reasoningEffort = currentState.config.reasoningEffort,
                )
                bindOptimisticUserTurnId(sid, optimisticId, started.turnId)
            } catch (t: Throwable) {
                removeOptimisticUserMessage(sid, optimisticId)
                throw t
            }
        }
    }

    suspend fun steerMessage(text: String): Boolean {
        val trimmed = text.trim()
        val sid = currentState.focusedSessionId
        if (trimmed.isEmpty() || sid.isEmpty()) return false
        var accepted = false
        val ok = guardAction {
            val optimisticId = appendOptimisticUserMessage(sid, trimmed, steering = true)
            val res = try {
                requireClient().steerTurn(sid, trimmed)
            } catch (t: Throwable) {
                removeOptimisticUserMessage(sid, optimisticId)
                throw t
            }
            accepted = handleSteerOutcome(sid, optimisticId, res)
        }
        return ok && accepted
    }

    suspend fun interruptTurn(): Boolean {
        val sid = currentState.focusedSessionId
        if (sid.isEmpty()) return false
        return guardAction { requireClient().interruptTurn(sid) }
    }

    /** Loads older transcript items before the current window using `beforeSeq` pagination and prepends them. */
    suspend fun loadOlder(limit: Int = 100): Boolean {
        val sid = currentState.focusedSessionId
        val client = activeClient.load()
        if (client == null || !currentState.connected || sid.isEmpty() || !currentState.canLoadOlder) {
            return false
        }
        val knownOldest = currentState.sessionOldestSeqs[sid]
        val cursor = currentState.sessionCursorSeqs[sid]
        val beforeSeq = knownOldest ?: cursor?.takeIf { it > 0L }?.let { it + 1L }
        val fetchLimit = if (knownOldest != null) limit else currentState.items.size + limit
        updateStateImmediate { it.copy(loadingOlderThreads = it.loadingOlderThreads + sid) }
        return try {
            val read = client.readSession(sid, beforeSeq = beforeSeq, limit = fetchLimit)
            if (disposed.load() || currentState.focusedSessionId != sid) return false
            applyLoadedOlderPage(sid, read, knownOldest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (!disposed.load()) recordActionError(describeError(error))
            false
        } finally {
            if (!disposed.load()) {
                updateStateImmediate { it.copy(loadingOlderThreads = it.loadingOlderThreads - sid) }
            }
        }
    }

    fun toggleItemFold(item: ConversationItem) {
        updateStateImmediate { s -> s.copy(folded = s.folded + (item.id to !s.isFolded(item))) }
    }

    /** Disposes the store, failing closed on pending approvals and cancelling background tasks. */
    suspend fun close() {
        if (!disposed.compareAndSet(expectedValue = false, newValue = true)) return
        connectGen.fetchAndAdd(1)
        deltaFlushJob.exchange(null)?.cancel()
        tearDownClient()
        scope.cancel()
    }

    /** Non-suspending teardown trigger suitable for Compose `DisposableEffect` cleanup. */
    fun dispose() {
        if (!disposed.compareAndSet(expectedValue = false, newValue = true)) return
        connectGen.fetchAndAdd(1)
        deltaFlushJob.exchange(null)?.cancel()
        scope.launch {
            tearDownClient()
            scope.cancel()
        }
    }

    // --- Internal Connection & Session Helpers ---

    private suspend fun connectInternal(
        pinnedEndpoint: String?,
        preferredSessionId: String?,
        throwOnError: Boolean,
    ) {
        val generation = connectGen.fetchAndAdd(1) + 1
        connectingClient.load()?.let { scope.launch { runCatching { it.close() } } }
        lifecycleMutex.withLock {
            if (disposed.load() || generation != connectGen.load()) return
            connectOnce(generation, pinnedEndpoint, preferredSessionId, throwOnError)
        }
    }

    private suspend fun connectOnce(
        generation: Int,
        pinnedEndpoint: String?,
        preferredSessionId: String?,
        throwOnError: Boolean,
    ) {
        tearDownClient()
        if (disposed.load() || generation != connectGen.load()) return
        clearGenerationCaches()
        selectionEpochCounter.fetchAndAdd(1)
        setStateImmediate(
            BothyState(
                connectionPhase = ConnectionPhase.CONNECTING,
                connectionGeneration = generation,
                deviceStatus = currentState.deviceStatus,
            ),
        )
        scope.launch { refreshDeviceStatus() }

        var transport: BothyTransport? = null
        var client: BothyClient? = null
        try {
            transport = openTransport()
            if (transport.connectionState.value != ConnectionState.CONNECTED) transport.connect()
            if (isStaleGeneration(generation)) {
                transport.disconnect()
                return
            }
            client = createClient(transport, generation)
            client.onManagedApprovalRequest = { req, responder -> onReverseApproval(generation, req, responder) }
            connectingClient.store(client)
            activeClient.store(client)
            hydrateConnectedState(client, generation, pinnedEndpoint, preferredSessionId)
        } catch (cancelled: CancellationException) {
            closeFailedAttempt(client, transport)
            throw cancelled
        } catch (error: Throwable) {
            closeFailedAttempt(client, transport)
            if (isStaleGeneration(generation)) return
            recordConnectError(generation, error)
            if (throwOnError) throw error
        }
    }

    private suspend fun hydrateConnectedState(
        client: BothyClient,
        generation: Int,
        pinnedEndpoint: String?,
        preferredSessionId: String?,
    ) {
        val handshake = client.startHandshake(deferLiveNotifications = true, pinnedEndpoint = pinnedEndpoint)
        if (isStaleGeneration(generation)) {
            closeSpecificClient(client)
            return
        }
        client.finishHandshake(inFront = inFront.load())
        if (isStaleGeneration(generation)) {
            closeSpecificClient(client)
            return
        }
        val config = client.getConfig()
        boundCanonicalEndpoint.store(handshake.initializeResult.canonicalEndpoint ?: config.canonicalEndpoint)
        val sessionsPage = client.listSessions()
        val focusedRead = loadInitialFocusedSession(client, sessionsPage.items, preferredSessionId)
        val initialOffers = loadCardsSnapshot(client, handshake.initializeResult.features, focusedRead?.summary?.sessionId)
        val (hydrated, resyncSessions, resyncThread) = commitHydratedSnapshot(
            client, generation, handshake.initializeResult, config, sessionsPage, focusedRead, initialOffers,
        )
        if (isStaleGeneration(generation)) {
            closeSpecificClient(client)
            return
        }
        connectingClient.compareAndSet(client, null)
        preferences?.setLastModel(hydrated.config.model)
        preferences?.setLastThreadId(hydrated.focusedSessionId.takeIf { it.isNotEmpty() })
        focusedRead?.let { maybeAutoTitleLoadedSession(client, it.summary.sessionId, it.summary) }
        launchPostConnectRefreshes(hydrated, resyncSessions, resyncThread)
    }

    private suspend fun commitHydratedSnapshot(
        client: BothyClient,
        generation: Int,
        initResult: InitializeResult,
        config: ConfigSnapshotDto,
        sessionsPage: SessionPageDto,
        focusedRead: SessionReadResult?,
        initialOffers: Map<String, Offer>,
    ): Triple<BothyState, Boolean, Boolean> {
        var hydrated = currentState
        var resyncSessions = false
        var resyncThread = false
        client.resumeNotificationsAfterSnapshot { buffered ->
            if (isStaleGeneration(generation)) return@resumeNotificationsAfterSnapshot
            buffered.forEach { cleanupResolvedApprovalHandle(generation, it) }
            val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
            hydrated = updateStateImmediate { prev ->
                buildHydratedState(prev, initResult, generation, config, sessionsPage, focusedRead, initialOffers, buffered, rev)
            }
            resyncSessions = buffered.any { it.method == ServerNotifications.SESSION_LIST_CHANGED.name }
            resyncThread = buffered.any { it.method == ServerNotifications.SESSION_RESYNC_REQUIRED.name }
        }
        return Triple(hydrated, resyncSessions, resyncThread)
    }

    private fun buildHydratedState(
        prev: BothyState,
        initResult: InitializeResult,
        generation: Int,
        config: ConfigSnapshotDto,
        sessionsPage: SessionPageDto,
        focusedRead: SessionReadResult?,
        initialOffers: Map<String, Offer>,
        buffered: List<JsonRpcNotification>,
        transcriptRevision: Long,
    ): BothyState {
        var next = BothyState.fromInitialize(
            result = initResult,
            connectionGeneration = generation,
            config = config,
            sessions = sessionsPage.items,
            focusedRead = focusedRead,
            deviceStatus = prev.deviceStatus,
            sessionsNextCursor = sessionsPage.nextCursor,
        )
        if (initialOffers.isNotEmpty()) next = next.copy(offers = initialOffers)
        if (prev.connectionGeneration == generation) {
            next = next.copy(
                scopedReverseApprovals = prev.scopedReverseApprovals,
                scopedApprovalEvidence = prev.scopedApprovalEvidence,
                scopedDismissedApprovals = prev.scopedDismissedApprovals,
                scopedRespondingApprovals = prev.scopedRespondingApprovals,
                reverseApprovals = projectFlatApprovals(prev.scopedReverseApprovals, next.focusedSessionId),
                approvalEvidence = projectFlatEvidence(prev.scopedApprovalEvidence, next.focusedSessionId),
                dismissedApprovalIds = prev.scopedDismissedApprovals.mapTo(linkedSetOf()) { it.approvalId },
                respondingApprovalIds = prev.scopedRespondingApprovals.mapTo(linkedSetOf()) { it.approvalId },
            )
        }
        buffered.forEach { next = next.applyNotification(it) }
        return next.copy(transcriptRevision = transcriptRevision)
    }

    private suspend fun loadInitialFocusedSession(
        client: BothyClient,
        sessions: List<SessionSummaryDto>,
        preferredSessionId: String?,
    ): SessionReadResult? {
        if (sessions.isEmpty()) return null
        val preferred = preferredSessionId?.takeIf { it.isNotEmpty() } ?: preferences?.lastThreadId
        val target = sessions.firstOrNull { it.sessionId == preferred } ?: sessions.first()
        val read = client.readSession(target.sessionId)
        client.subscribeSession(target.sessionId, afterSeq = read.cursorSeq, focus = true)
        return read
    }

    private suspend fun loadCardsSnapshot(
        client: BothyClient,
        features: Set<String>,
        sessionId: String?,
    ): Map<String, Offer> {
        if (ServerFeatures.CARDS !in features) return emptyMap()
        val result = runCatching { client.readCards(sessionId) }.getOrNull() ?: return emptyMap()
        return mergeCardsResult(emptyMap(), sessionId, result)
    }

    private fun launchPostConnectRefreshes(
        connectedState: BothyState,
        resyncSessions: Boolean = false,
        resyncThread: Boolean = false,
    ) {
        scope.launch { refreshServices() }
        scope.launch { refreshConfiguredProviders() }
        scope.launch { refreshPlugins() }
        scope.launch { refreshAcpAgents() }
        if (ServerFeatures.MEMORY in connectedState.features) {
            scope.launch { refreshMemory() }
        }
        if (supportsDeviceTools(connectedState)) {
            scope.launch { refreshDeviceTools() }
        }
        if (resyncSessions) scope.launch { refreshSessions() }
        if (resyncThread) scope.launch { resyncSession(connectedState.focusedSessionId, resubscribe = true) }
    }

    private suspend fun openTransport(): BothyTransport {
        transportFactory?.let { return it() }
        val prefs = preferences
        if (prefs != null && prefs.transportKind == TransportKind.TCP) {
            return TcpLineTransport(host = prefs.tcpHost, port = prefs.tcpPort)
        }
        throw BothyRpcException(
            code = JsonRpcErrorCodes.CONNECTION_CLOSED,
            message = "No transport factory configured for BothyStore.",
            origin = JsonRpcErrorOrigin.TRANSPORT,
        )
    }

    private fun createClient(transport: BothyTransport, generation: Int): BothyClient = BothyClient(
        transport = transport,
        initPolicy = initPolicy,
        clientInfo = clientInfo,
        externalOnNotification = { notification -> onServerNotification(generation, notification) },
        onClosed = { onClientClosed(generation) },
        onError = { error ->
            if (!isStaleGeneration(generation)) {
                updateStateImmediate { it.copy(lastActionError = describeError(error)) }
            }
        },
        defaultTimeoutMs = requestTimeoutMs,
        dispatcher = storeDispatcher,
    )

    internal suspend fun focusSession(client: BothyClient, sessionId: String) = focusMutex.withLock {
        val generation = connectGen.load()
        val previous = currentState.focusedSessionId
        var resyncSessions = false
        var resyncThread = false
        var loadedSummary: SessionSummaryDto? = null
        client.withBufferedNotifications(
            load = {
                if (previous.isNotEmpty() && previous != sessionId) {
                    runCatching { client.unsubscribeSession(previous) }
                }
                val read = client.readSession(sessionId)
                val offers = loadCardsSnapshot(client, currentState.features, sessionId)
                client.subscribeSession(sessionId, afterSeq = read.cursorSeq, focus = true)
                SessionLoadBundle(read = read, offers = offers)
            },
            installAndReplay = { bundle, buffered ->
                if (isStaleGeneration(generation)) return@withBufferedNotifications
                buffered.forEach { cleanupResolvedApprovalHandle(generation, it) }
                selectionEpochCounter.fetchAndAdd(1)
                val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
                preferences?.setLastThreadId(sessionId)
                installFocusedSessionSnapshot(sessionId, bundle, buffered, rev)
                loadedSummary = bundle.read.summary
                resyncSessions = buffered.any { it.method == ServerNotifications.SESSION_LIST_CHANGED.name }
                resyncThread = buffered.any { it.method == ServerNotifications.SESSION_RESYNC_REQUIRED.name }
            },
        )
        loadedSummary?.let { maybeAutoTitleLoadedSession(client, sessionId, it) }
        if (resyncSessions) scope.launch { refreshSessions() }
        if (resyncThread) scope.launch { resyncSession(sessionId, resubscribe = true) }
    }

    private fun installFocusedSessionSnapshot(
        sessionId: String,
        bundle: SessionLoadBundle,
        buffered: List<JsonRpcNotification>,
        transcriptRevision: Long,
    ) {
        val oldestSeq = minItemSeq(bundle.read.items)
        val rawItems = bundle.read.items.map { it.toConversationItem() }
        updateStateImmediate { s ->
            val running = bundle.read.activeTurnId != null || sessionId in s.runningThreads
            val mappedItems = settleStaleRunningToolItems(rawItems, activeTurnId = bundle.read.activeTurnId)
            val nextOldest = if (oldestSeq != null) s.sessionOldestSeqs + (sessionId to oldestSeq) else s.sessionOldestSeqs - sessionId
            val scopedSwarm = s.swarmStatus?.takeIf { it.sessionId == sessionId }
            var next = s.copy(
                focusedSessionId = sessionId,
                items = mappedItems,
                todos = resolveLiveTodos(mappedItems, scopedSwarm, sessionId),
                tokenUsage = TokenUsageState(),
                contextUsage = ContextUsage(windowTokens = s.contextUsage.windowTokens),
                sessionCursorSeqs = s.sessionCursorSeqs + (sessionId to bundle.read.cursorSeq),
                sessionOldestSeqs = nextOldest,
                threadHasOlder = s.threadHasOlder + (sessionId to bundle.read.hasMore),
                offers = if (bundle.offers.isNotEmpty()) s.offers + bundle.offers else s.offers,
                folded = emptyMap(),
                reverseApprovals = projectFlatApprovals(s.scopedReverseApprovals, sessionId),
                approvalEvidence = projectFlatEvidence(s.scopedApprovalEvidence, sessionId),
                isRunning = running,
                activity = if (running) RunActivity.THINKING else RunActivity.IDLE,
                transcriptRevision = transcriptRevision,
            )
            buffered.forEach { next = next.applyNotification(it) }
            next
        }
    }

    private suspend fun resyncSession(targetSessionId: String?, resubscribe: Boolean) {
        val sid = targetSessionId?.takeIf { it.isNotEmpty() } ?: currentState.focusedSessionId
        val client = activeClient.load()
        val generation = connectGen.load()
        if (sid.isEmpty() || client == null || !currentState.connected) return
        focusMutex.withLock {
            if (isStaleGeneration(generation)) return
            var loadedSummary: SessionSummaryDto? = null
            client.withBufferedNotifications(
                load = {
                    val read = client.readSession(sid)
                    val offers = loadCardsSnapshot(client, currentState.features, sid)
                    if (resubscribe) {
                        client.subscribeSession(sid, afterSeq = read.cursorSeq, focus = (sid == currentState.focusedSessionId))
                    }
                    SessionLoadBundle(read = read, offers = offers)
                },
                installAndReplay = { bundle, buffered ->
                    if (isStaleGeneration(generation)) return@withBufferedNotifications
                    buffered.forEach { cleanupResolvedApprovalHandle(generation, it) }
                    applyResyncedSnapshot(sid, bundle, buffered)
                    loadedSummary = bundle.read.summary
                },
            )
            loadedSummary?.let { maybeAutoTitleLoadedSession(client, sid, it) }
        }
    }

    private fun applyResyncedSnapshot(
        sid: String,
        bundle: SessionLoadBundle,
        buffered: List<JsonRpcNotification>,
    ) {
        val oldestSeq = minItemSeq(bundle.read.items)
        val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
        updateStateImmediate { s ->
            var next = s.copy(
                sessionCursorSeqs = s.sessionCursorSeqs + (sid to bundle.read.cursorSeq),
                offers = if (bundle.offers.isNotEmpty()) s.offers + bundle.offers else s.offers,
            )
            if (s.focusedSessionId == sid) {
                val mappedItems = settleStaleRunningToolItems(bundle.read.items.map { it.toConversationItem() }, bundle.read.activeTurnId)
                val nextOldest = if (oldestSeq != null) s.sessionOldestSeqs + (sid to oldestSeq) else s.sessionOldestSeqs - sid
                next = next.copy(
                    items = mappedItems,
                    todos = resolveLiveTodos(mappedItems, s.swarmStatus, sid),
                    sessionOldestSeqs = nextOldest,
                    threadHasOlder = s.threadHasOlder + (sid to bundle.read.hasMore),
                    transcriptRevision = rev,
                )
            }
            buffered.forEach { next = next.applyNotification(it) }
            next
        }
    }

    private fun applyLoadedOlderPage(
        sid: String,
        read: SessionReadResult,
        previousOldest: Long?,
    ): Boolean {
        val incoming = settleStaleRunningToolItems(read.items.map { it.toConversationItem() }, activeTurnId = null)
        val pageOldest = minItemSeq(read.items)
            ?: read.cursorSeq.takeIf { it > 0L && (previousOldest == null || it < previousOldest) }
        var addedCount = 0
        val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
        updateStateImmediate { s ->
            if (s.focusedSessionId != sid) return@updateStateImmediate s
            val merged = prependUniqueItems(older = incoming, existing = s.items)
            addedCount = merged.size - s.items.size
            val nextOldest = if (pageOldest != null) s.sessionOldestSeqs + (sid to pageOldest) else s.sessionOldestSeqs
            s.copy(
                items = merged,
                sessionOldestSeqs = nextOldest,
                threadHasOlder = s.threadHasOlder + (sid to read.hasMore),
                transcriptRevision = rev,
            )
        }
        return addedCount > 0
    }

    private fun clearFocusedSelection() {
        selectionEpochCounter.fetchAndAdd(1)
        updateStateImmediate { s ->
            s.copy(
                focusedSessionId = "",
                items = emptyList(),
                todos = emptyList(),
                isRunning = false,
                activity = RunActivity.IDLE,
            )
        }
    }

    private fun onServerNotification(generation: Int, notification: JsonRpcNotification) {
        if (isStaleGeneration(generation)) return
        cleanupResolvedApprovalHandle(generation, notification)
        if (notification.method == ServerNotifications.SESSION_LIST_CHANGED.name) {
            scope.launch { refreshSessions() }
            return
        }
        if (notification.method == ServerNotifications.SESSION_RESYNC_REQUIRED.name) {
            val targetSid = sessionIdOfNotification(notification)
            scope.launch { runCatching { resyncSession(targetSid, resubscribe = true) } }
            return
        }
        val isDelta = notification.method == ServerNotifications.ITEM_DELTA.name
        val updated = updateState(immediate = !isDelta) { s ->
            val next = s.applyNotification(notification)
            if (sessionIdOfNotification(notification) == next.focusedSessionId) {
                next.copy(transcriptRevision = transcriptRevCounter.fetchAndAdd(1L) + 1L)
            } else {
                next
            }
        }
        if (notification.method == ServerNotifications.CONFIG_CHANGED.name) {
            maybeScheduleEndpointRebind(updated.config)
        }
    }

    private fun maybeScheduleEndpointRebind(config: ConfigSnapshotDto) {
        val nextEndpoint = config.canonicalEndpoint?.takeIf { it.isNotBlank() } ?: return
        val bound = boundCanonicalEndpoint.load()
        if (nextEndpoint != bound) {
            scope.launch { runCatching { reconnectForEndpointChange(nextEndpoint) } }
        }
    }

    private fun cleanupResolvedApprovalHandle(generation: Int, notification: JsonRpcNotification) {
        if (notification.method != ServerNotifications.APPROVAL_RESOLVED.name) return
        val params = notification.params as? JsonObject ?: return
        val approvalId = params.stringOrEmpty("approvalId")
        val sessionId = params.stringOrEmpty("sessionId")
        if (approvalId.isNotEmpty()) {
            approvalHandles.remove(ApprovalHandleKey(generation, sessionId, approvalId))
        }
    }

    private fun onClientClosed(generation: Int) {
        if (isStaleGeneration(generation)) return
        activeClient.store(null)
        connectingClient.store(null)
        boundCanonicalEndpoint.store(null)
        scope.launch {
            cancelPendingApprovalsWithoutApproving()
            cacheMutex.withLock {
                pageCache.clear()
                pictureCache.clear()
            }
        }
        if (currentState.connectionPhase != ConnectionPhase.ERROR) {
            updateStateImmediate { s ->
                s.copy(
                    connectionPhase = ConnectionPhase.DISCONNECTED,
                    loadingOlderThreads = emptySet(),
                    reverseApprovals = emptyMap(),
                    dismissedApprovalIds = emptySet(),
                    respondingApprovalIds = emptySet(),
                    scopedReverseApprovals = emptyMap(),
                    scopedDismissedApprovals = emptySet(),
                    scopedRespondingApprovals = emptySet(),
                    pendingInteractions = emptyList(),
                )
            }
        }
    }

    private fun recordConnectError(generation: Int, error: Throwable) {
        updateStateImmediate { s ->
            s.copy(
                connectionPhase = ConnectionPhase.ERROR,
                connectionGeneration = generation,
                connectionError = describeError(error),
            )
        }
    }

    internal suspend fun clearGenerationCaches() {
        dataEpochCounter.fetchAndAdd(1)
        cacheMutex.withLock {
            pageCache.clear()
            pictureCache.clear()
        }
        updateStateImmediate { it.copy(services = emptyList(), mcpStatus = McpStatusView(), usageData = null) }
    }

    private suspend fun tearDownClient() {
        cancelPendingApprovalsWithoutApproving()
        val old = activeClient.exchange(null)
        val oldConnecting = connectingClient.exchange(null)
        old?.let { runCatching { it.close() } }
        if (oldConnecting != null && oldConnecting !== old) {
            runCatching { oldConnecting.close() }
        }
    }

    private suspend fun closeFailedAttempt(client: BothyClient?, transport: BothyTransport?) {
        if (client != null) {
            closeSpecificClient(client)
        } else if (transport != null) {
            runCatching { transport.disconnect() }
        }
    }

    private suspend fun closeSpecificClient(client: BothyClient) {
        connectingClient.compareAndSet(client, null)
        activeClient.compareAndSet(client, null)
        runCatching { client.close() }
    }

    internal fun requireClient(): BothyClient {
        val client = activeClient.load()
        if (client == null || !currentState.connected) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.CONNECTION_CLOSED,
                message = "Not connected to Bothy server.",
                origin = JsonRpcErrorOrigin.TRANSPORT,
            )
        }
        return client
    }

    internal fun isStaleGeneration(generation: Int): Boolean =
        disposed.load() || generation != connectGen.load()

    internal suspend fun recordActionError(message: String) {
        val sink = coroutineContext[ScopedActionErrorSink]
        if (sink != null) {
            sink.lastError = message
            return
        }
        updateStateImmediate { it.copy(lastActionError = message) }
    }

    internal suspend fun guardAction(action: suspend () -> Unit): Boolean = try {
        action()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        if (!disposed.load()) recordActionError(describeError(error))
        false
    }

    internal fun describeError(error: Throwable): String = when (error) {
        is BothyRpcException -> error.message
        is DeviceBridgeException -> error.message
        else -> error.message?.takeIf { it.isNotBlank() } ?: error.toString()
    }

    internal fun setStateImmediate(next: BothyState) {
        latestState.store(next)
        flushStateNow(next)
    }

    internal fun updateStateImmediate(transform: (BothyState) -> BothyState): BothyState =
        updateState(immediate = true, transform = transform)

    internal fun updateState(immediate: Boolean, transform: (BothyState) -> BothyState): BothyState {
        while (true) {
            val prev = latestState.load()
            val next = transform(prev)
            if (latestState.compareAndSet(prev, next)) {
                if (immediate || deltaFlushIntervalMs <= 0L) {
                    flushStateNow(next)
                } else {
                    scheduleCoalescedFlush()
                }
                return next
            }
        }
    }

    private fun flushStateNow(snapshot: BothyState) {
        deltaFlushJob.exchange(null)?.cancel()
        deltaFlushScheduled.store(false)
        if (!disposed.load()) stateFlow.value = snapshot
    }

    private fun scheduleCoalescedFlush() {
        if (disposed.load()) return
        if (!deltaFlushScheduled.compareAndSet(expectedValue = false, newValue = true)) return
        val job = scope.launch {
            delay(deltaFlushIntervalMs)
            deltaFlushScheduled.store(false)
            if (!disposed.load()) stateFlow.value = latestState.load()
        }
        deltaFlushJob.exchange(job)?.cancel()
    }

    internal fun <V> putLru(cache: LinkedHashMap<String, V>, key: String, value: V) {
        cache.remove(key)
        cache[key] = value
        while (cache.size > MAX_CACHE_ENTRIES) {
            val oldest = cache.entries.firstOrNull()?.key ?: break
            cache.remove(oldest)
        }
    }

    companion object {
        const val DEFAULT_DELTA_FLUSH_MS: Long = 32L
        const val DEFAULT_SCENE: String = "mobile"
        const val MAX_CACHE_ENTRIES: Int = 16
        const val CLEAR_DATA_FAILED_ERROR: String = "Failed to clear local data."
        const val CLEAR_MEMORY_FAILED_ERROR: String = "Failed to clear memories."
        const val OPEN_ACCESSIBILITY_SETTINGS_FAILED_ERROR: String = "Unable to open Accessibility settings."
        const val OPEN_NOTIFICATION_LISTENER_SETTINGS_FAILED_ERROR: String =
            "Unable to open Notification Access settings."
        const val REQUEST_PERMISSION_FAILED_ERROR: String = "Unable to request system permission."
        const val MODEL_SETTINGS_UNSUPPORTED_ERROR: String =
            "Per-model settings are not supported by this server."
        const val SAVE_PROVIDER_MODELS_UNSUPPORTED_ERROR: String =
            "Saving custom model lists is not supported by this server."
    }
}
