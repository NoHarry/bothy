package cc.noharry.bothy.server.voice.realtime

import android.content.Context
import cc.noharry.agent.appserver.protocol.view.label
import cc.noharry.bothy.protocol.BothyState
import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.TranscriptRole
import cc.noharry.bothy.protocol.isTurnStart
import cc.noharry.bothy.server.server.ServerLink
import cc.noharry.bothy.server.voice.VoiceLog
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ask_xiaobo calls waiting for a run's reply now: that reply goes back as their tool result. A result while none waits
 * (past the wait, a report, a plan) is told to the conversation instead ([RealtimeVoice.tellLate]).
 */
internal object RealtimeWaits {
    private val count = AtomicInteger()
    val waiting: Boolean get() = count.get() > 0
    /** A run's result that came while a call waited: its own reply, unless the wait ran out first. */
    private val held = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun begin() {
        count.incrementAndGet()
    }

    fun end() {
        if (count.decrementAndGet() == 0) held.clear()
    }

    /** A result for the waiting call ([RunSpeech]): taken by it if its wait runs out before the reply reaches it. */
    fun hold(runId: String, reply: String) {
        held[runId] = reply
    }

    /** All waiters for this run see its terminal reply; the last wait's end drops the process cache. */
    fun replyFor(runId: String?): String? = runId?.let(held::get)
}

/** Serializes only the heard -> run-started handoff so simultaneous ask_xiaobo calls never cancel each other before starting. */
private val realtimeStartMutex = Mutex()

/** 小博 in the console's session: [request] goes in as a spoken turn (or joins the run in progress), its reply comes back. */
internal fun localRealtimeAgent(context: Context) = RealtimeAgent { request, replyWithinMillis, threadId ->
    // Main, not Main.immediate: the wait resumes after the listeners have been told, not inside that loop.
    withContext(Dispatchers.Main) {
        if (threadId != null && ServerLink.currentThread() != threadId) {
            cc.noharry.bothy.server.voice.VoiceController.showNotice("对话已切换，刚才的语音请求未启动，请在当前对话再说一次。")
            return@withContext "对话已切换，没有启动这件事，请用户在当前对话再说一次。"
        }
        val waitingRun = RealtimeRunReply(armed = false)
        val reply = waitingRun.reply
        val started = waitingRun.started
        val detach = ServerLink.turns.watch(waitingRun::observe)
        RealtimeWaits.begin()
        try {
            // D9 / B4: UI and model receive the exact same explicit ask_xiaobo request — no hidden attached context.
            val startTimedOut = realtimeStartMutex.withLock {
                if (threadId != null && ServerLink.currentThread() != threadId) {
                    cc.noharry.bothy.server.voice.VoiceController.showNotice("对话已切换，刚才的语音请求未启动，请在当前对话再说一次。")
                    return@withContext "对话已切换，没有启动这件事，请用户在当前对话再说一次。"
                }
                waitingRun.arm()
                ServerLink.speech.heard(request, forRun = request, modelText = request, onNewTurn = waitingRun::expectNewTurn)
                withTimeoutOrNull(AGENT_START_MILLIS) { started.await() } == null
            }
            when {
                startTimedOut -> startTimeoutReply(waitingRun)
                // Past the wait the answer comes later, through tellLate; unless the run's result came just as it ended.
                else -> withTimeoutOrNull(replyWithinMillis) { reply.await() } ?: RealtimeWaits.replyFor(waitingRun.runId)
                    ?: if (loadRealtimeConfig(context).lateSpeech) REALTIME_STILL_WORKING else REALTIME_STILL_WORKING_SHOWN
            }
        } finally {
            RealtimeWaits.end()
            detach()
        }
    }
}

private fun startTimeoutReply(waitingRun: RealtimeRunReply): String {
    val last = waitingRun.seen
    last?.let { VoiceLog.i(LOCAL_AGENT_TAG, "ask_xiaobo did not start within ${AGENT_START_MILLIS}ms: ${it.notTakenUp()}") }
    RealtimeWaits.replyFor(waitingRun.runId)?.let { return it }
    val notStarted = last != null && !last.isRunning && waitingRun.runId == null
    if (notStarted) {
        val statusHint = last.runtimeStatus.takeIf { it.isNotBlank() }
        val notice = statusHint?.let { "小博暂时无法启动：$it" }
            ?: "小博当前忙碌或未就绪，刚才的请求未启动，请查看屏幕后重试。"
        cc.noharry.bothy.server.voice.VoiceController.showNotice(notice)
        return "小博当前忙碌或未就绪，刚才的请求没有启动（${statusHint ?: "请查看屏幕状态"}），请告诉用户查看屏幕后再试。"
    }
    cc.noharry.bothy.server.voice.VoiceController.showNotice("小博响应较慢，请求已提交，请查看屏幕进展，无需重复发送。")
    return "小博正在启动处理，请求已提交，结果稍后会显示在屏幕上，请用户稍等或查看屏幕，不要让用户重复再说一次。"
}

/** The actual completion consumer, bound to the run that the realtime request joined. */
internal class RealtimeRunReply(private var armed: Boolean = true) {
    val reply = CompletableDeferred<String>()
    val started = CompletableDeferred<Unit>()
    @Volatile
    var runId: String? = null
        private set
    @Volatile
    var seen: BothyState? = null
        private set
    private var ignoredRunId: String? = null
    private var startHeaderId: Long? = null

    @Synchronized
    fun arm() {
        armed = true
        seen?.let(::observe)
    }

    @Synchronized
    fun expectNewTurn() {
        val stale = runId ?: seen?.visibleRunId()
        if (stale != null) ignoredRunId = stale
        runId = null
        startHeaderId = null
    }

    @Synchronized
    fun observe(ui: BothyState) {
        seen = ui
        if (!armed) return
        val visibleRun = ui.visibleRunId()
        if (visibleRun != null && visibleRun == ignoredRunId) return
        if (ui.isRunning) {
            if (runId == null) runId = visibleRun
            if (runId == visibleRun && runId != null) {
                if (startHeaderId == null) startHeaderId = ui.items.lastOrNull { it.isTurnStart }?.id
                started.complete(Unit)
            }
        } else if (started.isCompleted && runId == visibleRun) {
            val resolved = RealtimeWaits.replyFor(runId) ?: ui.latestLocalReply(runId, startHeaderId)
            // Ignore a mid-transition snapshot where isRunning dropped before transcript/lastRun settled.
            if (ui.lastRun == null && resolved == "Running") return
            reply.complete(resolved)
        }
    }

    private fun BothyState.visibleRunId(): String? =
        currentRequest?.requestId ?: runtimeDemo.runId.takeIf { it.isNotBlank() }
}

/** The console as an ask_xiaobo that never started saw it last: its session, status and request length (no speech text, S-B5). */
internal fun BothyState.notTakenUp(): String =
    "session=$activeSessionId running=$isRunning status=${runtimeStatus.take(80)} summary=${lastRun?.label().orEmpty()} " +
        "requestChars=${currentRequest?.text?.length ?: 0}"

/**
 * The run's reply, else its summary or status: strictly within [turnStartId]'s own turn slice (or [turnId] / latest
 * logical turn when omitted) — never falls back to an earlier turn's stale assistant reply.
 */
internal fun BothyState.latestLocalReply(turnId: String? = null, turnStartId: Long? = null): String {
    val byTurn = turnId?.takeIf(String::isNotBlank)?.let { id ->
        items.filterIsInstance<ConversationItem.MessageItem>()
            .lastOrNull { it.role == TranscriptRole.ASSISTANT && it.turnId == id }?.content
    }
    if (!byTurn.isNullOrBlank()) return byTurn
    val startIndex = turnStartId?.let { id -> items.indexOfLast { it.id == id && it.isTurnStart } }
        ?.takeIf { it >= 0 }
        ?: items.indexOfLast { it.isTurnStart }
    val endIndex = if (startIndex >= 0) {
        items.indices.firstOrNull { it > startIndex && items[it].isTurnStart } ?: items.size
    } else items.size
    val turnReply = items.subList(startIndex + 1, endIndex).filterIsInstance<ConversationItem.MessageItem>()
        .lastOrNull { it.role == TranscriptRole.ASSISTANT }?.content
    return turnReply?.takeIf(String::isNotBlank)
        ?: lastRun?.label()
        ?: runtimeStatus
}

/**
 * The result for [callId] among [pending] (oldest first). A later call made while it waited joined the same run (an
 * addition steered into it, owner's bench 2026-10-13: 「导航到深圳北站…」 then 「最后目的地找一个肯德基」), so both end
 * together: the earlier one only says so and the latest carries 小博's reply, which the model then says once.
 */
internal fun realtimeToolAnswer(callId: String, pending: List<String>, reply: String): String =
    if (pending.indexOf(callId) in 0 until pending.lastIndex) REALTIME_MERGED_RESULT else realtimeToolResult(reply)

/** What the model gets back from 小博: plain text without markdown marks, at most [MAX_TOOL_RESULT_CHARS]. */
internal fun realtimeToolResult(reply: String): String =
    reply.replace(MARKDOWN_MARKS, "").replace(BLANK_RUNS, " ").trim().ifEmpty { "小博办完了，没有说明。" }.take(MAX_TOOL_RESULT_CHARS)

private const val LOCAL_AGENT_TAG = "DebugRealtime"
private const val AGENT_START_MILLIS = 8_000L
/** What the model says when 小博 needs longer; 小博 tells the result itself when done ([RealtimeVoice.tellLate]). */
private const val REALTIME_STILL_WORKING = "小博还在办，办好了会自己告诉用户。现在用一句话请用户稍等，不要说结果。"
/** The same without 补播报: the result only shows on the screen (as before 2026-10-20). */
private const val REALTIME_STILL_WORKING_SHOWN = "小博还在办，结果稍后会显示在屏幕上。现在用一句话告诉用户，不要说结果。"
private const val MAX_TOOL_RESULT_CHARS = 800
internal const val REALTIME_MERGED_RESULT = "这件事和用户后来补充的要求已经合并成一件交给小博办，结果在下一条工具结果里，这条不用单独回复。"
private val MARKDOWN_MARKS = Regex("[*#`>|]")
private val BLANK_RUNS = Regex("\\s+")
