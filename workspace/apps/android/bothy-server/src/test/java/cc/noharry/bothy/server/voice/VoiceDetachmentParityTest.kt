@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.bothy.protocol.VoiceRequests
import cc.noharry.bothy.server.server.BothyServer
import cc.noharry.bothy.voice.VoiceJudgeRequest
import cc.noharry.bothy.voice.VoiceJudgment
import cc.noharry.bothy.voice.VoiceTurnJudge
import cc.noharry.bothy.voice.VoiceTurnSnapshot
import java.io.File
import java.time.Duration
import java.time.LocalDate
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies B5 / D8 / D11 on the real KMP 1.0 [BothyServer] + `.flog` storage wiring:
 * 1. Voice can be detached via `ignoredPlugins = setOf("voice")` while text turns behave identically.
 * 2. A throwing optional `voice` plugin does not prevent `BothyServer` or text turns from working.
 * 3. `DATA_CLEAR` clears peripheral [VoiceUsageStore] with or without voice enabled.
 * 4. Voice usage stays exclusively in [VoiceUsageStore] — never in `.flog` or `usage/read`, readable via `voice/usage`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class VoiceDetachmentParityTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        VoiceUsageStore.clear(app)
        BothyServer.resetForTests()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun realBothyServerWithIgnoredVoiceMatchesNormalTextBehaviorAndFlogState() {
        val normal = runTextTurn(ignored = emptySet(), prompt = "parity check prompt")
        BothyServer.resetForTests()
        val withoutVoice = runTextTurn(ignored = setOf("voice"), prompt = "parity check prompt")

        assertTrue("normal run has voice plugin running", normal.voiceRunning)
        assertFalse("ignored voice plugin must not run", withoutVoice.voiceRunning)
        assertTrue("bothy-core must remain running without voice", withoutVoice.coreRunning)
        assertEquals("text reply must match with voice detached", normal.reply, withoutVoice.reply)
        assertEquals("zero voice events in .flog", 0, withoutVoice.voiceEventCount)
        assertEquals("zero voice usage records in .flog", 0, withoutVoice.voiceUsageRecordCount)
    }

    @Test
    fun failingOptionalVoicePluginDoesNotBringDownBothyServerOrTextChat() {
        val failingVoice = object : AppServerPlugin {
            override val pluginId: String = "voice"
            override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
                throw IllegalStateException("simulated microphone/voice startup failure")
            }
        }
        val result = runTextTurn(
            ignored = emptySet(),
            extraPlugins = listOf(failingVoice),
            prompt = "hello while voice failed",
        )

        assertFalse("failed optional voice plugin must not be marked running", result.voiceRunning)
        assertTrue("bothy-core must keep running when voice throws", result.coreRunning)
        assertEquals("text chat must still succeed when voice startup fails", "parity-reply", result.reply)
        val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            assertNull("D8: pluginTextAnnouncer must be null when VoiceFeature failed", BothyVoice.pluginTextAnnouncer(checkScope) { _, _ -> })
            assertNull("D8: deviceAnnouncer must be null when VoiceFeature failed", BothyVoice.deviceAnnouncer(app, checkScope) {})
        } finally {
            checkScope.cancel()
        }
    }

    @Test
    fun clearRuntimeDataClearsPeripheralVoiceUsageWithOrWithoutVoiceEnabled() {
        for (ignored in listOf(emptySet<String>(), setOf("voice"))) {
            VoiceUsageStore.clear(app)
            val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            BothyServer.installForTests(app = app, ignoredPlugins = ignored, modelClientFactory = fixtureFactory())
            val client = AppClient(BothyServer.connect(app), scope = main)
            try {
                onMain(main) {
                    client.initialize(InitializeParams("d15-clear-test", "1.0.0"))
                    VoiceUsageStore.record(app, "voice-judge-model", ModelUsage(requests = 2, inputTokens = 300, outputTokens = 40))
                    assertTrue("voice usage file should exist before clear", File(app.filesDir, "voice-usage/daily.json").isFile)
                    assertFalse("voice usage map non-empty before clear", VoiceUsageStore.read(app).isEmpty())

                    val clearRes = client.request(SettingsRequests.DATA_CLEAR, DataClearParams())
                    assertTrue("DATA_CLEAR must succeed (ignored=$ignored)", clearRes.cleared)
                    assertTrue("D15: Clear runtime data must empty VoiceUsageStore (ignored=$ignored)", VoiceUsageStore.read(app).isEmpty())
                    assertFalse("D15: files/voice-usage/daily.json must be deleted (ignored=$ignored)", File(app.filesDir, "voice-usage/daily.json").exists())
                }
            } finally {
                client.close()
                main.cancel()
                BothyServer.resetForTests()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test
    fun voiceUsageWritesPeripherallyNeverEntersFlogAndServesViaVoiceUsageRoute() {
        VoiceUsageStore.clear(app)
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val host = BothyServer.installForTests(app = app, ignoredPlugins = emptySet(), modelClientFactory = fixtureFactory())
        val client = AppClient(BothyServer.connect(app), scope = main)
        try {
            val sessionId = onMain(main) { exercisePeripheralVoiceUsageAndRoutes(client) }
            runBlocking(Dispatchers.IO) {
                val treeId = host.flogStore.getSummary(SessionId(sessionId))?.treeId ?: TreeId(sessionId)
                val events = host.flogStore.loadEvents(treeId, StreamId(sessionId))
                val payloads = events.map { it.payloadJson }
                assertTrue(
                    "D11: .flog must contain zero voice.* usage records",
                    payloads.none {
                        "voice.judge" in it || "voice.realtime" in it || "voice.ack" in it ||
                            "doubao-seeduplex" in it || "voice-judge-model" in it || "voice-ack-model" in it
                    },
                )
            }
        } finally {
            client.close()
            main.cancel()
        }
    }

    private suspend fun exercisePeripheralVoiceUsageAndRoutes(client: AppClient): String {
        client.initialize(InitializeParams("d11-test", "1.0.0"))
        val created = client.createSession(SessionCreateParams())
        client.subscribe(created.sessionId, focus = true)
        val judge = usageTrackedJudge(app, "voice-judge-model") { onUsage ->
            VoiceTurnJudge {
                onUsage(120, 15)
                VoiceJudgment(0.9, 0.0, 0.9)
            }
        }
        judge.judge(VoiceJudgeRequest(VoiceTurnSnapshot(1, "test", emptyList(), 100, 100, asrFinal = true), emptyList()))
        VoiceUsageStore.record(app, "doubao-seeduplex", ModelUsage(requests = 1, inputTokens = 500, outputTokens = 80))
        VoiceUsageStore.record(app, "voice-ack-model", ModelUsage(requests = 1, inputTokens = 40, outputTokens = 10))
        client.startTurn(TurnStartParams(sessionId = created.sessionId, inputText = "core turn with peripheral voice usage"))
        withTimeout(15_000) {
            while (true) {
                val read = client.readSession(SessionReadParams(created.sessionId))
                if (read.activeTurnId == null && read.items.any { it.text.orEmpty().contains("parity-reply") }) break
                delay(20)
            }
        }
        val today = LocalDate.now().toString()
        val coreUsage = client.request(UsageRequests.READ, Empty)
        assertNull("D11: voice-judge-model must not enter core usage/read", coreUsage.days[today]?.get("voice-judge-model"))
        assertNull("D11: doubao-seeduplex must not enter core usage/read", coreUsage.days[today]?.get("doubao-seeduplex"))
        assertNull("D11: voice-ack-model must not enter core usage/read", coreUsage.days[today]?.get("voice-ack-model"))
        val voiceUsage = client.request(VoiceRequests.USAGE_READ, Empty)
        assertEquals(ModelUsage(1, 120, outputTokens = 15), voiceUsage.days[today]?.get("voice-judge-model"))
        assertEquals(ModelUsage(1, 500, outputTokens = 80), voiceUsage.days[today]?.get("doubao-seeduplex"))
        assertEquals(ModelUsage(1, 40, outputTokens = 10), voiceUsage.days[today]?.get("voice-ack-model"))
        return created.sessionId
    }

    private data class TurnOutcome(
        val reply: String,
        val voiceRunning: Boolean,
        val coreRunning: Boolean,
        val voiceEventCount: Int,
        val voiceUsageRecordCount: Int,
    )

    private fun runTextTurn(
        ignored: Set<String>,
        extraPlugins: List<AppServerPlugin> = emptyList(),
        prompt: String,
    ): TurnOutcome {
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val host = BothyServer.installForTests(
            app = app,
            ignoredPlugins = ignored,
            extraPlugins = extraPlugins,
            modelClientFactory = fixtureFactory(),
        )
        val client = AppClient(BothyServer.connect(app), scope = main)
        return try {
            val (sessionId, reply, voiceRunning, coreRunning) = onMain(main) {
                client.initialize(InitializeParams("detachment-test", "1.0.0"))
                val plugins = client.request(PluginRequests.LIST, Empty).plugins
                val voiceOn = plugins.any { it.id == "voice" && it.running }
                val coreOn = plugins.any { it.id == "bothy-core" && it.running }
                val created = client.createSession(SessionCreateParams())
                client.subscribe(created.sessionId, focus = true)
                client.startTurn(TurnStartParams(sessionId = created.sessionId, inputText = prompt))
                var answer = ""
                withTimeout(15_000) {
                    while (true) {
                        val read = client.readSession(SessionReadParams(created.sessionId))
                        val msg = read.items.lastOrNull { it.kind == "agent_message" && it.text.orEmpty().contains("parity-reply") }
                        if (read.activeTurnId == null && msg != null) {
                            answer = msg.text.orEmpty()
                            break
                        }
                        delay(20)
                    }
                }
                Quad(created.sessionId, answer, voiceOn, coreOn)
            }
            runBlocking(Dispatchers.IO) {
                val treeId = host.flogStore.getSummary(SessionId(sessionId))?.treeId ?: TreeId(sessionId)
                val events = host.flogStore.loadEvents(treeId, StreamId(sessionId))
                TurnOutcome(
                    reply = reply,
                    voiceRunning = voiceRunning,
                    coreRunning = coreRunning,
                    voiceEventCount = events.count { it.type.contains("voice", ignoreCase = true) },
                    voiceUsageRecordCount = events.count {
                        "voice.judge" in it.payloadJson || "voice.realtime" in it.payloadJson || "voice.ack" in it.payloadJson
                    },
                )
            }
        } finally {
            client.close()
            main.cancel()
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun fixtureFactory() = WireModelClientFactory {
        object : ModelClient {
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.TextDelta("parity-reply"),
                ModelEvent.Completed,
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(scope: CoroutineScope, block: suspend () -> T): T {
        val deferred = scope.async { block() }
        val until = System.currentTimeMillis() + 25_000
        while (!deferred.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        return deferred.getCompleted()
    }
}
