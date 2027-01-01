package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.AssignmentUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Snapshot of host metadata gathered after canonical `initialize` + `config/get` + `workspace/status`. */
data class TuiHostSnapshot(
    val init: InitializeResult,
    val config: ConfigSnapshotDto,
    val workspace: WorkspaceStatusResult? = null,
) {
    val workspaceDir: String get() = workspace?.workspaceRoot?.ifBlank { null } ?: init.workspaceRoot.orEmpty()
    val storageDir: String get() = workspace?.storageDir.orEmpty()
    val runtimeVersion: String get() = workspace?.runtimeVersion?.ifBlank { null } ?: init.serverVersion
    val mcpServerIds: List<String> get() = workspace?.mcpServerIds.orEmpty()
    val reasoningEffort: String? get() = config.reasoningEffort ?: workspace?.reasoningEffort
    val contextWindowTokens: Long? get() = workspace?.contextWindowTokens
    val planMode: Boolean get() = config.planMode || workspace?.planMode == true
    val modelReady: Boolean get() = config.model.isNotBlank() && (config.hasApiKey || isLocalOrMock(config))
    val sandboxLabel: String get() = when (config.sandboxMode) {
        SandboxMode.OFF -> "unsandboxed"
        SandboxMode.STRICT -> "strict"
        SandboxMode.AUTO -> "auto"
    }
}

/** Canonical per-turn summary produced by [TuiClientSession.runTurn]. */
data class TuiTurnSummary(
    val sessionId: String,
    val turnId: String,
    val status: TurnStatus,
    val finalResponse: String,
    val usage: UsageDto = UsageDto(),
    val durationMs: Long = 0L,
    val toolCallCount: Int = 0,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val sessionTitle: String? = null,
    val pendingQuestionId: String? = null,
) {
    val succeeded: Boolean get() = status == TurnStatus.COMPLETED
}

/** Normalized streaming/durable events rendered by [TuiRenderer] and [FullScreenTuiModel]. */
sealed interface TuiTraceEvent {
    sealed interface Delta : TuiTraceEvent {
        val itemId: String
        val text: String
        val attemptId: String?
        fun withText(text: String): Delta
    }

    data class TurnStarted(val sessionId: String, val turnId: String) : TuiTraceEvent
    data class ReasoningDelta(
        override val itemId: String,
        override val text: String,
        override val attemptId: String? = null,
    ) : Delta {
        override fun withText(text: String) = copy(text = text)
    }
    data class ReasoningCompleted(val itemId: String, val finalText: String? = null) : TuiTraceEvent
    data class SubagentEvent(
        val childSessionId: String,
        val kind: String,
        val label: String? = null,
        val status: TurnStatus? = null,
    ) : TuiTraceEvent
    data class TextDelta(
        override val itemId: String,
        override val text: String,
        override val attemptId: String? = null,
    ) : Delta {
        override fun withText(text: String) = copy(text = text)
    }
    data class ToolOutputDelta(
        override val itemId: String,
        override val text: String,
        override val attemptId: String? = null,
    ) : Delta {
        override fun withText(text: String) = copy(text = text)
    }
    data class ToolCallDrafting(
        val itemId: String,
        val tool: String,
        val deltaChars: Int,
        val attemptId: String? = null,
    ) : TuiTraceEvent
    data class AssistantMessage(val itemId: String, val text: String, val isFinal: Boolean = true) : TuiTraceEvent
    data class ToolStarted(val itemId: String, val tool: String, val arguments: String, val internal: Boolean = false) : TuiTraceEvent
    data class ToolCompleted(
        val itemId: String,
        val tool: String,
        val arguments: String,
        val output: String?,
        val status: String,
        val internal: Boolean = false,
    ) : TuiTraceEvent
    data class FileChanged(val path: String, val added: Int = 0, val removed: Int = 0) : TuiTraceEvent
    data class OutputInvalidated(val turnId: String, val attemptId: String, val itemIds: List<String>, val reason: String) : TuiTraceEvent
    data class QuestionAsked(val questionId: String, val text: String, val choices: List<String> = emptyList()) : TuiTraceEvent
    data class ApprovalResolved(val approvalId: String, val decision: ApprovalDecision, val decidedBy: String) : TuiTraceEvent
    data class Notice(val noticeKind: String, val message: String) : TuiTraceEvent
    data class UsageSnapshot(val usage: UsageDto) : TuiTraceEvent
    data class TurnFailed(val turnId: String, val code: String, val message: String, val recoverable: Boolean = false) : TuiTraceEvent
    data class TurnFinished(val status: TurnStatus, val finalResponse: String) : TuiTraceEvent
}

fun interface TuiTurnListener {
    fun onEvent(event: TuiTraceEvent)
    companion object {
        val NOOP = TuiTurnListener {}
    }
}

internal fun ApprovalMode.rank(): Int = when (this) {
    ApprovalMode.DENY_ALL -> 0
    ApprovalMode.ASK -> 1
    ApprovalMode.APPROVE_ALL -> 2
}

internal fun ApprovalMode.wireLabel(): String = name.lowercase()

internal fun parseApprovalModeStrict(raw: String): ApprovalMode = when (raw.trim().lowercase()) {
    "deny_all", "deny" -> ApprovalMode.DENY_ALL
    "ask", "remember" -> ApprovalMode.ASK
    "approve_all", "approve", "allow_all" -> ApprovalMode.APPROVE_ALL
    else -> throw IllegalArgumentException("Unsupported approval mode '$raw' (expected: ask, approve_all, deny_all)")
}

internal fun stricterApprovalMode(a: ApprovalMode, b: ApprovalMode): ApprovalMode =
    if (a.rank() <= b.rank()) a else b

internal fun UsageDto.cacheHitRatePercent(): Double {
    if (cacheReadTokens <= 0) return 0.0
    val cr = cacheReadTokens.toLong()
    val denom = if (inputTokens > 0) inputTokens.toLong() else cr + cacheWriteTokens.coerceAtLeast(0).toLong()
    return if (denom <= 0L) 0.0 else cr.coerceIn(0L, denom).toDouble() * 100.0 / denom.toDouble()
}

internal fun formatReasoningUsage(usage: UsageDto): String =
    if (usage.reasoningTokens > 0) TuiTheme.formatTokens(usage.reasoningTokens) else "0"

internal fun isLocalOrMock(cfg: ConfigSnapshotDto): Boolean {
    val p = cfg.providerId.trim().lowercase()
    val url = cfg.baseUrl.trim().lowercase()
    return p == "mock" || p.startsWith("ollama") || "127.0.0.1" in url || "localhost" in url
}

internal fun emitSessionItemStarted(item: SessionItemDto, listener: TuiTurnListener) {
    when (item.kind) {
        "tool_call" -> listener.onEvent(
            TuiTraceEvent.ToolStarted(item.itemId, item.tool.orEmpty(), item.argumentsJson.orEmpty(), isInternalSessionTool(item)),
        )
        "reasoning" -> item.text?.takeIf { it.isNotEmpty() }?.let {
            listener.onEvent(TuiTraceEvent.ReasoningDelta(item.itemId, it))
        }
    }
}

internal fun emitSessionItemCompleted(item: SessionItemDto, listener: TuiTurnListener) {
    when (item.kind) {
        "agent_message" -> listener.onEvent(TuiTraceEvent.AssistantMessage(item.itemId, item.text.orEmpty(), isFinal = true))
        "reasoning" -> {
            listener.onEvent(TuiTraceEvent.ReasoningCompleted(item.itemId, item.text?.takeIf { it.isNotEmpty() }))
        }
        "tool_call" -> listener.onEvent(
            TuiTraceEvent.ToolCompleted(item.itemId, item.tool.orEmpty(), item.argumentsJson.orEmpty(), item.output, item.status, isInternalSessionTool(item)),
        )
        "file_change" -> listener.onEvent(TuiTraceEvent.FileChanged(item.text.orEmpty()))
        "notice" -> listener.onEvent(TuiTraceEvent.Notice(item.metadata["kind"] ?: "notice", item.text.orEmpty()))
    }
}

private fun isInternalSessionTool(item: SessionItemDto): Boolean =
    item.metadata["internal"] == "true" || item.tool in setOf("prefetch_tools", "search_tools")

internal fun parseJsonOptionValue(raw: String): JsonElement = when {
    raw.equals("true", ignoreCase = true) -> JsonPrimitive(true)
    raw.equals("false", ignoreCase = true) -> JsonPrimitive(false)
    raw.toLongOrNull() != null -> JsonPrimitive(raw.toLong())
    else -> JsonPrimitive(raw)
}

internal data class ResyncedTerminalInfo(
    val seq: Long,
    val turnId: String,
    val status: TurnStatus,
    val finalResponse: String,
    val error: Pair<String, String>?,
    val event: TuiTraceEvent,
)

internal fun decodeResyncedTerminal(item: SessionItemDto, fallbackSeq: Long): ResyncedTerminalInfo? {
    val seq = item.metadata["seq"]?.toLongOrNull() ?: fallbackSeq
    return when (item.kind) {
        "turn_failed" -> {
            val code = item.errorCode ?: "TURN_FAILED"
            val msg = item.metadata["errorMessage"] ?: item.text.orEmpty().ifBlank { code }
            val rec = item.metadata["recoverable"]?.toBooleanStrictOrNull() ?: false
            ResyncedTerminalInfo(seq, item.turnId, TurnStatus.FAILED, "", code to msg, TuiTraceEvent.TurnFailed(item.turnId, code, msg, rec))
        }
        "turn_completed" -> {
            val st = runCatching { TurnStatus.valueOf(item.metadata["status"] ?: item.status) }.getOrDefault(TurnStatus.COMPLETED)
            val text = item.text.orEmpty()
            ResyncedTerminalInfo(seq, item.turnId, st, text, null, TuiTraceEvent.TurnFinished(st, text))
        }
        else -> null
    }
}

internal class TurnCollectState(val sid: String, val startedMs: Long) {
    val doneRef = CompletableDeferred<TuiTurnSummary>()
    val seenToolIds: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    val lastUsage = AtomicReference(UsageDto())
    val lastError = AtomicReference<Pair<String, String>?>(null)
    val pendingQuestion = AtomicReference<String?>(null)
    val turnIdRef = AtomicReference("")
    val terminalEmitted = AtomicBoolean(false)
    val earlyTerminals = ConcurrentHashMap<String, Triple<Long, TuiTraceEvent, TuiTurnSummary>>()

    fun buildSummary(
        turnId: String,
        status: TurnStatus,
        finalResponse: String,
        usage: UsageDto?,
        error: Pair<String, String>?,
    ): TuiTurnSummary = TuiTurnSummary(
        sessionId = sid, turnId = turnId.ifBlank { turnIdRef.get() }, status = status,
        finalResponse = finalResponse, usage = usage ?: lastUsage.get(),
        durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
        toolCallCount = seenToolIds.size, errorCode = error?.first, errorMessage = error?.second,
        pendingQuestionId = pendingQuestion.get(),
    )

    fun recordTerminal(
        turnId: String, cursorSeq: Long, event: TuiTraceEvent, summary: TuiTurnSummary,
        listener: TuiTurnListener, advanceCursor: (Long) -> Unit,
    ) {
        earlyTerminals.putIfAbsent(turnId, Triple(cursorSeq, event, summary))
        val active = turnIdRef.get()
        if (active.isNotBlank() && (turnId == active || turnId.isBlank())) resolveTerminal(active, listener, advanceCursor)
    }

    fun resolveTerminal(activeTurnId: String, listener: TuiTurnListener, advanceCursor: (Long) -> Unit) {
        val entry = earlyTerminals.remove(activeTurnId) ?: earlyTerminals.remove("") ?: return
        if (!terminalEmitted.compareAndSet(false, true)) return
        advanceCursor(entry.first)
        val code = entry.third.errorCode; val msg = entry.third.errorMessage
        if (code != null && msg != null) lastError.set(code to msg)
        listener.onEvent(entry.second)
        doneRef.complete(entry.third)
    }
}

internal fun applyResyncedTurnItems(
    state: TurnCollectState,
    listener: TuiTurnListener,
    items: List<SessionItemDto>,
    fallbackSeq: Long,
    advanceCursor: (Long) -> Unit,
) {
    for (item in items) {
        if (item.kind == "tool_call") state.seenToolIds += item.itemId
        val term = decodeResyncedTerminal(item, fallbackSeq)
        if (term != null) {
            val sum = state.buildSummary(term.turnId, term.status, term.finalResponse, null, term.error)
            state.recordTerminal(term.turnId, term.seq, term.event, sum, listener, advanceCursor)
        } else {
            emitSessionItemCompleted(item, listener)
        }
    }
}

/** Lossless Channel A collector keeping [TuiSwarmState] synchronized with `board/updated`, `swarm/rosterChanged`, and `assignment/updated`. */
internal class TuiSwarmWatcher(private val state: TuiSwarmState) {
    private var watcherScope: CoroutineScope? = null
    private var watcherCallback: (() -> Unit)? = null
    private var watcherError: ((Throwable) -> Unit)? = null
    private var watcherAssignment: ((AssignmentUpdatedNotification) -> Unit)? = null
    private var boardJob: Job? = null
    private var rosterJob: Job? = null
    private var assignmentJob: Job? = null

    fun start(
        scope: CoroutineScope,
        client: AppClient,
        onUpdated: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
        onAssignmentUpdated: (AssignmentUpdatedNotification) -> Unit = {},
    ) {
        watcherScope = scope
        watcherCallback = onUpdated
        watcherError = onError
        watcherAssignment = onAssignmentUpdated
        stopJobs()
        boardJob = scope.observe(onError) {
            client.notificationsOf(ServerNotifications.BOARD_UPDATED).collect { notice ->
                if (runCatching { state.applyBoardUpdated(notice) }.getOrDefault(false)) onUpdated()
            }
        }
        rosterJob = scope.observe(onError) {
            client.notificationsOf(ServerNotifications.SWARM_ROSTER_CHANGED).collect { notice ->
                if (runCatching { state.applyRosterChanged(notice) }.getOrDefault(false)) onUpdated()
            }
        }
        assignmentJob = scope.observe(onError) {
            client.notificationsOf(ServerNotifications.ASSIGNMENT_UPDATED).collect { notice ->
                if (!runCatching { state.applyAssignmentUpdated(notice) }.getOrDefault(false)) return@collect
                val canonical = state.canonicalAssignment(notice.assignment.assignmentId)
                if (canonical != null) onAssignmentUpdated(notice.copy(assignment = canonical, result = canonical.latestResult))
                onUpdated()
            }
        }
    }

    private fun CoroutineScope.observe(onError: (Throwable) -> Unit, collect: suspend () -> Unit): Job =
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                collect()
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (err: Throwable) {
                onError(err)
            }
        }

    fun rebind(client: AppClient) {
        val sc = watcherScope ?: return
        val cb = watcherCallback ?: return
        start(sc, client, cb, watcherError ?: {}, watcherAssignment ?: {})
    }

    fun stop() {
        stopJobs()
        watcherScope = null
        watcherCallback = null
        watcherError = null
        watcherAssignment = null
    }

    private fun stopJobs() {
        boardJob?.cancel(); boardJob = null
        rosterJob?.cancel(); rosterJob = null
        assignmentJob?.cancel(); assignmentJob = null
    }
}
