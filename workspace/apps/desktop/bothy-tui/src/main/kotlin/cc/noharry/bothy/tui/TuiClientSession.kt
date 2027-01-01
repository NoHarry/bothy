package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.AssignmentDto
import cc.noharry.agent.appserver.protocol.AssignmentListParams
import cc.noharry.agent.appserver.protocol.AssignmentListResult
import cc.noharry.agent.appserver.protocol.AssignmentUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsParams
import cc.noharry.agent.appserver.protocol.ConfigFetchModelsResult
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ProtocolFeatures
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionExportMetricsResult
import cc.noharry.agent.appserver.protocol.SessionForkParams
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionResyncRequiredNotification
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.SwarmBoardParams
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.SwarmCloseParams
import cc.noharry.agent.appserver.protocol.SwarmCloseResult
import cc.noharry.agent.appserver.protocol.SwarmLaunchMemberSpecDto
import cc.noharry.agent.appserver.protocol.SwarmLaunchParams
import cc.noharry.agent.appserver.protocol.SwarmPostParams
import cc.noharry.agent.appserver.protocol.SwarmPostResult
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import java.util.UUID
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.bothy.desktop.protocol.CheckpointListResult
import cc.noharry.bothy.desktop.protocol.DesktopProcessKillResult
import cc.noharry.bothy.desktop.protocol.DesktopProcessesListResult
import cc.noharry.bothy.desktop.protocol.DesktopSessionCompactResult
import cc.noharry.bothy.desktop.protocol.DesktopSkillsListResult
import cc.noharry.bothy.desktop.protocol.TurnUndoResult
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import cc.noharry.bothy.desktop.protocol.WorktreeDiffResult
import cc.noharry.bothy.desktop.protocol.WorktreeDiscardResult
import cc.noharry.bothy.desktop.protocol.WorktreeIntegrateResult
import cc.noharry.bothy.desktop.protocol.WorktreeListResult
import cc.noharry.bothy.desktop.protocol.compactDesktopSession
import cc.noharry.bothy.desktop.protocol.diffWorktree
import cc.noharry.bothy.desktop.protocol.discardWorktree
import cc.noharry.bothy.desktop.protocol.integrateWorktree
import cc.noharry.bothy.desktop.protocol.killDesktopProcess
import cc.noharry.bothy.desktop.protocol.listCheckpoints
import cc.noharry.bothy.desktop.protocol.listDesktopProcesses
import cc.noharry.bothy.desktop.protocol.listDesktopSkills
import cc.noharry.bothy.desktop.protocol.listWorktrees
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
    var focusedSessionTitle: String? = null; private set
    var lastCursorSeq: Long = 0L; private set
    var lastInit: InitializeResult? = preInitialized; private set
    var lastConfig: ConfigSnapshotDto? = null; private set
    var lastWorkspace: WorkspaceStatusResult? = null; private set
    val swarmState: TuiSwarmState = TuiSwarmState()

    private val swarmWatcher = TuiSwarmWatcher(swarmState)
    private val assignmentsSyncedHandler = AtomicReference<((List<AssignmentDto>) -> Unit)?>(null)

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

    fun startSwarmWatcher(
        scope: CoroutineScope,
        onError: (Throwable) -> Unit = {},
        onAssignmentUpdated: (AssignmentUpdatedNotification) -> Unit = {},
        onAssignmentsSynced: (List<AssignmentDto>) -> Unit = {},
        onUpdated: () -> Unit = {},
    ) {
        assignmentsSyncedHandler.set(onAssignmentsSynced)
        swarmWatcher.start(scope, client, onUpdated, onError, onAssignmentUpdated)
    }

    fun stopSwarmWatcher() {
        assignmentsSyncedHandler.set(null)
        swarmWatcher.stop()
    }

    suspend fun createAndFocusSession(title: String? = null, approvalMode: ApprovalMode? = null): SessionSummaryDto {
        val prev = focusedSessionId
        if (prev.isNotBlank()) runCatching { client.unsubscribe(prev) }
        val summary = client.createSession(SessionCreateParams(title = title, approvalMode = approvalMode))
        val sub = client.subscribe(summary.sessionId, focus = true)
        focusedSessionId = summary.sessionId
        focusedSessionTitle = summary.title?.takeIf { it.isNotBlank() }
        lastCursorSeq = sub.cursorSeq
        swarmState.reset(summary.sessionId)
        return summary
    }

    suspend fun openAndFocusSession(sessionId: String): Pair<SessionSummaryDto, SessionReadResult> {
        val prev = focusedSessionId
        if (prev.isNotBlank() && prev != sessionId) runCatching { client.unsubscribe(prev) }
        val summary = client.openSession(SessionOpenParams(sessionId = sessionId))
        val read = client.readSession(SessionReadParams(sessionId = summary.sessionId, limit = 200))
        val sub = client.subscribe(summary.sessionId, afterSeq = read.cursorSeq, focus = true)
        focusedSessionId = summary.sessionId
        focusedSessionTitle = summary.title?.takeIf { it.isNotBlank() }
        lastCursorSeq = maxOf(read.cursorSeq, sub.cursorSeq)
        swarmState.reset(summary.sessionId)
        hydrateActiveSwarmState()
        return summary to read
    }

    suspend fun forkAndFocusSession(title: String? = null): Pair<SessionSummaryDto, SessionReadResult> {
        val sourceId = focusedSessionId.also { require(it.isNotBlank()) { "No focused session." } }
        val forked = client.forkSession(
            SessionForkParams(sessionId = sourceId, title = title?.trim()?.takeIf { it.isNotEmpty() }),
        )
        return openAndFocusSession(forked.sessionId)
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

    suspend fun swarmStatus(sessionId: String = focusedSessionId): SwarmStatusResult =
        client.swarmStatus(sessionId).also(swarmState::applyStatus)

    suspend fun swarmBoard(sinceSeq: Long? = null, limit: Int = 100, sessionId: String = focusedSessionId): SwarmBoardResult =
        client.swarmBoard(SwarmBoardParams(sessionId = sessionId, afterSeq = sinceSeq, limit = limit)).also(swarmState::applyBoard)

    suspend fun swarmPost(text: String, directedTo: String? = null, sessionId: String = focusedSessionId): SwarmPostResult =
        client.swarmPost(SwarmPostParams(sessionId = sessionId, body = text, directedTo = directedTo))

    suspend fun swarmClose(memberId: String? = null, reason: String? = null, sessionId: String = focusedSessionId): SwarmCloseResult =
        client.swarmClose(SwarmCloseParams(sessionId = sessionId, memberId = memberId, reason = reason))

    suspend fun listAssignments(sessionId: String = focusedSessionId, includeLegacy: Boolean = false): AssignmentListResult =
        client.listAssignments(AssignmentListParams(sessionId = sessionId, includeLegacy = includeLegacy)).also { res ->
            swarmState.applyAssignmentList(res)
            if (sessionId == focusedSessionId) {
                assignmentsSyncedHandler.get()?.invoke(swarmState.snapshot().assignments)
            }
        }

    /** Hydrates roster, board messages, assignments, and worktree branches for the focused session. */
    suspend fun hydrateActiveSwarmState(sessionId: String = focusedSessionId) {
        if (sessionId.isBlank()) return
        runCatching { swarmStatus(sessionId) }
        runCatching { swarmBoard(sessionId = sessionId) }
        runCatching { listAssignments(sessionId) }
        runCatching { listWorktrees() }
    }

    suspend fun listWorktrees(swarmId: String? = null): WorktreeListResult =
        client.listWorktrees(swarmId).also { res ->
            val branches = res.worktrees.mapNotNull { wt -> wt.branch?.let { wt.workspaceId to it } }.toMap()
            swarmState.updateWorktreeBranches(branches)
        }

    suspend fun diffWorktree(id: String, maxBytes: Int = 65_536): WorktreeDiffResult =
        client.diffWorktree(workspaceId = id, maxBytes = maxBytes)

    suspend fun integrateWorktree(id: String, confirm: Boolean = false): WorktreeIntegrateResult =
        client.integrateWorktree(workspaceId = id, confirm = confirm)

    suspend fun discardWorktree(id: String, confirm: Boolean = false): WorktreeDiscardResult =
        client.discardWorktree(workspaceId = id, confirm = confirm)

    suspend fun interruptTurn(reason: String? = null): Boolean =
        if (focusedSessionId.isBlank()) false else client.interruptTurn(focusedSessionId, reason).interrupted

    suspend fun steerTurn(text: String, turnId: String? = null): TurnSteerResult {
        val sid = focusedSessionId.also { require(it.isNotBlank()) { "No focused session." } }
        return client.steerTurn(TurnSteerParams(sessionId = sid, text = text, turnId = turnId?.takeIf { it.isNotBlank() }))
    }

    suspend fun listDesktopProcesses(sessionId: String? = null, includeExited: Boolean = true): DesktopProcessesListResult =
        client.listDesktopProcesses(sessionId = sessionId, includeExited = includeExited)

    suspend fun killDesktopProcess(processId: String, sessionId: String? = null): DesktopProcessKillResult =
        client.killDesktopProcess(processId = processId, sessionId = sessionId)

    suspend fun compactSession(instructions: String? = null, sessionId: String = focusedSessionId): DesktopSessionCompactResult {
        val sid = sessionId.also { require(it.isNotBlank()) { "No focused session." } }
        return client.compactDesktopSession(sessionId = sid, instructions = instructions?.trim()?.takeIf { it.isNotEmpty() })
    }

    suspend fun listDesktopSkills(refresh: Boolean = false): DesktopSkillsListResult =
        client.listDesktopSkills(refresh = refresh)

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
            swarmWatcher.rebind(fresh)
            hydrateActiveSwarmState()
            runCatching { oldClient.close() }
        } catch (t: Throwable) {
            runCatching { fresh.close() }; throw t
        }
    }

    suspend fun fetchModels(providerId: String? = null, baseUrl: String? = null): ConfigFetchModelsResult =
        client.fetchModels(ConfigFetchModelsParams(providerId = providerId, baseUrl = baseUrl))

    suspend fun updateSessionTitle(title: String, sessionId: String = focusedSessionId): SessionSummaryDto? {
        val clean = title.trim()
        if (sessionId.isBlank() || clean.isEmpty()) return null
        val updated = client.updateMetadata(SessionUpdateMetadataParams(sessionId = sessionId, title = clean))
        if (sessionId == focusedSessionId) focusedSessionTitle = updated.title?.takeIf { it.isNotBlank() } ?: clean
        return updated
    }

    suspend fun runTurn(
        prompt: String,
        listener: TuiTurnListener = TuiTurnListener.NOOP,
        approvalMode: ApprovalMode? = null,
        interactive: Boolean = true,
        maxRounds: Int? = defaultMaxRounds,
        deadlineMillis: Long? = defaultDeadlineMillis,
        maxToolCallsPerTurn: Int? = defaultMaxToolCallsPerTurn,
        reasoningEffort: String? = defaultReasoningEffort,
        titleHint: String? = null,
        onStarted: (turnId: String) -> Unit = {},
    ): TuiTurnSummary = runCollectedTurn(titleHint ?: prompt, listener, onStarted) { sid ->
        client.startTurn(
            TurnStartParams(
                sessionId = sid, inputText = prompt, approvalMode = approvalMode,
                maxRounds = maxRounds, deadlineMillis = deadlineMillis, interactive = interactive,
                maxToolCallsPerTurn = maxToolCallsPerTurn, reasoningEffort = reasoningEffort,
            ),
        ).turnId
    }

    /** Uses structured `swarm/launch` when advertised and a coordinator turn on legacy daemons. */
    suspend fun runSwarmLaunch(
        task: String,
        members: List<SwarmLaunchMemberSpecDto> = emptyList(),
        listener: TuiTurnListener = TuiTurnListener.NOOP,
        approvalMode: ApprovalMode? = null,
        interactive: Boolean = true,
        maxRounds: Int? = defaultMaxRounds,
        deadlineMillis: Long? = defaultDeadlineMillis,
        maxToolCallsPerTurn: Int? = defaultMaxToolCallsPerTurn,
        reasoningEffort: String? = defaultReasoningEffort,
        titleHint: String? = "/swarm $task",
        requestId: String? = "swarm-${UUID.randomUUID()}",
        onStarted: (turnId: String) -> Unit = {},
    ): TuiTurnSummary {
        val cleanTask = task.trim()
        val structured = ProtocolFeatures.SWARM_LAUNCH_V1 in lastInit?.features.orEmpty()
        val coordinatorTask = if (structured && members.isNotEmpty()) cleanTask else {
            val waitTools = if (structured) "`wait_for_updates` / `await_results`" else "`swarm_wait`"
            "[Swarm] Coordinate this task with specialist swarm workers using `swarm_add`, $waitTools, `read_board`, and `swarm_close`.\n\n$cleanTask"
        }
        if (!structured) {
            return runTurn(
                prompt = coordinatorTask, listener = listener, approvalMode = approvalMode, interactive = interactive,
                maxRounds = maxRounds, deadlineMillis = deadlineMillis, maxToolCallsPerTurn = maxToolCallsPerTurn,
                reasoningEffort = reasoningEffort, titleHint = titleHint ?: "/swarm $cleanTask", onStarted = onStarted,
            )
        }
        return runCollectedTurn(titleHint ?: "/swarm $cleanTask", listener, onStarted) { sid ->
            client.swarmLaunch(
                SwarmLaunchParams(
                    sessionId = sid,
                    task = coordinatorTask,
                    members = members,
                    approvalMode = approvalMode,
                    interactive = interactive,
                    maxRounds = maxRounds,
                    deadlineMillis = deadlineMillis,
                    maxToolCallsPerTurn = maxToolCallsPerTurn,
                    reasoningEffort = reasoningEffort,
                    requestId = requestId,
                ),
            ).turnId
        }
    }

    private suspend fun runCollectedTurn(
        titleSeed: String,
        listener: TuiTurnListener,
        onStarted: (turnId: String) -> Unit,
        startTurnBlock: suspend (sid: String) -> String,
    ): TuiTurnSummary = coroutineScope {
        val sid = focusedSessionId.also { require(it.isNotBlank()) { "No focused session." } }
        val persistedTitle = maybePersistAutoTitle(sid, titleSeed)
        val state = TurnCollectState(sid, System.currentTimeMillis())
        val activePair = state to listener
        activeTurnRef.set(activePair)
        val scopedResyncJob = if (resyncWatcher?.isActive == true) null else launch(start = CoroutineStart.UNDISPATCHED) {
            client.notificationsOf(ServerNotifications.SESSION_RESYNC_REQUIRED).collect { handleResyncNotification(it) }
        }
        val jobs = launchTurnCollectors(client, state, listener, ::advanceCursor) + listOfNotNull(scopedResyncJob)
        try {
            val turnId = startTurnBlock(sid)
            state.turnIdRef.set(turnId)
            onStarted(turnId)
            state.resolveTerminal(turnId, listener, ::advanceCursor)
            val summary = state.doneRef.await()
            if (summary.sessionTitle.isNullOrBlank() && !persistedTitle.isNullOrBlank()) summary.copy(sessionTitle = persistedTitle) else summary
        } finally {
            activeTurnRef.compareAndSet(activePair, null)
            jobs.forEach { it.cancel() }
        }
    }

    private suspend fun maybePersistAutoTitle(sid: String, rawPrompt: String): String? {
        if (!focusedSessionTitle.isNullOrBlank()) return focusedSessionTitle
        val derived = deriveTuiSessionTitle(rawPrompt).takeIf { it.isNotBlank() } ?: return null
        return runCatching { updateSessionTitle(derived, sid)?.title ?: derived }.getOrNull()
    }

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
            applyResyncedTurnItems(active.first, active.second, read.items, lastCursorSeq, ::advanceCursor)
        } else {
            resyncHandler?.invoke(read, notice.reason)
        }
        if (targetId == focusedSessionId) hydrateActiveSwarmState(targetId)
    }

    private fun advanceCursor(seq: Long) {
        if (seq > lastCursorSeq) lastCursorSeq = seq
    }
}
