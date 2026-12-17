package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsResult
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionExportMetricsResult
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionResyncRequiredNotification
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.bothy.desktop.protocol.CheckpointListResult
import cc.noharry.bothy.desktop.protocol.TurnUndoResult
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import cc.noharry.bothy.desktop.protocol.listCheckpoints
import cc.noharry.bothy.desktop.protocol.undoTurn
import cc.noharry.bothy.desktop.protocol.workspaceStatus
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/**
 * Client-local canonical session facade over [AppClient]. Owns explicit `focusedSessionId`,
 * tracks `lastCursorSeq`, handles `session/resyncRequired` by re-reading from client's `lastCursorSeq`,
 * and bridges canonical `item/...`, `turn/...`, `usage/updated`, and desktop extension RPCs.
 */
class TuiClientSession(
    initialClient: AppClient,
    val redactor: TuiRedactor = TuiRedactor(),
    private val preInitialized: InitializeResult? = null,
    private val reconnectClient: (suspend () -> AppClient)? = null,
    private val defaultMaxRounds: Int? = null,
    private val defaultDeadlineMillis: Long? = null,
    private val defaultMaxToolCallsPerTurn: Int? = null,
    private val defaultReasoningEffort: String? = null,
) {
    var client: AppClient = initialClient; private set
    var focusedSessionId: String = ""; private set
    var lastCursorSeq: Long = 0L; private set
    var lastInit: InitializeResult? = preInitialized; private set
    var lastConfig: ConfigSnapshotDto? = null; private set
    var lastWorkspace: WorkspaceStatusResult? = null; private set

    private var lastInteractive: Boolean = true
    private var lastMaxApprovalMode: ApprovalMode = ApprovalMode.APPROVE_ALL
    private var lastClientName: String = "bothy-tui"
    private var lastClientVersion: String = "0.1.0"
    private var resyncWatcher: Job? = null
    private var resyncScope: CoroutineScope? = null
    private var resyncHandler: ((SessionReadResult, String) -> Unit)? = null
    private val resyncMutex = Mutex()
    private val activeTurnRef = AtomicReference<Pair<TurnCollectState, TuiTurnListener>?>(null)
    private val pendingUndoPaths = ConcurrentHashMap<Pair<String, String>, List<String>>()

    suspend fun initialize(
        clientName: String = "bothy-tui",
        clientVersion: String = "0.1.0",
        interactive: Boolean = true,
        maxApprovalMode: ApprovalMode = ApprovalMode.APPROVE_ALL,
    ): TuiHostSnapshot {
        lastClientName = clientName
        lastClientVersion = clientVersion
        lastInteractive = interactive
        lastMaxApprovalMode = maxApprovalMode
        val init = preInitialized ?: client.initialize(
            InitializeParams(
                clientName = clientName,
                clientVersion = clientVersion,
                ceiling = ConnectionCeilingDto(interactive = interactive, maxApprovalMode = maxApprovalMode),
            ),
        )
        lastInit = init
        val cfg = client.getConfig().also { lastConfig = it }
        val ws = runCatching { client.workspaceStatus() }.getOrNull()?.also { lastWorkspace = it }
        return TuiHostSnapshot(init, cfg, ws)
    }

    fun startResyncWatcher(scope: CoroutineScope, onResynced: (SessionReadResult, String) -> Unit) {
        resyncScope = scope
        resyncHandler = onResynced
        resyncWatcher?.cancel()
        resyncWatcher = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.SESSION_RESYNC_REQUIRED).collect { notice ->
                handleResyncNotification(notice)
            }
        }
    }

    fun stopResyncWatcher() {
        resyncWatcher?.cancel()
        resyncWatcher = null
    }

    suspend fun createAndFocusSession(title: String? = null, approvalMode: ApprovalMode? = null): SessionSummaryDto {
        val prev = focusedSessionId
        if (prev.isNotBlank()) runCatching { client.unsubscribe(prev) }
        val summary = client.createSession(SessionCreateParams(title = title, approvalMode = approvalMode))
        val sub = client.subscribe(summary.sessionId, focus = true)
        focusedSessionId = summary.sessionId
        lastCursorSeq = sub.cursorSeq
        return summary
    }

    suspend fun openAndFocusSession(sessionId: String): Pair<SessionSummaryDto, SessionReadResult> {
        val prev = focusedSessionId
        if (prev.isNotBlank() && prev != sessionId) runCatching { client.unsubscribe(prev) }
        val summary = client.openSession(SessionOpenParams(sessionId = sessionId))
        val read = client.readSession(SessionReadParams(sessionId = summary.sessionId, limit = 200))
        val sub = client.subscribe(summary.sessionId, afterSeq = read.cursorSeq, focus = true)
        focusedSessionId = summary.sessionId
        lastCursorSeq = maxOf(read.cursorSeq, sub.cursorSeq)
        return summary to read
    }

    suspend fun listSessions(cursor: String? = null, limit: Int = 50): SessionPageDto =
        client.listSessions(SessionListParams(cursor = cursor, limit = limit))

    suspend fun readSessionAfter(sessionId: String = focusedSessionId, afterSeq: Long = lastCursorSeq): SessionReadResult {
        val res = client.readSession(SessionReadParams(sessionId = sessionId, afterSeq = afterSeq, limit = 200))
        if (sessionId == focusedSessionId && res.cursorSeq > lastCursorSeq) lastCursorSeq = res.cursorSeq
        return res
    }

    suspend fun exportMetrics(sessionId: String = focusedSessionId): SessionExportMetricsResult =
        client.exportMetrics(sessionId)

    suspend fun undoTurn(
        turnId: String? = null,
        confirmationToken: String? = null,
        confirmedPaths: List<String> = emptyList(),
    ): TurnUndoResult {
        val resolvedPaths = resolveConfirmedUndoPaths(turnId, confirmationToken, confirmedPaths)
        val res = client.undoTurn(
            sessionId = focusedSessionId,
            turnId = turnId,
            confirmationToken = confirmationToken,
            confirmedPaths = resolvedPaths,
        )
        recordUndoChallenge(turnId, confirmationToken, res, resolvedPaths)
        return res
    }

    internal fun resolveConfirmedUndoPaths(turnId: String?, token: String?, explicit: List<String>): List<String> =
        explicit.ifEmpty { if (turnId != null && token != null) pendingUndoPaths[turnId to token].orEmpty() else emptyList() }

    private fun recordUndoChallenge(turnId: String?, token: String?, res: TurnUndoResult, usedPaths: List<String>) {
        if (res.ok && turnId != null && token != null) pendingUndoPaths.remove(turnId to token)
        val tid = res.turnId; val tok = res.confirmationToken
        if (!res.ok && res.unattributedPaths.isNotEmpty() && !tid.isNullOrBlank() && !tok.isNullOrBlank()) {
            pendingUndoPaths[tid to tok] = res.unattributedPaths
        } else if (res.ok && usedPaths.isNotEmpty() && !tid.isNullOrBlank() && !tok.isNullOrBlank()) {
            pendingUndoPaths.remove(tid to tok)
        }
    }

    suspend fun listCheckpoints(limit: Int = 50): CheckpointListResult =
        client.listCheckpoints(sessionId = focusedSessionId.takeIf { it.isNotBlank() }, limit = limit)

    suspend fun interruptTurn(reason: String? = null): Boolean =
        if (focusedSessionId.isBlank()) false else client.interruptTurn(focusedSessionId, reason).interrupted

    suspend fun getConfig(): ConfigSnapshotDto = client.getConfig().also { lastConfig = it }

    suspend fun refreshWorkspaceStatus(): WorkspaceStatusResult? =
        runCatching { client.workspaceStatus() }.getOrNull()?.also { lastWorkspace = it }

    suspend fun setConfigOption(key: String, value: String): ConfigSnapshotDto =
        setConfigOption(key, parseJsonOptionValue(value))

    suspend fun setConfigOption(key: String, value: JsonElement): ConfigSnapshotDto =
        client.setConfigOption(ConfigSetOptionParams(key, value)).also { lastConfig = it }

    suspend fun setModel(model: String, providerId: String? = null): ConfigSnapshotDto =
        client.setModel(ConfigSetModelParams(providerId = providerId, model = model, setActive = true))
            .also { lastConfig = it; rebindEndpointIfChanged(it) }

    suspend fun connectModel(params: ConfigConnectParams): ConfigSnapshotDto =
        client.connectModel(params)
            .also { lastConfig = it; rebindEndpointIfChanged(it) }

    suspend fun reloadConfig(): ConfigSnapshotDto =
        client.reloadConfig(force = true)
            .also { lastConfig = it; rebindEndpointIfChanged(it) }

    private suspend fun rebindEndpointIfChanged(updated: ConfigSnapshotDto) {
        val nextEndpoint = updated.canonicalEndpoint ?: return
        if (lastInit?.canonicalEndpoint == nextEndpoint) return
        val factory = reconnectClient ?: return
        val oldClient = client
        val fresh = factory()
        try {
            val init = fresh.initialize(
                InitializeParams(
                    lastClientName, lastClientVersion,
                    ConnectionCeilingDto(interactive = lastInteractive, maxApprovalMode = lastMaxApprovalMode, pinnedEndpoint = nextEndpoint),
                ),
            )
            if (focusedSessionId.isNotBlank()) {
                advanceCursor(fresh.subscribe(focusedSessionId, afterSeq = lastCursorSeq, focus = true).cursorSeq)
            }
            client = fresh; lastInit = init
            val rs = resyncScope; val rh = resyncHandler
            if (rs != null && rh != null) startResyncWatcher(rs, rh)
            runCatching { oldClient.close() }
        } catch (t: Throwable) {
            runCatching { fresh.close() }; throw t
        }
    }

    suspend fun fetchModels(providerId: String? = null, baseUrl: String? = null): ConfigFetchModelsResult =
        client.fetchModels(ConfigFetchModelsParams(providerId = providerId, baseUrl = baseUrl))

    suspend fun runTurn(
        prompt: String,
        listener: TuiTurnListener = TuiTurnListener.NOOP,
        approvalMode: ApprovalMode? = null,
        interactive: Boolean = true,
        maxRounds: Int? = defaultMaxRounds,
        deadlineMillis: Long? = defaultDeadlineMillis,
        maxToolCallsPerTurn: Int? = defaultMaxToolCallsPerTurn,
        reasoningEffort: String? = defaultReasoningEffort,
        onStarted: (turnId: String) -> Unit = {},
    ): TuiTurnSummary = coroutineScope {
        val sid = focusedSessionId.also { require(it.isNotBlank()) { "No focused session." } }
        val state = TurnCollectState(sid, System.currentTimeMillis())
        val activePair = state to listener
        activeTurnRef.set(activePair)
        val scopedResyncJob = if (resyncWatcher?.isActive == true) null else launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.SESSION_RESYNC_REQUIRED).collect { handleResyncNotification(it) }
        }
        val jobs = launchItemCollectors(state, listener) + launchStatusCollectors(state, listener) + launchTerminalCollectors(state, listener) + listOfNotNull(scopedResyncJob)
        try {
            val started = client.startTurn(
                TurnStartParams(
                    sessionId = sid, inputText = prompt, approvalMode = approvalMode,
                    maxRounds = maxRounds, deadlineMillis = deadlineMillis, interactive = interactive,
                    maxToolCallsPerTurn = maxToolCallsPerTurn, reasoningEffort = reasoningEffort,
                ),
            )
            state.turnIdRef.set(started.turnId)
            onStarted(started.turnId)
            state.resolveTerminal(started.turnId, listener, ::advanceCursor)
            state.doneRef.await()
        } finally {
            activeTurnRef.compareAndSet(activePair, null)
            jobs.forEach { it.cancel() }
        }
    }

    private fun CoroutineScope.launchItemCollectors(state: TurnCollectState, listener: TuiTurnListener): List<Job> = listOf(
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.ITEM_DELTA).collect { n ->
                if (n.sessionId == state.sid) listener.onEvent(TuiTraceEvent.TextDelta(n.itemId, n.text, n.attemptId))
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.ITEM_STARTED).collect { n ->
                if (n.sessionId != state.sid) return@collect
                advanceCursor(n.cursorSeq)
                if (n.item.kind == "tool_call") state.seenToolIds += n.item.itemId
                emitSessionItemStarted(n.item, listener)
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.ITEM_COMPLETED).collect { n ->
                if (n.sessionId != state.sid) return@collect
                advanceCursor(n.cursorSeq)
                if (n.item.kind == "tool_call") state.seenToolIds += n.item.itemId
                emitSessionItemCompleted(n.item, listener)
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.ITEM_INVALIDATED).collect { n ->
                if (n.sessionId == state.sid) listener.onEvent(TuiTraceEvent.OutputInvalidated(n.turnId, n.attemptId, n.itemIds, n.reason))
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.USAGE_UPDATED).collect { n ->
                if (n.sessionId == state.sid) { state.lastUsage.set(n.usage); listener.onEvent(TuiTraceEvent.UsageSnapshot(n.usage)) }
            }
        },
    )

    private fun CoroutineScope.launchStatusCollectors(state: TurnCollectState, listener: TuiTurnListener): List<Job> = listOf(
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.TURN_STARTED).collect { n ->
                if (n.sessionId == state.sid) { advanceCursor(n.cursorSeq); listener.onEvent(TuiTraceEvent.TurnStarted(state.sid, n.turnId)) }
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.APPROVAL_RESOLVED).collect { n ->
                if (n.sessionId == state.sid) listener.onEvent(TuiTraceEvent.ApprovalResolved(n.approvalId, n.decision, n.decidedBy))
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.QUESTION_ASKED).collect { n ->
                if (n.sessionId == state.sid) { state.pendingQuestion.set(n.questionId); listener.onEvent(TuiTraceEvent.QuestionAsked(n.questionId, n.text, n.choices)) }
            }
        },
    )

    private fun CoroutineScope.launchTerminalCollectors(state: TurnCollectState, listener: TuiTurnListener): List<Job> = listOf(
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.TURN_FAILED).collect { n ->
                if (n.sessionId != state.sid) return@collect
                val ev = TuiTraceEvent.TurnFailed(n.turnId, n.errorCode, n.errorMessage, n.recoverable)
                val sum = state.buildSummary(n.turnId, TurnStatus.FAILED, "", null, n.errorCode to n.errorMessage)
                state.recordTerminal(n.turnId, n.cursorSeq, ev, sum, listener, ::advanceCursor)
            }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.TURN_COMPLETED).collect { n ->
                if (n.sessionId != state.sid) return@collect
                val ev = TuiTraceEvent.TurnFinished(n.status, n.finalResponse)
                val sum = state.buildSummary(n.turnId, n.status, n.finalResponse, n.usage, state.lastError.get())
                state.recordTerminal(n.turnId, n.cursorSeq, ev, sum, listener, ::advanceCursor)
            }
        },
    )

    private suspend fun resyncSessionToHead(sid: String): SessionReadResult {
        var cursor = if (sid == focusedSessionId) lastCursorSeq else 0L
        val allItems = mutableListOf<SessionItemDto>()
        var lastPage: SessionReadResult? = null
        for (pageIdx in 0 until 100) {
            val page = readSessionAfter(sid, cursor)
            lastPage = page; allItems += page.items
            if (!page.hasMore || page.cursorSeq <= cursor) { cursor = maxOf(cursor, page.cursorSeq); break }
            cursor = page.cursorSeq
        }
        val finalPage = lastPage ?: readSessionAfter(sid, cursor)
        val sub = runCatching { client.subscribe(sid, afterSeq = cursor, focus = (sid == focusedSessionId)) }.getOrNull()
        if (sid == focusedSessionId && sub != null) advanceCursor(sub.cursorSeq)
        return finalPage.copy(cursorSeq = maxOf(cursor, sub?.cursorSeq ?: cursor), items = allItems, hasMore = false)
    }

    private suspend fun handleResyncNotification(notice: SessionResyncRequiredNotification) = resyncMutex.withLock {
        val targetId = notice.sessionId ?: focusedSessionId
        if (targetId.isBlank()) return@withLock
        val active = activeTurnRef.get()?.takeIf { it.first.sid == targetId }
        if (active != null) {
            active.second.onEvent(TuiTraceEvent.Notice("resync", "Resyncing session from seq $lastCursorSeq (${notice.reason})…"))
        }
        val read = runCatching { resyncSessionToHead(targetId) }.getOrNull() ?: return@withLock
        if (active != null) {
            applyResyncedTurnItems(active.first, active.second, read.items)
        } else {
            resyncHandler?.invoke(read, notice.reason)
        }
    }

    private fun applyResyncedTurnItems(state: TurnCollectState, listener: TuiTurnListener, items: List<SessionItemDto>) {
        for (item in items) {
            if (item.kind == "tool_call") state.seenToolIds += item.itemId
            val term = decodeResyncedTerminal(item, lastCursorSeq)
            if (term != null) {
                val sum = state.buildSummary(term.turnId, term.status, term.finalResponse, null, term.error)
                state.recordTerminal(term.turnId, term.seq, term.event, sum, listener, ::advanceCursor)
            } else {
                emitSessionItemCompleted(item, listener)
            }
        }
    }

    private fun advanceCursor(seq: Long) {
        if (seq > lastCursorSeq) lastCursorSeq = seq
    }
}
