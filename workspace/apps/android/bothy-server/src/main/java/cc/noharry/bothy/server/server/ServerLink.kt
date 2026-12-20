@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.server

import android.util.Log
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.CurrentRequest
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.OverlayCommand
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.PresentStartParams
import cc.noharry.agent.appserver.protocol.PresentWakeParams
import cc.noharry.agent.appserver.protocol.PresentationRequests
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SteerOutcome
import cc.noharry.agent.appserver.protocol.TurnCompletedNotification
import cc.noharry.agent.appserver.protocol.TurnFailedNotification
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartedNotification
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.protocol.BothyState
import cc.noharry.bothy.protocol.BothyStateRequests
import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.TranscriptRole
import cc.noharry.bothy.protocol.USER_TURN_LABEL
import cc.noharry.bothy.protocol.stableItemId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Turn and session control facade backed by an in-process Protocol v3 [AppClient]. */
internal interface BothyTurns {
    val running: Boolean
    val state: StateFlow<BothyState>
    fun start(text: String, spoken: Boolean = false, modelText: String? = null, live: Boolean = false, stream: Boolean? = null)
    fun replace(text: String, live: Boolean = false, stream: Boolean? = null)
    fun stop()
    fun watch(listener: (BothyState) -> Unit): () -> Unit
    fun newConversation()
    fun newConversationIfQuiet(): Boolean
    suspend fun recentExchanges(limit: Int = 4): List<Pair<String, String>>
    fun record(words: String, reply: String, label: String, speak: Boolean = false, forModel: String? = null)
    fun recordIn(threadId: String, words: String, reply: String, label: String)
    fun checkHostedSearch(text: String, stream: Boolean = true)
    fun note(text: String)
    fun heard(text: String, forRun: String, modelText: String? = null, onNewTurn: () -> Unit = {})
}

/** Speech control facade wired to [cc.noharry.bothy.server.voice.BothyVoice] / [cc.noharry.bothy.server.voice.tts.TtsActivity]. */
internal interface BothySpeech {
    val speaking: Boolean
    fun announceFirst(text: String): Boolean
    fun preview(text: String, done: (Boolean) -> Unit)
    fun silence()
    fun heard(text: String, forRun: String = text, modelText: String? = null, onNewTurn: () -> Unit = {}) {
        ServerLink.turns.heard(text, forRun, modelText, onNewTurn)
    }
}

/** Presentation control facade sending reverse RPCs over [BothyConnectionHub]. */
internal interface BothyAssistant {
    val ready: Boolean
    val inFront: Boolean
    fun ensureRunning(done: (String?) -> Unit = {})
    fun start(open: Boolean = false, done: (String?) -> Unit = {})
    suspend fun card(command: OverlayCommand): String?
    fun wake(origin: String, taken: (Boolean) -> Unit = {})
    suspend fun <P, R> ask(method: RequestMethod<P, R>, params: P): R?
    fun <P> tell(method: NotificationMethod<P>, params: P)
}

/**
 * In-process server link backed cleanly by KMP 1.0 Protocol v3 [AppClient] + [BothyConnectionHub].
 */
internal object ServerLink {
    private val errors = CoroutineExceptionHandler { _, error ->
        Log.w(TAG, "server link task failed: ${error.javaClass.simpleName}")
    }
    val main: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + errors) }
    private val io: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + errors)

    @Volatile
    private var internalClient: AppClient? = null
    @Volatile
    private var eventJob: Job? = null
    @Volatile
    private var clientReady: CompletableDeferred<Unit> = CompletableDeferred<Unit>().apply { complete(Unit) }
    @Volatile
    private var speechPort: BothySpeech = NoSpeech

    private val stateLock = Any()
    private val pendingStartTexts = ConcurrentHashMap<String, String>()
    private val completedTurnIds = ArrayDeque<String>()
    private val mutableState = MutableStateFlow(BothyState(connected = false))
    private val watchers = CopyOnWriteArrayList<(BothyState) -> Unit>()

    val turns: BothyTurns = LiveTurns
    val speech: BothySpeech get() = speechPort
    val assistant: BothyAssistant = LiveAssistant

    fun attachClient(client: AppClient) {
        detachClient()
        val ready = CompletableDeferred<Unit>()
        clientReady = ready
        internalClient = client
        eventJob = io.launch { runClientLoop(client, ready) }
    }

    fun attachSpeech(port: BothySpeech) {
        speechPort = port
    }

    fun detachSpeech() {
        speechPort = NoSpeech
    }

    fun detachClient() {
        eventJob?.cancel()
        eventJob = null
        clientReady.complete(Unit)
        internalClient?.close()
        internalClient = null
        pendingStartTexts.clear()
        synchronized(stateLock) {
            completedTurnIds.clear()
            mutableState.value = BothyState(connected = false)
        }
    }

    fun currentThread(): String? = mutableState.value.activeSessionId.takeIf { it.isNotBlank() }

    fun recordUsage(purpose: String, model: String, usage: ModelUsage, threadId: String? = currentThread()) {
        runCatching { Log.d(TAG, "usage[$purpose] model=$model in=${usage.inputTokens} out=${usage.outputTokens} session=$threadId") }
    }

    suspend fun <P, R> request(method: RequestMethod<P, R>, params: P): R =
        requireClient().request(method, params)

    suspend fun pluginRunning(id: String): Boolean {
        val c = internalClient ?: return true
        return runCatching { c.request(PluginRequests.LIST, Empty).plugins.any { it.id == id && it.running } }.getOrDefault(true)
    }

    internal suspend fun connectModel(params: ConfigConnectParams) {
        internalClient?.connectModel(params)
    }

    internal suspend fun setModel(params: ConfigSetModelParams) {
        internalClient?.setModel(params)
    }

    internal suspend fun setConfigOption(params: ConfigSetOptionParams) {
        internalClient?.setConfigOption(params)
    }

    internal suspend fun setApprovalMode(mode: ApprovalMode) {
        internalClient?.setConfigOption(ConfigSetOptionParams("approvalMode", JsonPrimitive(mode.name)))
    }

    internal suspend fun fetchModels(providerId: String?, baseUrl: String?): List<String> =
        internalClient?.fetchModels(ConfigFetchModelsParams(providerId, baseUrl))?.models.orEmpty()

    internal suspend fun clearAllSessions() {
        val c = internalClient ?: return
        val sessions = runCatching { c.listSessions().items }.getOrDefault(emptyList())
        sessions.forEach { s -> runCatching { c.deleteSession(s.sessionId) } }
    }

    private suspend fun runClientLoop(client: AppClient, ready: CompletableDeferred<Unit>) {
        try {
            val init = runCatching { client.initialize(InitializeParams("bothy-server-link", "1.0.0")) }.getOrNull() ?: return
            val cfg = runCatching { client.getConfig() }.getOrNull()
            val sessions = runCatching { client.listSessions().items }.getOrDefault(emptyList())
            val first = sessions.firstOrNull()
            val read = first?.let { runCatching { client.readSession(SessionReadParams(it.sessionId)) }.getOrNull() }
            val domain = runCatching { client.request(BothyStateRequests.READ, Empty) }.getOrNull()
            updateState { BothyState.fromInitialize(init, cfg, sessions, read, domain) }
            coroutineScope {
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    client.notifications.collect { notif -> applyServerNotification(notif) }
                }
                if (first != null) runCatching { client.subscribe(first.sessionId, afterSeq = read?.cursorSeq, focus = true) }
                ready.complete(Unit)
                collector.join()
            }
        } finally {
            ready.complete(Unit)
        }
    }

    private fun applyServerNotification(notif: JsonRpcNotification) {
        updateState { current ->
            val next = current.after(notif)
            when (notif.method) {
                ServerNotifications.TURN_STARTED.name -> enrichTurnStarted(next, notif)
                ServerNotifications.TURN_COMPLETED.name -> enrichTurnCompleted(next, notif)
                ServerNotifications.TURN_FAILED.name -> enrichTurnFailed(next, notif)
                else -> next
            }
        }
    }

    private fun enrichTurnStarted(state: BothyState, notif: JsonRpcNotification): BothyState {
        val payload = decodeNotification(TurnStartedNotification.serializer(), notif) ?: return state
        if (!matchesActiveSession(state, payload.sessionId)) return state
        val prompt = pendingStartTexts.remove(payload.sessionId)
            ?: state.currentRequest?.takeIf { it.requestId == payload.turnId }?.text.orEmpty()
        return withTurnStart(state, payload.turnId, prompt)
    }

    private fun enrichTurnCompleted(state: BothyState, notif: JsonRpcNotification): BothyState {
        val payload = decodeNotification(TurnCompletedNotification.serializer(), notif) ?: return state
        markTurnCompletedLocked(payload.turnId)
        if (!matchesActiveSession(state, payload.sessionId)) return state
        val req = state.currentRequest?.takeIf { it.requestId == payload.turnId } ?: CurrentRequest(payload.turnId, "")
        val items = ensureAssistantMessage(state.items, payload.turnId, payload.finalResponse)
        return state.copy(currentRequest = req, items = items)
    }

    private fun enrichTurnFailed(state: BothyState, notif: JsonRpcNotification): BothyState {
        val payload = decodeNotification(TurnFailedNotification.serializer(), notif) ?: return state
        markTurnCompletedLocked(payload.turnId)
        if (!matchesActiveSession(state, payload.sessionId)) return state
        val req = state.currentRequest?.takeIf { it.requestId == payload.turnId } ?: CurrentRequest(payload.turnId, "")
        return state.copy(currentRequest = req)
    }

    private fun recordStartedTurn(sessionId: String, turnId: String, prompt: String) {
        pendingStartTexts.remove(sessionId, prompt)
        updateState { current ->
            if (!matchesActiveSession(current, sessionId)) return@updateState current
            val withHeader = withTurnStart(current, turnId, prompt)
            if (turnId in completedTurnIds) withHeader.copy(currentRequest = current.currentRequest)
            else withHeader.copy(isRunning = true, lastRun = null)
        }
    }

    private fun withTurnStart(state: BothyState, turnId: String, prompt: String): BothyState {
        val hasHeader = state.items.any { it is ConversationItem.TurnHeader && it.turnId == turnId }
        val nextItems = if (hasHeader || prompt.isBlank()) {
            state.items
        } else {
            state.items + ConversationItem.TurnHeader(
                id = stableItemId("user-$turnId"),
                label = USER_TURN_LABEL,
                preview = prompt.lineSequence().firstOrNull().orEmpty(),
                fullText = prompt,
                rawItemId = "user-$turnId",
                turnId = turnId,
            )
        }
        return state.copy(currentRequest = CurrentRequest(turnId, prompt), items = nextItems)
    }

    private fun ensureAssistantMessage(
        items: List<ConversationItem>,
        turnId: String,
        finalResponse: String,
    ): List<ConversationItem> {
        if (finalResponse.isBlank()) return items
        val hasReply = items.any {
            it is ConversationItem.MessageItem && it.role == TranscriptRole.ASSISTANT && it.turnId == turnId && it.content.isNotBlank()
        }
        if (hasReply) return items
        return items + ConversationItem.MessageItem(
            id = stableItemId("assistant-$turnId"),
            role = TranscriptRole.ASSISTANT,
            content = finalResponse,
            final = true,
            rawItemId = "assistant-$turnId",
            turnId = turnId,
        )
    }

    private fun markTurnCompletedLocked(turnId: String) {
        completedTurnIds.addLast(turnId)
        if (completedTurnIds.size > MAX_TRACKED_TURNS) completedTurnIds.removeFirst()
    }

    private fun matchesActiveSession(state: BothyState, sessionId: String): Boolean =
        state.activeSessionId.isEmpty() || state.activeSessionId == sessionId

    private fun <T> decodeNotification(serializer: KSerializer<T>, notif: JsonRpcNotification): T? =
        runCatching { ProtocolJson.decodeFromJsonElement(serializer, notif.params ?: JsonNull) }.getOrNull()

    private fun updateState(transform: (BothyState) -> BothyState): BothyState {
        val next = synchronized(stateLock) {
            transform(mutableState.value).also { mutableState.value = it }
        }
        watchers.forEach { listener -> runCatching { listener(next) } }
        return next
    }

    private suspend fun readyClient(): AppClient? {
        clientReady.await()
        return internalClient
    }

    private fun requireClient(): AppClient = checkNotNull(internalClient) { "Bothy server has not started" }

    private object LiveTurns : BothyTurns {
        override val running: Boolean get() = mutableState.value.isRunning
        override val state: StateFlow<BothyState> get() = mutableState.asStateFlow()

        override fun start(text: String, spoken: Boolean, modelText: String?, live: Boolean, stream: Boolean?) {
            io.launch {
                val c = readyClient() ?: return@launch
                startTurnNow(c, text, modelText)
            }
        }

        override fun replace(text: String, live: Boolean, stream: Boolean?) {
            io.launch {
                val c = readyClient() ?: return@launch
                val sid = ensureSession(c)
                runCatching { c.interruptTurn(sid) }
                startTurnNow(c, text, modelText = null)
            }
        }

        override fun stop() {
            io.launch {
                val c = readyClient() ?: return@launch
                val sid = mutableState.value.activeSessionId.takeIf { it.isNotBlank() } ?: return@launch
                runCatching { c.interruptTurn(sid) }
            }
        }

        override fun watch(listener: (BothyState) -> Unit): () -> Unit {
            watchers += listener
            listener(mutableState.value)
            return { watchers.remove(listener) }
        }

        override fun newConversation() {
            io.launch {
                val c = readyClient() ?: return@launch
                val created = c.createSession(SessionCreateParams(scene = BOTHY_SCENE))
                c.subscribe(created.sessionId, focus = true)
                updateState {
                    it.copy(
                        activeSessionId = created.sessionId,
                        items = emptyList(),
                        isRunning = false,
                        currentRequest = null,
                        lastRun = null,
                    )
                }
            }
        }

        override fun newConversationIfQuiet(): Boolean {
            if (running) return false
            newConversation()
            return true
        }

        override suspend fun recentExchanges(limit: Int): List<Pair<String, String>> = emptyList()

        override fun record(words: String, reply: String, label: String, speak: Boolean, forModel: String?) = Unit

        override fun recordIn(threadId: String, words: String, reply: String, label: String) = Unit

        override fun checkHostedSearch(text: String, stream: Boolean) = start(text, stream = stream)

        override fun note(text: String) {
            Log.i(TAG, "note: $text")
        }

        override fun heard(text: String, forRun: String, modelText: String?, onNewTurn: () -> Unit) {
            io.launch {
                val c = readyClient() ?: return@launch
                val sid = mutableState.value.activeSessionId.takeIf { it.isNotBlank() }
                if (running && sid != null) {
                    val steer = runCatching {
                        c.steerTurn(TurnSteerParams(sessionId = sid, text = modelText ?: text, shown = text))
                    }.getOrNull()
                    if (steer?.outcome == SteerOutcome.ACCEPTED) return@launch
                }
                onNewTurn()
                startTurnNow(c, text, modelText)
            }
        }

        private suspend fun startTurnNow(client: AppClient, text: String, modelText: String?) {
            val sid = ensureSession(client)
            pendingStartTexts[sid] = text
            val started = runCatching {
                client.startTurn(TurnStartParams(sessionId = sid, inputText = modelText ?: text))
            }.onFailure { err ->
                pendingStartTexts.remove(sid, text)
                Log.w(TAG, "startTurn failed: ${err.javaClass.simpleName}")
            }.getOrNull() ?: return
            recordStartedTurn(started.sessionId, started.turnId, text)
        }

        private suspend fun ensureSession(client: AppClient): String {
            val current = mutableState.value.activeSessionId
            if (current.isNotBlank()) return current
            val created = client.createSession(SessionCreateParams(scene = BOTHY_SCENE))
            client.subscribe(created.sessionId, focus = true)
            updateState { it.copy(activeSessionId = created.sessionId) }
            return created.sessionId
        }
    }

    private object LiveAssistant : BothyAssistant {
        override val ready: Boolean get() = BothyConnectionHub.presenterReady
        override val inFront: Boolean get() = BothyConnectionHub.appInFront

        override fun ensureRunning(done: (String?) -> Unit) {
            io.launch {
                val res = BothyConnectionHub.askPresenter(PresentationRequests.ENSURE_RUNNING, Empty)
                done(res?.refusal)
            }
        }

        override fun start(open: Boolean, done: (String?) -> Unit) {
            io.launch {
                val res = BothyConnectionHub.askPresenter(PresentationRequests.START, PresentStartParams(open))
                done(res?.refusal)
            }
        }

        override suspend fun card(command: OverlayCommand): String? = sendOverlayCardCommand(command)

        override fun wake(origin: String, taken: (Boolean) -> Unit) {
            io.launch {
                val res = BothyConnectionHub.askPresenter(PresentationRequests.WAKE, PresentWakeParams(origin))
                taken(res?.taken == true)
            }
        }

        override suspend fun <P, R> ask(method: RequestMethod<P, R>, params: P): R? =
            BothyConnectionHub.askPresenter(method, params)

        override fun <P> tell(method: NotificationMethod<P>, params: P) =
            BothyConnectionHub.broadcast(method, params)
    }

    private object NoSpeech : BothySpeech {
        override val speaking: Boolean get() = false
        override fun announceFirst(text: String): Boolean = false
        override fun preview(text: String, done: (Boolean) -> Unit) = done(false)
        override fun silence() = Unit
    }

    private const val TAG = "BothyServerLink"
    private const val MAX_TRACKED_TURNS = 32
}

internal fun debugLiveBackend(backend: String?): Boolean = backend?.lowercase() in LIVE_BACKEND_NAMES

internal fun debugStream(stream: String?): Boolean? = when (stream?.lowercase()) {
    "1", "true" -> true
    "0", "false" -> false
    else -> null
}

internal fun debugSwitch(value: String?): Boolean? = when (value?.trim()?.lowercase()) {
    "1", "true", "on", "yes" -> true
    "0", "false", "off", "no" -> false
    else -> null
}

internal const val DEBUG_BACKEND_LIVE = "live"
private val LIVE_BACKEND_NAMES = setOf(DEBUG_BACKEND_LIVE, "catalog")
