@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.runtime.VoicePort
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.bothy.voice.VoiceEndReason
import cc.noharry.bothy.voice.VoiceJudgment
import cc.noharry.bothy.voice.VoiceSegment
import cc.noharry.bothy.voice.VoiceSegmentLabel
import cc.noharry.bothy.voice.VoiceSessionState
import java.io.File
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Verifies voice credential redaction, zero voice facts (D5), S-B5 log privacy, and D8 voice detachability. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class VoiceFactLimitsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var host: PluginHost
    private lateinit var ctx: PluginContext
    private val root get() = File(app.noBackupFilesDir, "app-server")

    @After fun close() { if (::host.isInitialized) host.setEnabled("voice", false); AppServerTesting.reset() }

    @Test fun factByteLimitRejectsEscapedJsonBeforeItCanBeCommitted() = runBlocking {
        start()
        val empty = buildJsonObject { put("value", "") }.toString().toByteArray().size
        val boundary = buildJsonObject { put("value", "x".repeat(64 * 1024 - empty)) }
        ctx.facts.append("voice-fixture", "boundary", boundary, "boundary")
        val escaped = buildJsonObject { put("value", "\u0000".repeat(11_000)) }
        assertTrue(escaped.toString().toByteArray().size > 64 * 1024)
        try { ctx.facts.append("voice-fixture", "too-large", escaped); fail("Oversized JSON must be rejected") }
        catch (_: IllegalArgumentException) { }
        withStore { runtime -> assertEquals(listOf("boundary"), facts(runtime).map { (it.payload as SessionEventPayload.Fact).kind }) }
    }

    @Test fun voiceCredentialsAreRegisteredBeforeTheFirstDurableFact() = runBlocking {
        val secret = "fixture-only-voice-credential-0123456789"
        File(app.noBackupFilesDir, "jev-api-key").apply { parentFile.mkdirs(); writeText(secret) }
        start()
        ctx.facts.append("voice-fixture", "check", buildJsonObject { put("text", "Please keep $secret private") })
        withStore { runtime ->
            val stored = facts(runtime).single()
            val text = (((stored.payload as SessionEventPayload.Fact).body as SessionJson.Object)
                .values.getValue("text") as SessionJson.Text).value
            assertFalse(text.contains(secret))
            assertTrue(text.contains("Please keep"))
        }
    }

    @Test fun recognizedSpeechNeverEntersVoiceLogOrMemoryBuffer() {
        val bystanderPhrase = "PASSENGER_PRIVATE_ASR_987654"
        val partialPhrase = "PARTIAL_LIVE_ASR_123456"
        val before = VoiceSessionState()
        val after = before.copy(
            liveText = partialPhrase,
            liveJudgment = VoiceJudgment(0.2, 0.8, 0.1, latencyMillis = 12),
            segments = listOf(
                VoiceSegment(
                    id = 42L,
                    text = bystanderPhrase,
                    label = VoiceSegmentLabel.SIDE,
                    judgment = VoiceJudgment(0.9, 0.1, 0.05, latencyMillis = 15),
                    reason = VoiceEndReason.JUDGED,
                    endedAtEpochMillis = 1_000L,
                    submitted = false,
                ),
            ),
        )
        VoiceController.logChanges(before, after)
        val lines = VoiceLog.snapshot()
        assertTrue("partial live ASR text must stay out of VoiceLog", lines.none { partialPhrase in it })
        assertTrue("bystander segment ASR text must stay out of VoiceLog", lines.none { bystanderPhrase in it })
        assertTrue("length telemetry should remain recorded", lines.any { "(${partialPhrase.length} chars)" in it })
        assertTrue("segment length telemetry should remain recorded", lines.any { "chars=${bystanderPhrase.length}" in it })
    }

    @Test fun serverTextChatWorksWithVoiceCompletelyDetached() {
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(
            app,
            AppServerConfig(
                name = "no-voice-test",
                voice = VoicePort.NONE,
                plugins = emptyList(),
                simulatedBackend = true,
                simulatedModel = {
                    object : ModelClient {
                        override fun complete(request: ModelRequest) = flowOf(
                            ModelEvent.ToolCall("done", "finish", """{"response":"detached reply","outcome":"success"}"""),
                            ModelEvent.Completed,
                        )
                    }
                },
            ),
        )
        val client = ServerClient(AppServer.connect(app), ClientInfo("detached-test"), scope = main)
        try {
            val threadId = onMain(main) {
                client.connect()
                client.request(ClientRequests.THREAD_START, Empty)
                withTimeout(5_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
                val id = client.state.value.activeSessionId
                client.request(ClientRequests.TURN_START, TurnStartParams("hello without voice", threadId = id))
                withTimeout(10_000) {
                    while (client.state.value.isRunning || client.state.value.items.none {
                        (it as? cc.noharry.agent.appserver.protocol.ConversationItem.MessageItem)?.content?.contains("detached reply") == true
                    }) delay(10)
                }
                id
            }
            runBlocking {
                withStore { runtime ->
                    val events = runtime.diagnostics.querySessionEvents(SessionEventQuery(threadId))
                    assertTrue(events.any { it.payload is SessionEventPayload.RunFinished })
                    assertTrue(events.none { (it.payload as? SessionEventPayload.Fact)?.ns == "voice" })
                    assertTrue(runtime.hostLog.events().none { (it.payload as? SessionEventPayload.Fact)?.ns == "voice" })
                }
            }
        } finally {
            onMain(main) { client.close() }
            main.cancel()
            AppServerTesting.reset()
        }
    }

    private fun start() {
        host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "voice"
            override fun apply(context: PluginContext) {
                ctx = object : PluginContext by context { override fun currentThread() = "voice-fixture" }
                VoiceCredentials.attach(ctx)
            }
        }))
        host.setEnabled("voice", true); host.startAll()
    }

    private suspend fun facts(runtime: AgentRuntime) = runtime.diagnostics.querySessionEvents(
        SessionEventQuery("voice-fixture", types = setOf(SessionEventType.FACT)))

    private suspend fun <T> withStore(block: suspend (AgentRuntime) -> T): T = withContext(Dispatchers.IO) {
        val runtime = AgentRuntimeBuilder.create().storage(root).buildStore()
        try { block(runtime) } finally { runtime.closeAndJoin() }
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
