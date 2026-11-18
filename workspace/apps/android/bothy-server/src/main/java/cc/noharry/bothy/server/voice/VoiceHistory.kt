@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.content.Context
import android.content.SharedPreferences
import cc.noharry.agent.ThreadEvent
import cc.noharry.agent.appserver.server.PluginContext
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import cc.noharry.bothy.voice.VoiceHandOver
import cc.noharry.bothy.voice.VoiceJudgment
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only accepted speech and actual playback reach the log. Audio and partial/side speech never enter this sink. */
internal object VoiceHistory {
    @Volatile private var plugin: PluginContext? = null
    @Volatile private var enabled = true
    private val runs = LinkedHashMap<String, String>()
    private val kinds = LinkedHashMap<String, String>()
    private val scopedKind = ThreadLocal<String?>()
    private val lines = LinkedHashMap<String, PlayedLine>()
    private val lock = Any()
    private var generation = 0L

    fun attach(ctx: PluginContext) {
        val app = ctx.app
        ctx.redact {
            listOf(loadDashscopeKey(app), loadJevKey(app), cc.noharry.bothy.server.voice.tts.loadTtsKey(app),
                cc.noharry.bothy.server.voice.tts.loadDoubaoTtsKey(app), cc.noharry.bothy.server.voice.realtime.realtimeKey(app))
                .filter(String::isNotBlank)
        }
        val prefs = ctx.app.getSharedPreferences("debug_voice", Context.MODE_PRIVATE)
        fun refresh() {
            enabled = prefs.getBoolean("keep_voice_history", true)
            if (!enabled) synchronized(lock) { lines.clear() }
        }
        refresh()
        synchronized(lock) {
            generation++
            plugin = ctx
            lines.clear()
            runs.clear()
            kinds.clear()
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "keep_voice_history") refresh() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        val subscription = ctx.facts.projection(SpokenSeqProjection(ctx.facts.namespace)).follow { thread, state -> resolved(thread, state) }
        ctx.onStop {
            subscription.close()
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            synchronized(lock) {
                if (plugin === ctx) {
                    generation++
                    plugin = null
                    lines.clear(); runs.clear(); kinds.clear()
                }
            }
        }
    }

    fun observe(event: ThreadEvent) {
        if (event is ThreadEvent.TurnStarted) bind(event.turnId, event.threadId)
    }

    fun bind(turn: String, thread: String) = synchronized(lock) {
        runs[turn] = thread
        while (runs.size > MAX_RUNS) runs.remove(runs.keys.first())
    }

    fun markLate(turn: String) = synchronized(lock) {
        kinds[turn] = "LATE"
        while (kinds.size > MAX_RUNS) kinds.remove(kinds.keys.first())
    }

    fun takeKind(turn: String?, default: String): String = synchronized(lock) {
        val recorded = kinds.remove(turn)
        scopedKind.get() ?: recorded ?: default
    }

    fun withKind(kind: String, speak: () -> Unit) {
        val before = scopedKind.get()
        scopedKind.set(kind)
        try { speak() } finally { scopedKind.set(before) }
    }

    fun heard(turn: VoiceHandOver, model: String, target: VoiceHistoryTarget = target()) {
        if (turn.text.isBlank()) return
        post(target.thread, "heard", heardBody(turn), target.generation)
        turn.judgment?.let { judged(turn.mode.name, it, model, target.thread, target.generation) }
    }

    /** Realtime acceptance precedes its recorded reply or task; it never waits on the UI thread. */
    suspend fun accepted(turn: VoiceHandOver, target: VoiceHistoryTarget): Boolean {
        if (!enabled || turn.text.isBlank()) return true
        val ctx = synchronized(lock) {
            if (generation != target.generation) return false
            plugin
        } ?: return true
        ctx.facts.append(target.thread, "heard", heardBody(turn))
        return true
    }

    private fun heardBody(turn: VoiceHandOver): JsonObject {
        val endedAt = turn.endMs ?: System.currentTimeMillis()
        return buildJsonObject {
            put("text", turn.text.takeVoice(MAX_HEARD_CHARS))
            put("startMs", turn.startMs ?: endedAt)
            put("endMs", endedAt)
            put("engine", turn.engine ?: "text")
        }
    }

    fun judged(decision: String, judgment: VoiceJudgment, model: String, thread: String? = plugin?.currentThread(),
        expectedGeneration: Long? = null) {
        post(thread, "judged", buildJsonObject {
            put("decision", decision)
            put("scores", buildJsonObject {
                put("turnComplete", judgment.turnComplete); put("holdingFloor", judgment.holdingFloor)
                put("addressed", judgment.addressedToAgent)
                judgment.takingFloor?.let { put("takingFloor", it) }
                judgment.replacesTask?.let { put("replacesTask", it) }
                judgment.endsSession?.let { put("endsSession", it) }
                judgment.smallTalk?.let { put("smallTalk", it) }
            })
            put("model", model); put("latencyMs", judgment.latencyMillis)
        }, expectedGeneration)
    }

    /** Captured when a line is queued, before selection or the plugin lifetime can change. */
    fun target(turn: String? = null): VoiceHistoryTarget {
        val captured = synchronized(lock) { Triple(plugin, generation, runs[turn]) }
        return VoiceHistoryTarget(captured.third ?: captured.first?.currentThread(), turn, captured.second)
    }

    /** Called by actual playback; a retired producer never posts to a replacement plugin. */
    fun spoken(text: String, kind: String, turn: String? = null, target: VoiceHistoryTarget = target(turn)): String? {
        if (!enabled || plugin == null || text.isBlank()) return null
        val thread = target.thread
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            if (generation != target.generation) return null
            lines[id] = PlayedLine(thread, target.turn, target.generation)
            while (lines.size > MAX_LINES) lines.remove(lines.keys.first())
        }
        post(thread, "spoken", buildJsonObject {
            put("id", id); put("text", text.takeVoice(MAX_SPOKEN_CHARS)); put("kind", kind)
            turn?.let { put("turn", it) }
        }, target.generation)
        return id
    }

    fun finished(id: String?) {
        if (id == null) return
        synchronized(lock) {
            val line = lines[id] ?: return
            if (line.cut == null) lines.remove(id) else lines[id] = line.copy(playing = false)
        }
    }

    fun cutAll(by: String, turn: String? = null) {
        val ids = synchronized(lock) { lines.filterValues { it.playing && (turn == null || it.turn == turn) }.keys.toList() }
        ids.forEach { cut(it, by) }
    }

    fun cut(id: String?, by: String) {
        if (id == null) return
        val line = synchronized(lock) {
            val old = lines[id] ?: return
            if (old.cut != null) return
            val next = old.copy(playing = false, cut = Cut(System.currentTimeMillis(), by))
            if (old.seq != null) lines.remove(id) else lines[id] = next
            next
        }
        line.seq?.let { postCut(line, it) }
    }

    fun silenced(turn: String) {
        val thread = synchronized(lock) { runs[turn] } ?: plugin?.currentThread()
        post(thread, "silenced", buildJsonObject { put("turn", turn) })
        cutAll("CARD_X", turn)
    }

    private fun resolved(thread: String?, state: Map<String, Long>) {
        val ready = synchronized(lock) {
            lines.entries.mapNotNull { (id, line) ->
                val seq = state[id]?.takeIf { line.thread == thread } ?: return@mapNotNull null
                if (line.cut != null) id to (line to seq) else { lines[id] = line.copy(seq = seq); null }
            }.also { cuts -> cuts.forEach { lines.remove(it.first) } }.map { it.second }
        }
        ready.forEach { (line, seq) -> postCut(line, seq) }
    }

    private fun postCut(line: PlayedLine, seq: Long) {
        val cut = line.cut ?: return
        post(line.thread, "cut", buildJsonObject { put("spoken", seq); put("atMs", cut.at); put("by", cut.by) }, line.generation)
    }

    private fun post(thread: String?, kind: String, body: JsonObject, expectedGeneration: Long? = null) {
        if (!enabled) return
        val ctx = synchronized(lock) {
            if (expectedGeneration != null && expectedGeneration != generation) return
            plugin
        } ?: return
        try { ctx.facts.post(thread, kind, body) } catch (_: IllegalStateException) {
            if (plugin === ctx) android.util.Log.w("DebugVoice", "voice history post unavailable")
        }
    }
}

private data class Cut(val at: Long, val by: String)
internal data class VoiceHistoryTarget(val thread: String?, val turn: String?, val generation: Long)
private data class PlayedLine(val thread: String?, val turn: String?, val generation: Long, val playing: Boolean = true, val seq: Long? = null, val cut: Cut? = null)

private class SpokenSeqProjection(private val namespace: String) : LogProjection<Map<String, Long>> {
    override val id = "voice-spoken"
    override val version = 1
    override fun initial(): Map<String, Long> = emptyMap()
    override fun apply(state: Map<String, Long>, event: SessionEvent): Map<String, Long> {
        val fact = event.payload as? SessionEventPayload.Fact ?: return state
        if (fact.ns != namespace || fact.kind != "spoken") return state
        val id = ((fact.body as? SessionJson.Object)?.values?.get("id") as? SessionJson.Text)?.value ?: return state
        return (state + (id to event.seq)).entries.toList().takeLast(MAX_LINES).associate { it.toPair() }
    }
}

private fun String.takeVoice(limit: Int): String = take(limit).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
private const val MAX_HEARD_CHARS = 2000
private const val MAX_SPOKEN_CHARS = 400
private const val MAX_LINES = 64
private const val MAX_RUNS = 128
