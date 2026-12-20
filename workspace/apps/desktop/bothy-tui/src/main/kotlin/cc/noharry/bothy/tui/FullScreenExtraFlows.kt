package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SteerOutcome
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/** Full-screen async handlers for `/steer`, `/fork`, `/plan`, and `/tasks`. */
internal class FullScreenExtraFlows(
    private val session: TuiClientSession,
    private val model: FullScreenTuiModel,
    private val scope: CoroutineScope,
    private val postUi: (() -> Unit) -> Unit,
) {
    fun handleSteerCommand(rawArg: String, activeTurnId: String?) {
        val msg = rawArg.trim()
        if (msg.isEmpty()) {
            model.appendNotice("Usage: /steer <message>", NoticeKind.INFO)
            return
        }
        if (!model.turnRunning) {
            model.appendNotice("No active turn to steer. Send your message normally to start a turn.", NoticeKind.INFO)
            return
        }
        scope.launch {
            runCatching { session.steerTurn(msg, turnId = activeTurnId) }
                .onSuccess { res ->
                    postUi { reportSteerOutcome(msg, res.outcome) }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Steer failed: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    fun launchForkSession(rawTitle: String) {
        scope.launch {
            runCatching { session.forkAndFocusSession(rawTitle.trim().takeIf { it.isNotEmpty() }) }
                .onSuccess { (summary, read) ->
                    postUi {
                        val effectiveTitle = summary.title?.takeIf { it.isNotBlank() } ?: rawTitle.trim().takeIf { it.isNotEmpty() }
                        model.resetSessionState(summary.sessionId, title = effectiveTitle)
                        model.clearTranscript()
                        read.items.forEach { item ->
                            if (item.kind == "user_message" || item.kind == "user_steer") item.text?.let(model::appendUserMessage)
                            else emitSessionItemCompleted(item, TuiTurnListener(model::onTraceEvent))
                        }
                        val label = effectiveTitle ?: summary.sessionId.take(8)
                        model.appendNotice("Forked session → $label (${summary.sessionId.take(8)}).", NoticeKind.OK)
                    }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Fork failed: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    fun handlePlanCommand(rawArg: String) {
        val target = parsePlanModeArg(rawArg, model.planMode)
        if (target == null) {
            model.appendNotice("Usage: /plan [on|off]", NoticeKind.INFO)
            return
        }
        scope.launch {
            runCatching {
                val updated = session.setConfigOption("planMode", JsonPrimitive(target))
                val ws = session.refreshWorkspaceStatus()
                updated to ws
            }.onSuccess { (updated, ws) ->
                postUi {
                    model.applyConfig(updated, updatePolicy = false)
                    model.applyWorkspaceStatus(ws)
                    model.planMode = ws?.planMode ?: updated.planMode
                    val msg = if (model.planMode) {
                        "Plan mode ON (read-only exploration & planning). Run /plan off to resume edits."
                    } else {
                        "Plan mode OFF (full edit & command tools restored)."
                    }
                    model.appendNotice(msg, NoticeKind.OK)
                }
            }.onFailure { err ->
                postUi { model.appendNotice("Plan mode update failed: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
            }
        }
    }

    fun handleTasksCommand(rawArg: String) {
        val tokens = rawArg.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val verb = tokens.firstOrNull()?.lowercase().orEmpty()
        if (verb == "kill" || verb == "stop") {
            val id = tokens.getOrNull(1)
            if (id.isNullOrBlank()) {
                model.appendNotice("Usage: /tasks | /tasks kill <processId>", NoticeKind.INFO)
                return
            }
            killProcess(id)
            return
        }
        val includeExited = verb != "running"
        scope.launch {
            runCatching { session.listDesktopProcesses(includeExited = includeExited) }
                .onSuccess { res ->
                    postUi {
                        model.appendInfoCard("Background Tasks (${res.processes.size})", model.buildTasksCardLines(res.processes))
                    }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Tasks error: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    fun handleCompactCommand(rawArg: String) {
        scope.launch {
            runCatching { session.compactSession(rawArg.trim().takeIf { it.isNotEmpty() }) }
                .onSuccess { res ->
                    postUi {
                        val msg = res.message.ifBlank {
                            if (res.compacted) "Compacted session context." else "No compaction needed."
                        }
                        model.appendNotice(msg, if (res.ok) NoticeKind.OK else NoticeKind.WARN)
                    }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Compact failed: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    fun handleSkillsCommand() {
        scope.launch {
            runCatching { session.listDesktopSkills(refresh = false).skills }
                .onSuccess { skills ->
                    postUi {
                        model.updateDiscoveredSkills(skills)
                        model.appendInfoCard("Skills (${skills.size})", model.buildSkillsCardLines(skills))
                    }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Skills error: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    fun handleReloadSkillsCommand() {
        scope.launch {
            runCatching { session.listDesktopSkills(refresh = true).skills }
                .onSuccess { skills ->
                    postUi {
                        model.updateDiscoveredSkills(skills)
                        model.appendNotice("Reloaded ${skills.size} skill(s) from disk.", NoticeKind.OK)
                    }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Reload skills failed: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    private fun killProcess(processId: String) {
        scope.launch {
            runCatching { session.killDesktopProcess(processId) }
                .onSuccess { res ->
                    postUi {
                        val detail = res.message.ifBlank {
                            if (res.ok) "Stopped process ${res.processId}." else "Could not stop ${res.processId} (${res.status})."
                        }
                        model.appendNotice(detail, if (res.ok) NoticeKind.OK else NoticeKind.WARN)
                    }
                }
                .onFailure { err ->
                    postUi { model.appendNotice("Kill failed: ${err.message ?: err::class.simpleName}", NoticeKind.ERROR) }
                }
        }
    }

    private fun reportSteerOutcome(msg: String, outcome: SteerOutcome) = when (outcome) {
        SteerOutcome.ACCEPTED -> {
            model.appendUserMessage("[steer] $msg")
            model.appendNotice("Steered active turn.", NoticeKind.OK)
        }
        SteerOutcome.DUPLICATE -> model.appendNotice("Steer message already queued.", NoticeKind.INFO)
        SteerOutcome.NOT_RUNNING -> model.appendNotice("Turn already finished; steering was not applied.", NoticeKind.WARN)
        SteerOutcome.REJECTED -> model.appendNotice("Steer rejected by server.", NoticeKind.WARN)
    }

    companion object {
        fun parsePlanModeArg(rawArg: String, current: Boolean): Boolean? = when (rawArg.trim().lowercase()) {
            "" -> !current
            "on", "true", "enable", "enabled", "1" -> true
            "off", "false", "disable", "disabled", "0" -> false
            else -> null
        }
    }
}

/**
 * Live child-agent session inspector subscribing via `session/subscribe(focus = false)` to receive
 * Channel A + Channel B streaming updates alongside the initial `session/read` snapshot.
 */
internal class TuiChildInspector(
    private val session: TuiClientSession,
    private val model: FullScreenTuiModel,
    private val scope: CoroutineScope,
    private val postUi: (() -> Unit) -> Unit,
) {
    private var activeSessionId: String? = null
    private var setupJob: Job? = null
    private var collectorJobs: List<Job> = emptyList()

    fun open(agent: TuiDockAgent) {
        stop()
        val childId = agent.sessionId
        activeSessionId = childId
        model.beginInspectAgent(agent)
        val itemKinds = ConcurrentHashMap<String, String>()
        collectorJobs = launchChildCollectors(childId, itemKinds)
        setupJob = scope.launch {
            val readRes = runCatching { session.client.readSession(SessionReadParams(childId, limit = 200)) }
            readRes.onSuccess { read ->
                read.items.forEach { itemKinds[it.itemId] = it.kind }
                postUi { model.applyInspectedSession(childId, read.items) }
                runCatching { session.client.subscribe(childId, afterSeq = read.cursorSeq, focus = false) }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                postUi { model.failInspectAgent(childId, err.message ?: err::class.simpleName ?: "Read failed") }
            }
        }
    }

    fun stop() {
        val prev = detach() ?: return
        if (prev != session.focusedSessionId) {
            scope.launch {
                withContext(NonCancellable) {
                    runCatching { session.client.unsubscribe(prev) }
                }
            }
        }
    }

    suspend fun close() {
        val prev = detach() ?: return
        if (prev != session.focusedSessionId) {
            withContext(NonCancellable) {
                runCatching { session.client.unsubscribe(prev) }
            }
        }
    }

    private fun detach(): String? {
        val prev = activeSessionId
        activeSessionId = null
        setupJob?.cancel(); setupJob = null
        collectorJobs.forEach { it.cancel() }; collectorJobs = emptyList()
        return prev
    }

    private fun launchChildCollectors(childId: String, itemKinds: ConcurrentHashMap<String, String>): List<Job> {
        val client = session.client
        return listOf(
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.ITEM_DELTA).collect { n ->
                    if (n.sessionId != childId) return@collect
                    val ev = mapItemDelta(itemKinds[n.itemId], n.itemId, n.text, n.attemptId)
                    postUi { model.applyInspectedTraceEvent(childId, ev) }
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.ITEM_STARTED).collect { n ->
                    if (n.sessionId != childId) return@collect
                    itemKinds[n.item.itemId] = n.item.kind
                    postUi { emitSessionItemStarted(n.item, TuiTurnListener { ev -> model.applyInspectedTraceEvent(childId, ev) }) }
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.ITEM_UPDATED).collect { n ->
                    if (n.sessionId == childId) itemKinds[n.item.itemId] = n.item.kind
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.ITEM_COMPLETED).collect { n ->
                    if (n.sessionId != childId) return@collect
                    itemKinds[n.item.itemId] = n.item.kind
                    postUi {
                        if (n.item.kind == "user_message" || n.item.kind == "user_steer") {
                            n.item.text?.takeIf { it.isNotBlank() }?.let { model.applyInspectedUserMessage(childId, n.item.itemId, it) }
                        } else {
                            emitSessionItemCompleted(n.item, TuiTurnListener { ev -> model.applyInspectedTraceEvent(childId, ev) })
                        }
                    }
                }
            },
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.ITEM_INVALIDATED).collect { n ->
                    if (n.sessionId != childId) return@collect
                    val ev = TuiTraceEvent.OutputInvalidated(n.turnId, n.attemptId, n.itemIds, n.reason)
                    postUi { model.applyInspectedTraceEvent(childId, ev) }
                }
            },
        )
    }
}
