@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.Fact
import cc.noharry.agent.appserver.server.FactView
import cc.noharry.agent.appserver.server.PluginContext
import cc.noharry.agent.appserver.server.PluginFacts
import cc.noharry.agent.appserver.server.TranscriptRow
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import cc.noharry.bothy.server.voice.tts.TtsAnnouncer
import cc.noharry.bothy.server.voice.tts.TtsAudio
import cc.noharry.bothy.server.voice.tts.TtsAudioChunk
import cc.noharry.bothy.server.voice.tts.TtsClient
import cc.noharry.bothy.server.voice.tts.TtsConfig
import cc.noharry.bothy.server.voice.tts.TtsPlayer
import cc.noharry.bothy.voice.VoiceHandOver
import cc.noharry.bothy.voice.VoiceHandOverMode
import cc.noharry.bothy.voice.VoiceJudgment
import java.lang.reflect.Proxy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class VoiceHistoryTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val facts = VoiceTestFacts()
    private val stops = mutableListOf<() -> Unit>()
    private var selected = "selected"
    private val prefs get() = app.getSharedPreferences("debug_voice", Context.MODE_PRIVATE)

    @Before fun attach() {
        prefs.edit().clear().commit()
        val context = Proxy.newProxyInstance(PluginContext::class.java.classLoader, arrayOf(PluginContext::class.java)) { _, method, args ->
            when (method.name) {
                "getApp" -> app
                "getFacts" -> facts
                "currentThread" -> selected
                "onStop" -> { stops += args[0] as () -> Unit; Unit }
                "redact" -> Unit
                else -> error("Unexpected plugin call: ${method.name}")
            }
        } as PluginContext
        VoiceHistory.attach(context)
    }

    @After fun detach() { stops.forEach { it() } }

    @Test fun acceptedSpeechKeepsItsBoundsAndOnlyItsActedJudgment() {
        val text = "字".repeat(1999) + "😀"
        VoiceHistory.heard(VoiceHandOver(text, VoiceHandOverMode.APPEND,
            judgment = VoiceJudgment(.9, .1, .8, latencyMillis = 17), startMs = 10, endMs = 30, engine = "test-asr"), "test-judge")
        assertEquals(listOf("heard", "judged"), facts.posts.map { it.kind })
        val heard = facts.posts.first()
        assertEquals("selected", heard.thread)
        assertEquals(1999, heard.body.getValue("text").jsonPrimitive.content.length)
        assertEquals("10", heard.body.getValue("startMs").jsonPrimitive.content)
        assertEquals("30", heard.body.getValue("endMs").jsonPrimitive.content)
        assertEquals("APPEND", facts.posts.last().body.getValue("decision").jsonPrimitive.content)
    }

    @Test fun aCutBeforeTheSpokenPostIsFoldedStillReferencesItsOwnSeqAndThread() {
        VoiceHistory.bind("run", "origin")
        val id = VoiceHistory.spoken("Actual played line", "FINAL", "run")
        selected = "another"
        VoiceHistory.cut(id, "WAKE")
        VoiceHistory.finished(id)
        assertEquals(listOf("spoken"), facts.posts.map { it.kind })
        facts.flush()
        assertEquals(listOf("spoken", "cut"), facts.posts.map { it.kind })
        assertTrue(facts.posts.all { it.thread == "origin" })
        assertEquals("0", facts.posts.last().body.getValue("spoken").jsonPrimitive.content)
        assertEquals("WAKE", facts.posts.last().body.getValue("by").jsonPrimitive.content)
        VoiceHistory.cut(id, "CARD_X")
        assertEquals(2, facts.posts.size)
    }

    @Test fun disablingHistoryStopsFactsImmediatelyAndDoesNotReviveAnOldLine() {
        val old = VoiceHistory.spoken("before", "FINAL")
        prefs.edit().putBoolean("keep_voice_history", false).commit()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        VoiceHistory.heard(VoiceHandOver("accepted", VoiceHandOverMode.NEW_TURN), "direct")
        VoiceHistory.silenced("run")
        assertNull(VoiceHistory.spoken("disabled", "ACK"))
        assertEquals(1, facts.posts.size)
        prefs.edit().putBoolean("keep_voice_history", true).commit()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        VoiceHistory.cut(old, "WAKE")
        VoiceHistory.heard(VoiceHandOver("new", VoiceHandOverMode.NEW_TURN), "direct")
        assertEquals(listOf("spoken", "heard"), facts.posts.map { it.kind })
    }

    @Test fun synthesisAndPlaybackPreparationDoNotCountAsPlayedSpeech() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val begin = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val player = object : TtsPlayer {
            override suspend fun play(audio: TtsAudio) = error("callback overload required")
            override suspend fun playStream(chunks: Flow<TtsAudioChunk>) = error("not streaming")
            override suspend fun play(audio: TtsAudio, started: () -> Unit) {
                entered.complete(Unit); begin.await(); started(); finish.await()
            }
            override fun stop() { finish.complete(Unit) }
        }
        val client = object : TtsClient {
            override suspend fun synthesize(config: TtsConfig, text: String) = TtsAudio(byteArrayOf(1), "wav")
            override fun stream(config: TtsConfig, text: String): Flow<TtsAudioChunk> = emptyFlow()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tts = TtsAnnouncer(scope, client, player)
        try {
            tts.announce(TtsConfig(enabled = true, apiKey = "test-only", stream = false), "This line is now played.")
            withTimeout(2000) { entered.await() }
            assertTrue(facts.posts.isEmpty())
            begin.complete(Unit)
            withTimeout(2000) { while (facts.posts.isEmpty()) delay(1) }
            assertEquals("spoken", facts.posts.single().kind)
            VoiceHistory.cutAll("CARD_X")
            facts.flush()
            assertEquals("cut", facts.posts.last().kind)
        } finally { tts.stop(); scope.cancel() }
    }

    @Test fun theHistorySettingDefaultsOnAndRoundTripsWithoutKeys() {
        assertTrue(loadVoiceConfig(app, embedded = { emptyMap() }).keepVoiceHistory)
        val original = loadVoiceConfig(app, embedded = { emptyMap() })
        assertNull(saveVoiceConfig(app, original.copy(keepVoiceHistory = false)))
        assertFalse(loadVoiceConfig(app, embedded = { emptyMap() }).keepVoiceHistory)
    }
}

private data class VoicePost(val thread: String?, val kind: String, val body: JsonObject)

private class VoiceTestFacts : PluginFacts {
    override val namespace = "voice"
    val posts = mutableListOf<VoicePost>()
    private val pending = ArrayDeque<VoicePost>()
    private val listeners = mutableListOf<(SessionEvent) -> Unit>()
    private val seqs = mutableMapOf<String?, Long>()
    override fun post(threadId: String?, kind: String, body: JsonObject) {
        val post = VoicePost(threadId, kind, body)
        posts += post; pending += post
    }
    fun flush() {
        while (pending.isNotEmpty()) {
            val post = pending.removeFirst()
            val seq = seqs.getOrDefault(post.thread, 0)
            seqs[post.thread] = seq + 1
            val event = SessionEvent(threadId = post.thread.orEmpty(), seq = seq, recordedAtEpochMillis = 1,
                type = SessionEventType.FACT, payload = SessionEventPayload.Fact(namespace, post.kind, body = post.body.toSessionJson()))
            listeners.toList().forEach { it(event) }
        }
    }
    override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> = object : FactView<S> {
        override suspend fun host(): S = projection.initial()
        override suspend fun thread(threadId: String): S = projection.initial()
        override fun follow(listener: (String?, S) -> Unit): AutoCloseable {
            val states = mutableMapOf<String, S>()
            val accept: (SessionEvent) -> Unit = { event ->
                val state = projection.apply(states[event.threadId] ?: projection.initial(), event)
                states[event.threadId] = state
                listener(event.threadId.ifEmpty { null }, state)
            }
            listeners += accept
            return AutoCloseable { listeners -= accept }
        }
    }
    override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long = error("Voice must post")
    override suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String = error("Voice keeps no audio")
    override suspend fun readBlob(threadId: String?, sha256: String): ByteArray? = error("not used")
    override fun renders(kind: String, row: (Fact) -> TranscriptRow?) = Unit
}

private fun JsonElement.toSessionJson(): SessionJson = when (this) {
    JsonNull -> SessionJson.Null
    is JsonObject -> SessionJson.Object(mapValues { it.value.toSessionJson() })
    is JsonArray -> SessionJson.Array(map { it.toSessionJson() })
    is JsonPrimitive -> when {
        isString -> SessionJson.Text(content)
        booleanOrNull != null -> SessionJson.Bool(booleanOrNull!!)
        else -> SessionJson.Number(content)
    }
}
