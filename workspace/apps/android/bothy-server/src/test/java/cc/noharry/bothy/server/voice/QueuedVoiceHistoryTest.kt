@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.spi.LogProjection
import cc.noharry.bothy.server.voice.tts.*
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class QueuedVoiceHistoryTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stops = mutableListOf<() -> Unit>()
    private val original = QueuedVoiceFacts()
    private var selected = "origin"
    @Before fun attach() {
        app.getSharedPreferences("debug_voice", Context.MODE_PRIVATE).edit().clear().commit()
        attach(original)
    }
    @After fun stop() { stops.toList().forEach { it() } }

    private fun attach(facts: QueuedVoiceFacts) {
        val ctx = Proxy.newProxyInstance(PluginContext::class.java.classLoader, arrayOf(PluginContext::class.java)) { _, method, args ->
            when (method.name) {
                "getApp" -> app
                "getFacts" -> facts
                "currentThread" -> selected
                "onStop" -> { stops += args[0] as () -> Unit; Unit }
                "redact" -> Unit
                else -> error("unexpected ${method.name}")
            }
        } as PluginContext
        VoiceHistory.attach(ctx)
    }

    @Test fun aQueuedAcknowledgmentKeepsTheConversationItWasRequestedFor() = runBlocking {
        playback { tts, begin, entered, played ->
            tts.announceFirst(config, "I heard your additional request.")
            entered.await()
            selected = "other"
            begin.complete(Unit)
            withTimeout(2000) { played.await() }
            assertEquals("origin", original.posts.single().first)
        }
    }

    @Test fun aPlaybackCallbackCreatedBeforeStopCannotPostIntoAReplacementPlugin() = runBlocking {
        playback { tts, begin, entered, played ->
            tts.announce(config, "A line from the old voice instance.")
            entered.await()
            stops.toList().forEach { it() }
            val replacement = QueuedVoiceFacts()
            selected = "replacement"
            attach(replacement)
            begin.complete(Unit)
            withTimeout(2000) { played.await() }
            assertTrue("Old playback must not enter a replacement plugin's log", replacement.posts.isEmpty())
        }
    }

    @Test fun aTextTransportDoesNotClaimDevicePlayback() {
        val output = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tts = TtsAnnouncer(scope, textOutput = { text, _ -> output += text })
        try {
            tts.announce(config, "Text only.")
            assertEquals(listOf("Text only."), output)
            assertTrue(original.posts.isEmpty())
        } finally { tts.stop(); scope.cancel() }
    }

    private suspend fun playback(block: suspend (TtsAnnouncer, CompletableDeferred<Unit>, CompletableDeferred<Unit>, CompletableDeferred<Unit>) -> Unit) {
        val begin = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val played = CompletableDeferred<Unit>()
        val player = object : TtsPlayer {
            override suspend fun play(audio: TtsAudio) = error("callback required")
            override suspend fun playStream(chunks: Flow<TtsAudioChunk>) = error("not streaming")
            override suspend fun play(audio: TtsAudio, started: () -> Unit) { entered.complete(Unit); begin.await(); started(); played.complete(Unit); finish.await() }
            override fun stop() { finish.complete(Unit) }
        }
        val client = object : TtsClient {
            override suspend fun synthesize(config: TtsConfig, text: String) = TtsAudio(byteArrayOf(1), "wav")
            override fun stream(config: TtsConfig, text: String): Flow<TtsAudioChunk> = emptyFlow()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val tts = TtsAnnouncer(scope, client, player)
        try { block(tts, begin, entered, played) } finally { tts.stop(); scope.cancel() }
    }
    private val config = TtsConfig(enabled = true, apiKey = "test-only", stream = false)
}

private class QueuedVoiceFacts : PluginFacts {
    override val namespace = "voice"
    val posts = CopyOnWriteArrayList<Pair<String?, String>>()
    override fun post(threadId: String?, kind: String, body: JsonObject) { posts += threadId to kind }
    override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> = object : FactView<S> {
        override suspend fun host(): S = projection.initial()
        override suspend fun thread(threadId: String): S = projection.initial()
        override fun follow(listener: (String?, S) -> Unit): AutoCloseable = AutoCloseable {}
    }
    override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long = error("not used")
    override suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String = error("not used")
    override suspend fun readBlob(threadId: String?, sha256: String): ByteArray? = error("not used")
    override fun renders(kind: String, row: (Fact) -> TranscriptRow?) = Unit
}
