package cc.noharry.bothy.app.frontend

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondResult
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerResult
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.TurnInterruptParams
import cc.noharry.agent.appserver.protocol.TurnInterruptResult
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartResult
import cc.noharry.agent.appserver.protocol.TurnSteerParams
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.protocol.client.AppClient as ProtocolAppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.bothy.app.BuildConfig
import cc.noharry.bothy.app.console.ItemFolds
import cc.noharry.bothy.protocol.BothyState
import cc.noharry.bothy.protocol.BothyStateRequests
import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.toConversationItem
import cc.noharry.bothy.protocol.toSessionSummary
import cc.noharry.bothy.server.server.BothyServer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * A front end's Protocol v3 connection to [BothyServer] (the console, the phone screens, the overlay): [start]
 * initializes the session, subscribes to notifications, and delivers every [BothyState] update on the main thread.
 */
internal class FrontEndClient(
    context: Context,
    private val name: String,
    private val capabilities: Set<String> = emptySet(),
) : ServerSender {
    private val app = context.applicationContext
    private val errors = CoroutineExceptionHandler { _, error ->
        Log.w(TAG, "client $name coroutine failed: ${error.javaClass.simpleName}", error)
    }
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + errors)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.Default + errors)
    private val mutableState = MutableStateFlow(BothyState(connected = false))
    private val mutableFolds = MutableStateFlow<Map<String, Map<Long, Boolean>>>(emptyMap())
    private val oldestSeqBySession = mutableMapOf<String, Long>()
    private val approvalWaiters = ConcurrentHashMap<String, CompletableDeferred<ApprovalRespondParams>>()
    private val ready = CompletableDeferred<Unit>()

    val client = ProtocolAppClient(
        channel = BothyServer.connect(context),
        scope = io,
        onApprovalRequest = ::awaitApproval,
        onError = { error -> Log.w(TAG, "$name: ${error.message}") },
    )

    val state: BothyState get() = StorageFailures.worded(mutableState.value, StorageFailures.words(app))
    val folds: StateFlow<Map<String, Map<Long, Boolean>>> = mutableFolds.asStateFlow()

    fun start(onState: (BothyState) -> Unit) {
        main.launch {
            if (!bootstrap()) return@launch
            ready.complete(Unit)
            mutableState.collect { onState(StorageFailures.worded(it, StorageFailures.words(app))) }
        }
    }

    override fun <P, R> send(
        method: RequestMethod<P, R>,
        params: P,
        onRefused: (JsonRpcException) -> Unit,
        onAnswer: (R) -> Unit,
    ) = runRpc(method.name, onRefused, onAnswer) { client.request(method, params) }

    fun selectSession(
        sessionId: String,
        onRefused: (JsonRpcException) -> Unit = {},
        onDone: () -> Unit = {},
    ) = runRpc("session/select", onRefused, { onDone() }) { switchToSession(sessionId) }

    fun createSession(
        onRefused: (JsonRpcException) -> Unit = {},
        onCreated: (SessionSummaryDto) -> Unit = {},
    ) = runRpc("session/create", onRefused, onCreated) {
        client.createSession(SessionCreateParams()).also { applyCreatedSession(it) }
    }

    fun deleteSession(
        sessionId: String,
        onRefused: (JsonRpcException) -> Unit = {},
        onDone: () -> Unit = {},
    ) = runRpc("session/delete", onRefused, { onDone() }) {
        if (sessionId == mutableState.value.activeSessionId) {
            runCatching { client.unsubscribe(sessionId) }
        }
        client.deleteSession(sessionId)
        oldestSeqBySession.remove(sessionId)
        refreshSessions()
    }

    fun startTurn(
        text: String,
        onRefused: (JsonRpcException) -> Unit = {},
        onStarted: (TurnStartResult) -> Unit = {},
    ) = runRpc("turn/start", onRefused, onStarted) {
        client.startTurn(TurnStartParams(sessionId = ensureActiveSession(), inputText = text))
    }

    fun steerTurn(
        text: String,
        sessionId: String? = null,
        onRefused: (JsonRpcException) -> Unit = {},
        onResult: (TurnSteerResult) -> Unit = {},
    ) {
        val target = sessionId?.takeIf { it.isNotBlank() } ?: mutableState.value.activeSessionId
        if (target.isBlank()) return
        runRpc("turn/steer", onRefused, onResult) {
            client.steerTurn(TurnSteerParams(sessionId = target, text = text))
        }
    }

    fun interruptTurn(
        sessionId: String? = null,
        reason: String? = null,
        onRefused: (JsonRpcException) -> Unit = {},
        onDone: (TurnInterruptResult) -> Unit = {},
    ) {
        val target = sessionId?.takeIf { it.isNotBlank() } ?: mutableState.value.activeSessionId
        if (target.isBlank()) {
            onDone(TurnInterruptResult("", interrupted = false))
            return
        }
        runRpc("turn/interrupt", onRefused, onDone) {
            client.interruptTurn(TurnInterruptParams(sessionId = target, reason = reason))
        }
    }

    fun respondApproval(
        approvalId: String,
        decision: ApprovalDecision,
        sessionId: String? = null,
        onRefused: (JsonRpcException) -> Unit = {},
        onDone: (ApprovalRespondResult) -> Unit = {},
    ) {
        val target = sessionId?.takeIf { it.isNotBlank() }
            ?: mutableState.value.pendingApprovals[approvalId]?.sessionId
            ?: mutableState.value.activeSessionId
        if (target.isBlank()) return
        runRpc("approval/respond", onRefused, onDone) {
            val params = ApprovalRespondParams(sessionId = target, approvalId = approvalId, decision = decision)
            approvalWaiters.remove(approvalId)?.complete(params)
            client.respondApproval(params)
        }
    }

    fun answerQuestion(
        questionId: String,
        text: String,
        sessionId: String? = null,
        onRefused: (JsonRpcException) -> Unit = {},
        onDone: (QuestionAnswerResult) -> Unit = {},
    ) {
        val target = sessionId?.takeIf { it.isNotBlank() }
            ?: mutableState.value.pendingQuestions.firstOrNull { it.questionId == questionId }?.sessionId
            ?: mutableState.value.activeSessionId
        if (target.isBlank()) return
        runRpc("question/answer", onRefused, onDone) {
            client.answerQuestion(QuestionAnswerParams(sessionId = target, questionId = questionId, answerText = text))
        }
    }

    fun reloadConfig(
        force: Boolean = false,
        onRefused: (JsonRpcException) -> Unit = {},
        onDone: (ConfigSnapshotDto) -> Unit = {},
    ) = runRpc("config/reload", onRefused, onDone) {
        client.reloadConfig(force).also { snapshot -> mutableState.update { it.withConfig(snapshot) } }
    }

    /** Loads an earlier page of [sessionId] via Protocol v3 `session/read` with `beforeSeq`. */
    fun readOlder(sessionId: String, beforeItemId: Long, onDone: (Boolean) -> Unit) {
        main.launch {
            ready.await()
            try {
                val beforeSeq = oldestSeqBySession[sessionId] ?: beforeItemId.takeIf { it > 0L }
                val page = client.readSession(SessionReadParams(sessionId = sessionId, beforeSeq = beforeSeq))
                recordOldestSeq(sessionId, page.items)
                prependOlderItems(sessionId, page.items.mapNotNull { it.toConversationItem() }, page.hasMore)
                onDone(true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Could not load earlier conversation rows", failure)
                onDone(false)
            }
        }
    }

    fun setFolded(itemId: Long, folded: Boolean) {
        val sid = mutableState.value.activeSessionId
        ItemFolds.set(sid, itemId, folded)
        mutableFolds.update { all -> all + (sid to (all[sid].orEmpty() + (itemId to folded))) }
    }

    fun isFolded(item: ConversationItem): Boolean {
        val sid = mutableState.value.activeSessionId
        return ItemFolds.isFolded(sid, item, mutableFolds.value[sid].orEmpty())
    }

    fun close() {
        approvalWaiters.values.forEach { it.cancel() }
        approvalWaiters.clear()
        main.cancel()
        client.close()
        io.cancel()
    }

    private suspend fun bootstrap(): Boolean {
        val init = try {
            client.initialize(InitializeParams(name, BuildConfig.VERSION_NAME, capabilities = capabilities))
        } catch (refused: JsonRpcException) {
            Log.w(TAG, "handshake failed: ${refused.message}")
            return false
        }
        val config = runCatching { client.getConfig() }.getOrNull()
        val sessions = runCatching { client.listSessions().items }.getOrDefault(emptyList())
        val domain = runCatching { client.request(BothyStateRequests.READ, Empty) }.getOrNull()
        val focused = sessions.firstOrNull()
        val read = focused?.let { runCatching { client.readSession(SessionReadParams(it.sessionId)) }.getOrNull() }
        if (read != null) recordOldestSeq(read.summary.sessionId, read.items)
        mutableState.value = BothyState.fromInitialize(init, config, sessions, read, domain)
        main.launch(start = CoroutineStart.UNDISPATCHED) { client.notifications.collect(::onNotification) }
        if (focused != null) {
            runCatching { client.subscribe(focused.sessionId, afterSeq = read?.cursorSeq, focus = true) }
                .onFailure { Log.w(TAG, "initial subscribe failed: ${it.message}") }
        }
        return true
    }

    private fun onNotification(note: JsonRpcNotification) {
        mutableState.update { it.after(note) }
        when (note.method) {
            ServerNotifications.APPROVAL_RESOLVED.name -> {
                val resolved = runCatching { note.paramsOf(ServerNotifications.APPROVAL_RESOLVED) }.getOrNull()
                resolved?.let { approvalWaiters.remove(it.approvalId)?.cancel() }
            }
            ServerNotifications.SESSION_LIST_CHANGED.name -> {
                val changed = runCatching { note.paramsOf(ServerNotifications.SESSION_LIST_CHANGED) }.getOrNull()
                main.launch { refreshSessions(changed?.sessionId) }
            }
            ServerNotifications.SESSION_RESYNC_REQUIRED.name -> main.launch { resyncActiveSession() }
        }
    }

    private suspend fun awaitApproval(request: ApprovalRequestParams): ApprovalRespondParams {
        val waiter = CompletableDeferred<ApprovalRespondParams>()
        approvalWaiters[request.approvalId] = waiter
        mutableState.update { current ->
            current.copy(pendingApprovals = current.pendingApprovals + (request.approvalId to request))
        }
        return try {
            waiter.await()
        } finally {
            approvalWaiters.remove(request.approvalId, waiter)
        }
    }

    private suspend fun refreshSessions(hintSessionId: String? = null) {
        val sessions = runCatching { client.listSessions().items }.getOrNull() ?: return
        val summaries = sessions.map { it.toSessionSummary() }
        val active = mutableState.value.activeSessionId
        mutableState.update { current ->
            current.copy(
                sessions = summaries,
                activeSessionCount = summaries.count { it.lifecycleStatus == "RUNNING" },
            )
        }
        if (active.isNotBlank() && sessions.any { it.sessionId == active }) return
        val nextId = hintSessionId?.takeIf { id -> sessions.any { it.sessionId == id } }
            ?: sessions.firstOrNull()?.sessionId
        if (nextId != null) {
            runCatching { switchToSession(nextId) }.onFailure { Log.w(TAG, "auto-select failed: ${it.message}") }
        } else {
            mutableState.update { it.copy(activeSessionId = "", items = emptyList(), isRunning = false, activity = RunActivity.IDLE) }
        }
    }

    private suspend fun resyncActiveSession() {
        refreshSessions()
        val active = mutableState.value.activeSessionId.takeIf { it.isNotBlank() } ?: return
        runCatching { switchToSession(active) }.onFailure { Log.w(TAG, "session resync failed: ${it.message}") }
    }

    private suspend fun switchToSession(sessionId: String) {
        val previous = mutableState.value.activeSessionId
        if (previous.isNotBlank() && previous != sessionId) {
            runCatching { client.unsubscribe(previous) }
        }
        val read = client.readSession(SessionReadParams(sessionId))
        oldestSeqBySession.remove(sessionId)
        recordOldestSeq(sessionId, read.items)
        client.subscribe(sessionId, afterSeq = read.cursorSeq, focus = true)
        mutableState.update { it.withSessionRead(read) }
    }

    private suspend fun ensureActiveSession(): String {
        val current = mutableState.value.activeSessionId
        if (current.isNotBlank()) return current
        val created = client.createSession(SessionCreateParams())
        applyCreatedSession(created)
        return created.sessionId
    }

    private suspend fun applyCreatedSession(created: SessionSummaryDto) {
        val previous = mutableState.value.activeSessionId
        if (previous.isNotBlank() && previous != created.sessionId) {
            runCatching { client.unsubscribe(previous) }
        }
        client.subscribe(created.sessionId, focus = true)
        oldestSeqBySession.remove(created.sessionId)
        val summary = created.toSessionSummary()
        mutableState.update { current ->
            val sessions = listOf(summary) + current.sessions.filterNot { it.sessionId == created.sessionId }
            current.copy(
                sessions = sessions,
                activeSessionId = created.sessionId,
                items = emptyList(),
                threadHasOlder = current.threadHasOlder + (created.sessionId to false),
                isRunning = false,
                activity = RunActivity.IDLE,
                board = current.board.copy(activeSession = summary),
            )
        }
    }

    private fun prependOlderItems(sessionId: String, older: List<ConversationItem>, hasMore: Boolean) {
        mutableState.update { current ->
            if (current.activeSessionId != sessionId) return@update current
            val existingIds = current.items.mapTo(HashSet()) { it.id }
            val prepend = older.filterNot { it.id in existingIds }
            current.copy(
                items = prepend + current.items,
                threadHasOlder = current.threadHasOlder + (sessionId to hasMore),
            )
        }
    }

    private fun recordOldestSeq(sessionId: String, items: List<SessionItemDto>) {
        val minSeq = items.mapNotNull { it.metadata["seq"]?.toLongOrNull() }.minOrNull() ?: return
        val existing = oldestSeqBySession[sessionId]
        if (existing == null || minSeq < existing) oldestSeqBySession[sessionId] = minSeq
    }

    private fun <R> runRpc(
        label: String,
        onRefused: (JsonRpcException) -> Unit = {},
        onAnswer: (R) -> Unit = {},
        call: suspend () -> R,
    ) {
        main.launch {
            ready.await()
            val answer = try {
                call()
            } catch (refused: JsonRpcException) {
                Log.w(TAG, "$label refused: ${refused.message}")
                if (StorageFailures.isStorageRefusal(refused)) StorageFailures.show(app)
                onRefused(refused)
                return@launch
            }
            onAnswer(answer)
        }
    }

    private companion object {
        const val TAG = "FrontEndClient"
    }
}
