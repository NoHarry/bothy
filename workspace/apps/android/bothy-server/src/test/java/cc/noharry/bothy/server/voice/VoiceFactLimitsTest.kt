@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.server.server.BothyServer
import cc.noharry.bothy.server.server.voiceView
import cc.noharry.bothy.server.voice.tts.MimoTtsClient
import cc.noharry.bothy.server.voice.tts.TtsConfig
import cc.noharry.bothy.voice.VoiceEndReason
import cc.noharry.bothy.voice.VoiceJudgment
import cc.noharry.bothy.voice.VoiceSegmentLabel
import cc.noharry.bothy.voice.VoiceSegmentOutcome
import cc.noharry.bothy.voice.VoiceSessionState
import java.io.File
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Verifies voice credential collection, S-B5 log privacy, zero voice events in `.flog`, and D8 voice detachability. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class VoiceFactLimitsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun close() {
        BothyServer.resetForTests()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun voiceCredentialsAreCollectedForRedactionBeforeEvents() {
        val secret = "fixture-only-voice-credential-0123456789"
        val file = File(app.noBackupFilesDir, "jev-api-key").apply { parentFile?.mkdirs(); writeText(secret) }
        try {
            assertTrue(secret in VoiceCredentials.secrets(app))
        } finally {
            file.delete()
        }
    }

    @Test
    fun recognizedSpeechNeverEntersVoiceLogOrMemoryBuffer() {
        val bystanderPhrase = "PASSENGER_PRIVATE_ASR_987654"
        val partialPhrase = "PARTIAL_LIVE_ASR_123456"
        val before = VoiceSessionState()
        val after = before.copy(
            liveText = partialPhrase,
            liveJudgment = VoiceJudgment(0.2, 0.8, 0.1, latencyMillis = 12),
            segments = emptyList(),
            lastOutcome = VoiceSegmentOutcome(
                id = 42L,
                label = VoiceSegmentLabel.SIDE,
                judgment = VoiceJudgment(0.9, 0.1, 0.05, latencyMillis = 15),
                reason = VoiceEndReason.JUDGED,
                endedAtEpochMillis = 1_000L,
                submitted = false,
                textChars = bystanderPhrase.length,
            ),
        )
        VoiceController.logChanges(before, after)
        val lines = VoiceLog.snapshot()
        assertTrue("partial live ASR text must stay out of VoiceLog", lines.none { partialPhrase in it })
        assertTrue("bystander segment ASR text must stay out of VoiceLog", lines.none { bystanderPhrase in it })
        assertTrue("length telemetry should remain recorded", lines.any { "(${partialPhrase.length} chars)" in it })
        assertTrue("segment length telemetry should remain recorded", lines.any { "chars=${bystanderPhrase.length}" in it })
        assertTrue("B2: protocol VoiceView never broadcasts past segments", voiceView(app).segments.isEmpty())
    }

    @Test
    fun legacyKeepVoiceHistoryPrefIsRemovedOnLoad() {
        val prefs = app.getSharedPreferences("debug_voice", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("keep_voice_history", true).commit()
        assertTrue(prefs.contains("keep_voice_history"))
        loadVoiceConfig(app)
        assertFalse("legacy keep_voice_history key must be deleted on upgrade", prefs.contains("keep_voice_history"))
    }

    @Test
    fun mimoTtsNeverLogsSpokenTextPreview() = runBlocking {
        val secretSpoken = "SECRET_TTS_PREVIEW_SHOULD_NOT_LOG_42"
        val body = """{"choices":[{"message":{"audio":{"data":"${"audio".encodeUtf8().base64()}"}}}]}"""
        val transport = object : HttpTransport {
            override suspend fun execute(request: HttpRequest) = HttpResponse(200, emptyMap(), body.toByteArray())
            override fun stream(request: HttpRequest) = flowOf<HttpEvent>()
        }
        val client = MimoTtsClient(transport)
        client.synthesize(
            TtsConfig(enabled = true, apiKey = "k", baseUrl = "https://example.invalid/v1", model = "mimo-v2-tts", voice = "Chloe", format = "wav", style = ""),
            secretSpoken,
        )
        assertTrue("MimoTtsClient must never log spoken text preview", VoiceLog.snapshot().none { secretSpoken in it })
    }

    @Test
    fun serverTextChatWorksWithVoiceCompletelyDetached() {
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val host = BothyServer.installForTests(
            app = app,
            ignoredPlugins = setOf("voice"),
            modelClientFactory = WireModelClientFactory {
                object : ModelClient {
                    override fun complete(request: ModelRequest) = flowOf(
                        ModelEvent.TextDelta("detached reply"),
                        ModelEvent.Completed,
                    )
                }
            },
        )
        val client = AppClient(BothyServer.connect(app), scope = main)
        try {
            val sessionId = onMain(main) {
                client.initialize(InitializeParams("detached-test", "1.0.0"))
                val created = client.createSession(SessionCreateParams())
                client.subscribe(created.sessionId, focus = true)
                client.startTurn(TurnStartParams(sessionId = created.sessionId, inputText = "hello without voice"))
                withTimeout(10_000) {
                    while (true) {
                        val read = client.readSession(SessionReadParams(created.sessionId))
                        val done = read.activeTurnId == null && read.items.any { it.text.orEmpty().contains("detached reply") }
                        if (done) break
                        delay(20)
                    }
                }
                created.sessionId
            }
            runBlocking {
                val treeId = host.flogStore.getSummary(SessionId(sessionId))?.treeId ?: TreeId(sessionId)
                val events = host.flogStore.loadEvents(treeId, StreamId(sessionId))
                assertTrue("Expected persisted turn events in .flog store", events.isNotEmpty())
                assertTrue("Expected zero voice extension events in .flog store", events.none { it.type.contains("voice", ignoreCase = true) })
            }
        } finally {
            client.close()
            main.cancel()
            BothyServer.resetForTests()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(scope: CoroutineScope, block: suspend () -> T): T {
        val deferred = scope.async { block() }
        val until = System.currentTimeMillis() + 20_000
        while (!deferred.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        return deferred.getCompleted()
    }
}
