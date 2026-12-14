package cc.noharry.agent.appserver.a2a
import android.content.Context
import android.util.Log
import cc.noharry.agent.a2a.A2aClient
import cc.noharry.agent.a2a.A2aPart
import cc.noharry.agent.a2a.A2aResult
import cc.noharry.agent.a2a.A2aTask
import cc.noharry.agent.a2a.A2aValue
import cc.noharry.agent.a2a.ExperimentalA2aClientApi
import cc.noharry.agent.a2a.RemoteAgentRef
import cc.noharry.agent.appserver.protocol.DELEGATION_TURN_LABEL
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.protocol.DelegationStep
import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.USER_TURN_LABEL
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.runtime.modelText
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/** A task handed to someone's own agent that answered "working": the device follows it until it settles. */
data class A2aDelegation(
    val agentLabel: String,
    val taskId: String,
    val instruction: String,
    val startedAtEpochMillis: Long,
    /** The A2A profile it went through, so following can resume after the app restarts; empty when unknown. */
    val profileId: String = "",
    val threadId: String? = null,
    val contextId: String? = null,
)

/** How following ended: the settled task, or why the device stopped following without one. */
@OptIn(ExperimentalA2aClientApi::class)
internal data class A2aFollowed(
    val task: A2aTask?,
    /** Why there is no settled task, in the model's words. */
    val problem: String? = null,
    /** The same for the screens to word ([DelegationView.ended]). */
    val why: Finding? = null,
)

/** A question the user has not answered yet; the delegation tool's description carries it to the next turn. */
data class A2aPendingQuestion(
    val agentLabel: String,
    val taskId: String,
    val question: String,
    val askedAtEpochMillis: Long,
)

/**
 * A settled delegation as one turn: [display] is what the transcript and the screens show, [model] what the agent reads
 * (what was asked, the card, the saved pictures, a question's task id).
 */
data class A2aReport(val display: String, val model: String, val taskId: String = "", val deliveryKey: String = "", val threadId: String? = null)

interface A2aDelegationSink {
    @OptIn(ExperimentalA2aClientApi::class)
    suspend fun track(delegation: A2aDelegation, client: A2aClient, remote: RemoteAgentRef)

    suspend fun answered(taskId: String) = Unit

    fun pendingQuestions(agentLabel: String): List<A2aPendingQuestion> = emptyList()

    /** Delegations to [agentLabel] still being worked on, oldest first. */
    fun inFlight(agentLabel: String): List<DelegationView> = emptyList()
}

/**
 * Follows delegated tasks in the background, outside any run, while the A2A plugin runs. A settled one becomes a
 * [A2aReport] after its pictures are saved, which the plugin hands the conversation as a spoken turn
 * ([cc.noharry.agent.appserver.server.PluginContext.deliver]). Only polls: the user's agent cannot reach the device.
 * [views] is rebuilt from host facts; open tasks and undelivered reports resume after a restart or plugin restart.
 */
internal object A2aDelegations : A2aDelegationSink {
    @OptIn(ExperimentalA2aClientApi::class)
    private class Host(val ctx: cc.noharry.agent.appserver.server.PluginContext) {
        val context = ctx.app
        val scope = CoroutineScope(SupervisorJob(ctx.scope.coroutineContext[Job]) + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "A2A background work failed (${error.javaClass.simpleName}).")
        })
        val journal = A2aJournal(ctx.facts)
        val lifecycle = Mutex()
        val presentation = Mutex()
        val updates = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val jobs = ConcurrentHashMap<String, Job>()
        val followers = ConcurrentHashMap<String, Pair<A2aClient, RemoteAgentRef>>()
        private val clients = LinkedHashSet<A2aClient>()
        @Volatile var following: AutoCloseable? = null
        @Volatile var state = A2aLogState()
        init { scope.coroutineContext[Job]!!.invokeOnCompletion {
            updates.close()
            following?.close()
            val closing = synchronized(clients) { clients.toList().also { clients.clear() } }
            closing.forEach { runCatching { it.close() } }
        }; scope.launch { for (signal in updates) {
            try { A2aDelegations.refreshView(this@Host) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { Log.w(TAG, "A2A view will retry (${failure.javaClass.simpleName})."); delay(1_000); updates.trySend(Unit) }
        } } }
        fun own(client: A2aClient): Boolean = synchronized(clients) {
            if (!scope.isActive) return@synchronized false
            clients += client
            true
        }
        fun release(client: A2aClient) { if (synchronized(clients) { clients.remove(client) }) runCatching { client.close() } }
        fun take(client: A2aClient): Boolean = synchronized(clients) { clients.remove(client) }
    }

    private val mutableViews = MutableStateFlow<List<DelegationView>>(emptyList())
    val views: StateFlow<List<DelegationView>> = mutableViews
    @Volatile private var host: Host? = null
    @Volatile private var activeContext: cc.noharry.agent.appserver.server.PluginContext? = null

    @Synchronized
    fun start(ctx: cc.noharry.agent.appserver.server.PluginContext) {
        stop()
        activeContext = ctx
        val owned = Host(ctx)
        host = owned
        owned.scope.launch { initialize(owned) }
    }

    private suspend fun initialize(owned: Host) {
        while (owned.scope.isActive && host === owned) {
            try {
                // The journal is on the host stream alone: no conversation is read for it.
                if (owned.following == null) owned.following = owned.journal.view.followHost { owned.updates.trySend(Unit) }
                refreshView(owned)
                owned.ready.complete(Unit)
                resume(owned)
                return
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                owned.ready.cancel(cancelled)
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "A2A journal initialization will retry (${failure.javaClass.simpleName}).")
                delay(1_000)
            }
        }
    }

    /** Stop releases every task/closure; facts and P12 retain any report not yet delivered. */
    @Synchronized
    fun stop() {
        val previous = host
        host = null
        activeContext = null
        previous?.scope?.coroutineContext?.get(Job)?.cancel()
        mutableViews.value = emptyList()
    }

    @Synchronized
    fun clear() {
        val previous = host
        host = null
        previous?.scope?.coroutineContext?.get(Job)?.cancel()
        mutableViews.value = emptyList()
    }

    override fun pendingQuestions(agentLabel: String): List<A2aPendingQuestion> =
        host?.state?.questions(agentLabel, System.currentTimeMillis()).orEmpty()

    override fun inFlight(agentLabel: String): List<DelegationView> = host?.state?.entries?.values.orEmpty()
        .filter { it.open && it.delegation.agentLabel == agentLabel }.map { it.view }.sortedBy { it.startedAtEpochMillis }

    @OptIn(ExperimentalA2aClientApi::class)
    override suspend fun track(delegation: A2aDelegation, client: A2aClient, remote: RemoteAgentRef) {
        val owned = synchronized(this) {
            host ?: run { start(checkNotNull(activeContext) { "The A2A plugin is stopped." }); checkNotNull(host) }
        }
        inLifetime(owned) {
        awaitDelegationStartup(owned.ready)
        owned.lifecycle.withLock {
        check(host === owned && owned.scope.isActive) { "The A2A plugin is stopped." }
        owned.jobs.remove(delegation.taskId)?.cancelAndJoin()
        val entry = owned.journal.delegated(delegation)
        owned.journal.answered(delegation.taskId)
        val followed = delegation.copy(instruction = entry.delegation.instruction,
            threadId = entry.delegation.threadId, contextId = entry.delegation.contextId)
        val view = entry.view.copy(stage = DelegationStage.DELIVERED, startedAtEpochMillis = followed.startedAtEpochMillis,
            statusText = "", outcome = null, said = "", steps = emptyList(), ended = null)
        owned.journal.state(delegation.taskId, view, open = true)
        refreshView(owned)
        launchFollower(owned, followed, client, remote)
        }
        }
    }

    override suspend fun answered(taskId: String) {
        val owned = host ?: return
        inLifetime(owned) {
            awaitDelegationStartup(owned.ready)
            owned.journal.answered(taskId)
            refreshView(owned)
        }
    }

    /** Clear/stop cancel the operation as well as its followers; when the caller is still active, plugin stop reports a normal error rather than aborting the turn. */
    private suspend fun <T> inLifetime(owned: Host, block: suspend () -> T): T {
        val caller = kotlinx.coroutines.currentCoroutineContext()
        caller.ensureActive()
        val operation = owned.scope.async(caller.minusKey(Job)) {
            check(host === owned && owned.scope.isActive) { "The A2A plugin is stopped." }
            block()
        }
        try {
            return operation.await()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            caller.ensureActive()
            throw IllegalStateException("The A2A plugin is stopped.", cancelled)
        } finally {
            operation.cancel()
        }
    }

    @OptIn(ExperimentalA2aClientApi::class)
    fun cancel(taskId: String) {
        val owned = host ?: return
        owned.scope.launch {
            try {
            awaitDelegationStartup(owned.ready)
            owned.lifecycle.withLock {
            val follower = owned.followers.remove(taskId)
            val closeAfter = follower?.let { owned.take(it.first) } == true
            try {
            owned.jobs.remove(taskId)?.cancelAndJoin()
            follower?.let { (client, remote) -> runCatching { client.cancelTask(remote, taskId) } }
            } finally { if (closeAfter) follower?.first?.let { runCatching { it.close() } } }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (host !== owned) return@withLock
            val entry = owned.journal.read().entries[taskId] ?: return@withLock
            owned.journal.state(taskId, entry.view.copy(stage = DelegationStage.CANCELLED,
                outcome = modelText("已停止跟踪", "No longer followed"), ended = finding(FindingCode.A2A_STOPPED),
                updatedAtEpochMillis = System.currentTimeMillis()), open = false)
            refreshView(owned)
            }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { Log.w(TAG, "A2A cancellation failed (${failure.javaClass.simpleName}).") }
        }
    }

    /** P12's done record, rather than a process callback, owns the final stage after a restart too. */
    fun markDelivered(taskId: String) {
        val owned = host ?: return
        owned.updates.trySend(Unit)
    }

    @OptIn(ExperimentalA2aClientApi::class)
    private fun launchFollower(owned: Host, delegation: A2aDelegation, client: A2aClient, remote: RemoteAgentRef) {
        if (host !== owned || !owned.scope.isActive) return
        val job = owned.scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                var result: A2aFollowed? = null
                while (isActive) {
                    try {
                        if (result == null) result = followDelegation(delegation, onPoll = { polled(owned, delegation.taskId, it) }) {
                            client.getTask(remote, delegation.taskId)
                        }
                        settle(owned, delegation, requireNotNull(result), remote)
                        break
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Log.w(TAG, "A2A report will retry (${failure.javaClass.simpleName}).")
                        delay(1_000)
                    }
                }
            } finally {
                owned.jobs.remove(delegation.taskId, kotlinx.coroutines.currentCoroutineContext()[Job])
                owned.followers.remove(delegation.taskId, client to remote)
                owned.release(client)
            }
        }
        val previous = owned.jobs.putIfAbsent(delegation.taskId, job)
        if (previous != null && (!previous.isCompleted || !owned.jobs.replace(delegation.taskId, previous, job))) {
            job.cancel(); owned.release(client); return
        }
        owned.followers[delegation.taskId] = client to remote
        job.start()
    }

    @OptIn(ExperimentalA2aClientApi::class)
    private suspend fun settle(owned: Host, delegation: A2aDelegation, followed: A2aFollowed, remote: RemoteAgentRef?) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (host !== owned) return
        val parts = followed.task?.let(::reportParts)
        val pictures = if (remote == null) emptyList() else fetchReportPictures(owned.context, remote,
            parts?.pictures.orEmpty(), facts = owned.ctx.facts)
        val report = delegationReport(delegation, followed, pictures)
        val entry = owned.journal.read().entries[delegation.taskId] ?: return
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (host !== owned) return
        val stage = followed.task?.status.reportedStage()
        val kind = when (stage) { DelegationStage.DONE -> "DONE"; DelegationStage.ASKING -> "ASKING"; DelegationStage.LOST -> "LOST"; else -> "FAILED" }
        val view = entry.view.copy(stage = DelegationStage.REPORTING, outcome = report.display,
            statusText = parts?.text.orEmpty(), said = parts?.text.orEmpty(), ended = followed.why,
            updatedAtEpochMillis = System.currentTimeMillis(),
            steps = if (stage == DelegationStage.DONE) entry.view.steps.map { it.copy(status = "done") } else entry.view.steps)
        val logged = owned.journal.report(delegation.taskId, kind, report, view, stage, parts?.text.orEmpty(), pictures.mapNotNull { it.sha256 })
        refreshView(owned)
        if (host === owned && owned.scope.isActive) owned.ctx.deliver(logged.report.toDelivery(owned.context))
    }

    @OptIn(ExperimentalA2aClientApi::class)
    private suspend fun polled(owned: Host, taskId: String, task: A2aTask) {
        if (task.status in SETTLED || host !== owned) return
        val previous = owned.journal.read().entries[taskId]?.view ?: return
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        if (host !== owned) return
        val progress = relayProgress(task)
        owned.journal.state(taskId, previous.copy(stage = progress.stage,
            statusText = task.statusMessage?.parts.orEmpty().text().ifBlank { previous.statusText },
            steps = progress.steps.ifEmpty { previous.steps }, updatedAtEpochMillis = System.currentTimeMillis()), open = true)
        refreshView(owned)
    }

    private fun publish(owned: Host, state: A2aLogState) {
        if (host !== owned) return
        owned.state = state
        val cutoff = System.currentTimeMillis() - SETTLED_KEPT_MS
        mutableViews.value = state.entries.values.map { it.view }.filter { !it.stage.settled || it.updatedAtEpochMillis >= cutoff }
            .sortedBy { it.startedAtEpochMillis }.takeLast(MAX_VIEWS)
    }

    private suspend fun refreshView(owned: Host) = owned.presentation.withLock { publish(owned, owned.journal.read()) }

    @OptIn(ExperimentalA2aClientApi::class)
    private suspend fun resume(owned: Host) {
        val state = owned.journal.read()
        state.reports.values.forEach { if (host === owned) owned.ctx.deliver(it.report.toDelivery(owned.context)) }
        val config = A2aModuleConfig.load(owned.context)
        state.entries.values.filter { it.open }.forEach { saved -> owned.lifecycle.withLock {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (host !== owned) return
            val entry = owned.journal.read().entries[saved.delegation.taskId] ?: return@withLock
            if (!entry.open || owned.jobs[entry.delegation.taskId]?.isActive == true) return@withLock
            val d = entry.delegation.copy(startedAtEpochMillis = entry.view.startedAtEpochMillis)
            val profile = config.state.profiles.firstOrNull { it.id == d.profileId }
            val client = profile?.let { runCatching { config.createClient(it.id) }.getOrNull() }
            if (profile == null || client == null) {
                settle(owned, d, A2aFollowed(null, "The agent's settings are gone.", finding(FindingCode.A2A_LOST_SETTINGS, d.agentLabel)), null)
            } else if (owned.own(client)) launchFollower(owned, d, client, RemoteAgentRef(id = profile.id, endpoint = URI(profile.endpoint)))
            else client.close()
        } }
    }
}

/** A damaged store cannot hold a foreground tool indefinitely while initialization retries; timeout surfaces as a normal error, not a turn cancellation. */
internal suspend fun awaitDelegationStartup(ready: kotlinx.coroutines.Deferred<Unit>, timeoutMillis: Long = 30_000) {
    kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) { ready.await() }
        ?: throw IllegalStateException("The A2A journal did not start within ${timeoutMillis}ms.")
}

@OptIn(ExperimentalA2aClientApi::class)
private fun A2aTask.Status?.reportedStage(): DelegationStage = when (this) {
    A2aTask.Status.COMPLETED -> DelegationStage.DONE
    A2aTask.Status.INPUT_REQUIRED -> DelegationStage.ASKING
    A2aTask.Status.CANCELLED -> DelegationStage.CANCELLED
    A2aTask.Status.REJECTED -> DelegationStage.REJECTED
    null -> DelegationStage.LOST
    else -> DelegationStage.FAILED
}

/** Where the relay says the open round stands, and the bot's step list, from the status message's data part. */
data class RelayProgress(val stage: DelegationStage, val steps: List<DelegationStep>)

@OptIn(ExperimentalA2aClientApi::class)
internal fun relayProgress(task: A2aTask): RelayProgress {
    val relay = task.statusMessage?.parts.orEmpty().filterIsInstance<A2aPart.Data>()
        .firstNotNullOfOrNull { ((it.value as? A2aValue.ObjectValue)?.values?.get("relay")) as? A2aValue.ObjectValue }?.values.orEmpty()
    val stage = when ((relay["stage"] as? A2aValue.StringValue)?.value) {
        "stalled" -> DelegationStage.STALLED
        "started" -> DelegationStage.STARTED
        "working" -> DelegationStage.WORKING
        else -> DelegationStage.DELIVERED
    }
    val steps = (relay["steps"] as? A2aValue.ListValue)?.values.orEmpty().mapNotNull { step ->
        val fields = (step as? A2aValue.ObjectValue)?.values ?: return@mapNotNull null
        val title = (fields["title"] as? A2aValue.StringValue)?.value?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        DelegationStep(title, (fields["status"] as? A2aValue.StringValue)?.value ?: "todo")
    }
    return RelayProgress(stage, steps)
}

private fun JsonObject.string(name: String): String = (this[name] as? JsonPrimitive)?.contentOrNull.orEmpty()

/**
 * Polls [getTask] until the task completes, fails, is canceled or asks something. Gives up after [FOLLOW_LIMIT_MS] or
 * [MAX_POLL_FAILURES] failed polls in a row and says why; never guesses success.
 */
@OptIn(ExperimentalA2aClientApi::class)
internal suspend fun followDelegation(
    delegation: A2aDelegation,
    now: () -> Long = System::currentTimeMillis,
    pause: suspend (Long) -> Unit = { delay(it) },
    /** Each answer while the task is still open, for its progress. */
    onPoll: suspend (A2aTask) -> Unit = {},
    getTask: suspend () -> A2aResult<A2aTask>,
): A2aFollowed {
    var failures = 0
    while (true) {
        val elapsed = now() - delegation.startedAtEpochMillis
        if (elapsed >= FOLLOW_LIMIT_MS) {
            val minutes = FOLLOW_LIMIT_MS / 60_000
            return A2aFollowed(
                null,
                modelText("过了 $minutes 分钟还没有结果，这里已停止跟踪", "no result after $minutes minutes, so it is no longer followed here"),
                finding(FindingCode.A2A_TIMED_OUT, minutes),
            )
        }
        pause(delegationPollMillis(elapsed))
        when (val result = getTask()) {
            is A2aResult.Success -> {
                failures = 0
                if (result.value.status in SETTLED) return A2aFollowed(result.value)
                onPoll(result.value)
            }
            is A2aResult.Failure -> if (++failures >= MAX_POLL_FAILURES) {
                return A2aFollowed(
                    null,
                    modelText(
                        "连续 $MAX_POLL_FAILURES 次查不到进度（${result.error.reason}）",
                        "its progress could not be read $MAX_POLL_FAILURES times in a row (${result.error.reason})",
                    ),
                    finding(FindingCode.A2A_UNREADABLE, MAX_POLL_FAILURES, result.error.reason),
                )
            }
        }
    }
}

/** Every 3 s for the first minute, every 6 s up to five minutes, then every 15 s. */
internal fun delegationPollMillis(elapsedMillis: Long): Long = when {
    elapsedMillis < 60_000 -> 3_000
    elapsedMillis < 300_000 -> 6_000
    else -> 15_000
}

/** What a settled round carries: its spoken text, the card to show, other data, and relay paths of its pictures. */
data class A2aReportParts(
    val text: String,
    val card: String?,
    val details: String?,
    val pictures: List<Pair<String, String>>,
)

/** The round's result artifact, else the status message; `data.card` and `data.images` are taken apart. */
@OptIn(ExperimentalA2aClientApi::class)
internal fun reportParts(task: A2aTask): A2aReportParts {
    val artifact = task.artifacts.lastOrNull()?.parts.orEmpty()
    val text = artifact.text().ifBlank { task.statusMessage?.parts.orEmpty().text() }
    val data = artifact.filterIsInstance<A2aPart.Data>().firstOrNull()?.value as? A2aValue.ObjectValue
    val values = data?.values.orEmpty()
    val card = (values[DATA_CARD] as? A2aValue.ObjectValue)?.toJson()?.toString()?.clipped(MAX_CARD_CHARS)
    val details = JsonObject(values.filterKeys { it !in STRUCTURED_KEYS }.mapValues { it.value.toJson() })
        .takeIf { it.isNotEmpty() }?.toString()?.clipped(MAX_DATA_CHARS)
    val pictures = (values[DATA_IMAGES] as? A2aValue.ListValue)?.values.orEmpty().mapNotNull { image ->
        val fields = (image as? A2aValue.ObjectValue)?.values ?: return@mapNotNull null
        val path = (fields["path"] as? A2aValue.StringValue)?.value ?: return@mapNotNull null
        path to ((fields["caption"] as? A2aValue.StringValue)?.value.orEmpty())
    }
    return A2aReportParts(text, card, details, pictures)
}

/** One settled delegation as a turn the model reads as a background report, never as a user request. */
@OptIn(ExperimentalA2aClientApi::class)
internal fun delegationReport(
    delegation: A2aDelegation,
    followed: A2aFollowed,
    pictures: List<A2aReportPicture> = emptyList(),
): A2aReport {
    val agent = delegation.agentLabel
    val asked = modelText("「${delegation.instruction.shortened()}」", "\"${delegation.instruction.shortened()}\"")
    val parts = followed.task?.let(::reportParts)
    val said = parts?.text.orEmpty().ifBlank { modelText("（没有附带说明）", "(no note attached)") }
    val problem = modelText("处理${asked}时，${followed.problem ?: "状态不明"}。", "Handling $asked: ${followed.problem ?: "its state is unknown"}.")
    val (marks, lead) = when (followed.task?.status) {
        A2aTask.Status.COMPLETED -> REPORT_MARKS to modelText("$agent 完成了$asked：$said", "$agent finished $asked: $said")
        A2aTask.Status.INPUT_REQUIRED -> QUESTION_MARKS to modelText(
            "$agent 关于${asked}问：$said（用户回答后，用 $agent 的 a2a_message_send 带 taskId=${delegation.taskId} 把回答发回去）",
            "$agent asks about $asked: $said (once the user answers, send the answer back with $agent's a2a_message_send and " +
                "taskId=${delegation.taskId})",
        )
        A2aTask.Status.CANCELLED -> FAILURE_MARKS to modelText("$agent 那边取消了$asked：$said", "$agent cancelled $asked on its side: $said")
        A2aTask.Status.FAILED -> FAILURE_MARKS to modelText("$agent 没能完成$asked：$said", "$agent could not finish $asked: $said")
        // An answer that it cannot proceed: not done, but no failure.
        A2aTask.Status.REJECTED -> REPORT_MARKS to modelText("$agent 没有完成$asked，它无法继续：$said", "$agent did not do $asked; it cannot proceed: $said")
        else -> FAILURE_MARKS to modelText("$agent $problem", "$agent: $problem")
    }
    val mark = modelText(marks.first, marks.second + " ")
    val extras = listOfNotNull(
        parts?.card?.let { modelText("卡片：", "Card: ") + it },
        pictures.takeIf { it.isNotEmpty() }?.joinToString(modelText("、", ", "), prefix = modelText("图片：", "Pictures: ")) { picture ->
            picture.reference + picture.caption.takeIf(String::isNotEmpty)?.let { modelText("（$it）", " ($it)") }.orEmpty()
        },
        parts?.details?.let { modelText("详细：", "Details: ") + it },
    )
    val shown = if (followed.task == null) problem else said
    return A2aReport(
        display = mark + agent + modelText("：", ": ") + shown,
        model = (listOf(mark + lead) + extras).joinToString("\n"),
        taskId = delegation.taskId,
    )
}

/** A turn opened by a delegation report rather than by the user, in either language's marks. */
internal fun String.isDelegationReport(): Boolean =
    listOf(REPORT_MARKS, QUESTION_MARKS, FAILURE_MARKS).any { (chinese, english) -> startsWith(chinese) || startsWith(english) }

/** The three marks as the bridge's tool tells the model, in the persona's language. */
internal fun delegationMarks(): String =
    listOf(REPORT_MARKS, QUESTION_MARKS, FAILURE_MARKS).joinToString("/") { (chinese, english) -> modelText(chinese, english) }

/** Who opened a turn, for its header: the user, or a delegated agent reporting back. */
internal fun turnLabel(text: String): String = if (text.isDelegationReport()) DELEGATION_TURN_LABEL else USER_TURN_LABEL

@OptIn(ExperimentalA2aClientApi::class)
private fun List<A2aPart>.text(): String = filterIsInstance<A2aPart.Text>().joinToString("\n") { it.text }.trim()

@OptIn(ExperimentalA2aClientApi::class)
private fun A2aValue.toJson(): JsonElement = when (this) {
    A2aValue.Null -> JsonNull
    is A2aValue.BooleanValue -> JsonPrimitive(value)
    is A2aValue.NumberValue -> if (value % 1.0 == 0.0 && kotlin.math.abs(value) < 1e15) JsonPrimitive(value.toLong()) else JsonPrimitive(value)
    is A2aValue.StringValue -> JsonPrimitive(value)
    is A2aValue.ListValue -> JsonArray(values.map { it.toJson() })
    is A2aValue.ObjectValue -> JsonObject(values.mapValues { it.value.toJson() })
}

private fun String.clipped(limit: Int): String = if (length > limit) take(limit) + "…" else this

private fun String.shortened(): String = trim().replace(Regex("\\s+"), " ").clipped(MAX_INSTRUCTION_CHARS)

@OptIn(ExperimentalA2aClientApi::class)
private val SETTLED = setOf(
    A2aTask.Status.COMPLETED, A2aTask.Status.FAILED, A2aTask.Status.REJECTED, A2aTask.Status.CANCELLED,
    A2aTask.Status.INPUT_REQUIRED,
)

internal const val FOLLOW_LIMIT_MS = 30 * 60_000L
internal const val MAX_POLL_FAILURES = 5
/** A report's first words, Chinese and English: what the model and the turn's header tell it by. */
private val REPORT_MARKS = "【委托回报】" to "[Delegation report]"
private val QUESTION_MARKS = "【委托追问】" to "[Delegation question]"
private val FAILURE_MARKS = "【委托失败】" to "[Delegation failed]"
private const val QUESTION_TTL_MS = 30 * 60_000L
private const val MAX_INSTRUCTION_CHARS = 40
private const val MAX_DATA_CHARS = 300
private const val MAX_CARD_CHARS = 1_200
private const val DATA_CARD = "card"
private const val DATA_IMAGES = "images"
private val STRUCTURED_KEYS = setOf(DATA_CARD, DATA_IMAGES, "images_failed")
private const val TAG = "DebugA2aDelegation"
private const val SETTLED_KEPT_MS = 30 * 60_000L
private const val MAX_VIEWS = 12
