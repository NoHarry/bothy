@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerPlugin
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.appserver.server.PluginContext
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.bothy.protocol.VoiceRequests
import cc.noharry.bothy.server.server.ServerLink
import cc.noharry.bothy.server.server.VoiceFeature
import cc.noharry.bothy.server.server.bothyConfig
import cc.noharry.bothy.server.server.bothyFeatures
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies B5 / D8 / D11 on the real [bothyConfig] server wiring:
 * 1. [VoiceFeature] is optional (`required = false`), can be disabled via `ignoredPlugins = setOf("voice")`,
 *    and text turns behave identically to normal boot with [ServerLink] provided by `bothy-core`.
 * 2. A throwing optional voice plugin on startup does not prevent [AppServer] or text turns from working.
 * 3. Voice usage (`voice.judge`, `voice.realtime`, `voice.ack`) stays exclusively in Bothy's peripheral
 *    [VoiceUsageStore] — never written to `log.db` or core `UsageRequests.READ`, while readable via
 *    `VoiceRequests.USAGE_READ` so Bothy UI sums both totals.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class VoiceDetachmentParityTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val root get() = File(app.noBackupFilesDir, "app-server")

    @After
    fun tearDown() {
        VoiceUsageStore.clear(app)
        AppServerTesting.reset()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun realBothyServerWithIgnoredVoiceMatchesNormalTextBehaviorAndLogState() {
        assertFalse("B5: VoiceFeature must be optional", VoiceFeature.required)

        val normal = runTextTurn(
            config = bothyConfig(ignoredPlugins = emptySet(), simulatedBackend = true, simulatedModel = ::fixtureModel),
            prompt = "parity check prompt",
        )
        AppServerTesting.reset()
        File(app.noBackupFilesDir, "app-server").deleteRecursively()

        val withoutVoice = runTextTurn(
            config = bothyConfig(ignoredPlugins = setOf("voice"), simulatedBackend = true, simulatedModel = ::fixtureModel),
            prompt = "parity check prompt",
        )

        assertTrue("normal run has voice plugin running", normal.voiceRunning)
        assertFalse("ignored voice plugin must not run", withoutVoice.voiceRunning)
        assertTrue("bothy-core must remain running without voice", withoutVoice.coreRunning)
        assertEquals("text reply must match with voice detached", normal.reply, withoutVoice.reply)
        assertEquals("core RunFinished event count must match", normal.runFinishedCount, withoutVoice.runFinishedCount)
        assertEquals("zero voice facts in log.db", 0, withoutVoice.voiceFactCount)
        assertEquals("zero voice usage records in log.db", 0, withoutVoice.voiceUsageRecordCount)
    }

    @Test
    fun failingOptionalVoicePluginDoesNotBringDownBothyServerOrTextChat() {
        val failingVoice = object : AppServerPlugin {
            override val id: String = "voice"
            override val required: Boolean = false
            override fun apply(ctx: PluginContext) {
                throw IllegalStateException("simulated microphone/voice startup failure")
            }
        }
        val features = bothyFeatures.map { if (it.id == "voice") failingVoice else it }
        val result = runTextTurn(
            config = bothyConfig(ignoredPlugins = emptySet(), features = features, simulatedBackend = true, simulatedModel = ::fixtureModel),
            prompt = "hello while voice failed",
        )

        assertFalse("failed optional voice plugin must not be marked running", result.voiceRunning)
        assertTrue("bothy-core must keep running when voice throws", result.coreRunning)
        assertEquals("text chat must still succeed when voice startup fails", "parity-reply", result.reply)
        assertEquals(1, result.runFinishedCount)
        // D8: When VoiceFeature fails to start, the server's VoicePort must stay inert (null announcers, VoicePort.NONE semantics).
        val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val port = BothyVoice.asPluginPort()
            assertNull("D8: textAnnouncer must be null when VoiceFeature failed to start", port.textAnnouncer(checkScope) { _, _ -> })
            assertNull("D8: deviceAnnouncer must be null when VoiceFeature failed to start", port.deviceAnnouncer(app, checkScope))
        } finally {
            checkScope.cancel()
        }
    }

    @Test
    fun clearRuntimeDataClearsPeripheralVoiceUsageWithOrWithoutVoiceEnabled() {
        for (ignored in listOf(emptySet<String>(), setOf("voice"))) {
            VoiceUsageStore.clear(app)
            val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            AppServer.install(app, bothyConfig(ignoredPlugins = ignored, simulatedBackend = true, simulatedModel = ::fixtureModel))
            val client = ServerClient(AppServer.connect(app), ClientInfo("d15-clear-test"), scope = main)
            try {
                onMain(main) {
                    client.connect()
                    VoiceUsageStore.record(app, "voice-judge-model", ModelUsage(requests = 2, inputTokens = 300, outputTokens = 40))
                    assertTrue("voice usage file should exist before clear", File(app.filesDir, "voice-usage/daily.json").isFile)
                    assertFalse("voice usage map non-empty before clear", VoiceUsageStore.read(app).isEmpty())

                    val clearRes = client.request(
                        cc.noharry.agent.appserver.protocol.SettingsRequests.DATA_CLEAR,
                        cc.noharry.agent.appserver.protocol.DataClearParams(),
                    )
                    assertTrue(
                        "DATA_CLEAR must succeed (ignored=$ignored, status=${client.state.value.runtimeStatus})",
                        clearRes.cleared,
                    )
                    assertTrue("D15: Clear runtime data must empty VoiceUsageStore (ignored=$ignored)", VoiceUsageStore.read(app).isEmpty())
                    assertFalse("D15: files/voice-usage/daily.json must be deleted (ignored=$ignored)",
                        File(app.filesDir, "voice-usage/daily.json").exists())
                }
            } finally {
                onMain(main) { client.close() }
                main.cancel()
                AppServerTesting.reset()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }

    @Test
    fun newConversationDuringFirstTurnAdmissionWindowDoesNotDeleteSubmittingThread() {
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val config = bothyConfig(
            ignoredPlugins = setOf("voice"),
            features = bothyFeatures + admissionGatePlugin("hold-in-admission", entered, release),
            simulatedBackend = true,
            simulatedModel = ::fixtureModel,
        )
        AppServer.install(app, config)
        val client = ServerClient(AppServer.connect(app), ClientInfo("v3-window-test"), scope = main)
        try {
            onMain(main) {
                client.connect()
                client.request(ClientRequests.THREAD_START, Empty)
                withTimeout(10_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
                val firstDraft = client.state.value.activeSessionId
                val submitJob = main.launch {
                    client.request(ClientRequests.TURN_START, TurnStartParams("hold-in-admission", threadId = firstDraft))
                }
                withTimeout(10_000) { entered.await() }
                client.request(ClientRequests.THREAD_START, Empty)
                withTimeout(10_000) { while (client.state.value.activeSessionId == firstDraft) delay(10) }
                delay(100)
                release.complete(Unit)
                submitJob.join()
                withTimeout(15_000) {
                    while (client.state.value.sessions.none { it.sessionId == firstDraft && it.turnCount == 1 }) delay(25)
                }
                assertTrue(
                    "V3: thread submitted during admission window must not be deleted by newSession",
                    client.state.value.sessions.any { it.sessionId == firstDraft && it.turnCount == 1 },
                )
            }
        } finally {
            release.complete(Unit)
            onMain(main) { client.close() }
            main.cancel()
        }
    }

    private fun admissionGatePlugin(
        triggerText: String,
        entered: kotlinx.coroutines.CompletableDeferred<Unit>,
        release: kotlinx.coroutines.CompletableDeferred<Unit>,
    ) = object : AppServerPlugin {
        override val id = "v3-admission-gate"
        override fun apply(ctx: PluginContext) {
            ctx.prepareInput { _, text, _ ->
                if (text == triggerText) {
                    entered.complete(Unit)
                    release.await()
                }
                text
            }
        }
    }

    @Test
    fun voiceUsageWritesPeripherallyNeverEntersLogDbAndServesViaVoiceUsageRoute() {
        VoiceUsageStore.clear(app)
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, bothyConfig(ignoredPlugins = emptySet(), simulatedBackend = true, simulatedModel = ::fixtureModel))
        val client = ServerClient(AppServer.connect(app), ClientInfo("d11-test"), scope = main)
        try {
            val threadId = onMain(main) { exercisePeripheralVoiceUsageAndRoutes(client) }
            assertLogDbHasNoVoiceUsageOrFacts(threadId)
        } finally {
            onMain(main) { client.close() }
            main.cancel()
        }
    }

    private suspend fun exercisePeripheralVoiceUsageAndRoutes(client: ServerClient): String {
        client.connect()
        client.request(ClientRequests.THREAD_START, Empty)
        withTimeout(10_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
        val id = client.state.value.activeSessionId
        val judge = usageTrackedJudge(app, "voice-judge-model") { onUsage ->
            VoiceTurnJudge {
                onUsage(120, 15)
                VoiceJudgment(0.9, 0.0, 0.9)
            }
        }
        judge.judge(VoiceJudgeRequest(VoiceTurnSnapshot(1, "test", emptyList(), 100, 100, asrFinal = true), emptyList()))
        VoiceUsageStore.record(app, "doubao-seeduplex", ModelUsage(requests = 1, inputTokens = 500, outputTokens = 80))
        VoiceUsageStore.record(app, "voice-ack-model", ModelUsage(requests = 1, inputTokens = 40, outputTokens = 10))
        client.request(ClientRequests.TURN_START, TurnStartParams("core turn with peripheral voice usage", threadId = id))
        withTimeout(15_000) {
            while (client.state.value.isRunning || client.state.value.items.none {
                (it as? ConversationItem.MessageItem)?.role == TranscriptRole.ASSISTANT && it.content.contains("parity-reply")
            }) delay(10)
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
        return id
    }

    private fun assertLogDbHasNoVoiceUsageOrFacts(threadId: String) {
        runBlocking(Dispatchers.IO) {
            val rt = AgentRuntimeBuilder.create().storage(root).buildStore()
            try {
                val events = rt.hostLog.events() + rt.diagnostics.querySessionEvents(SessionEventQuery(threadId))
                val payloads = events.map { it.payload.toString() }
                assertTrue(
                    "D11: log.db must contain zero voice.* usage records",
                    payloads.none {
                        "voice.judge" in it || "voice.realtime" in it || "voice.ack" in it ||
                            "doubao-seeduplex" in it || "voice-judge-model" in it || "voice-ack-model" in it
                    },
                )
                assertTrue(
                    "D5: log.db must contain zero voice/* facts",
                    events.none { (it.payload as? SessionEventPayload.Fact)?.ns == "voice" },
                )
            } finally {
                rt.closeAndJoin()
            }
        }
    }

    private data class TurnOutcome(
        val reply: String,
        val voiceRunning: Boolean,
        val coreRunning: Boolean,
        val runFinishedCount: Int,
        val voiceFactCount: Int,
        val voiceUsageRecordCount: Int,
    )

    private fun runTextTurn(
        config: cc.noharry.agent.appserver.server.AppServerConfig,
        prompt: String,
    ): TurnOutcome {
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        AppServer.install(app, config)
        val client = ServerClient(AppServer.connect(app), ClientInfo("detachment-test"), scope = main)
        return try {
            val (threadId, reply, voiceRunning, coreRunning) = onMain(main) {
                client.connect()
                client.request(ClientRequests.THREAD_START, Empty)
                withTimeout(10_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
                val id = client.state.value.activeSessionId
                val plugins = ServerLink.request(PluginRequests.LIST, Empty).plugins
                withTimeout(5_000) { while (ServerLink.currentThread() != id) delay(10) }
                assertEquals("ServerLink must be attached via bothy-core even without voice", id, ServerLink.currentThread())
                val voiceOn = plugins.any { it.id == "voice" && it.running }
                val coreOn = plugins.any { it.id == "bothy-core" && it.running }
                client.request(ClientRequests.TURN_START, TurnStartParams(prompt, threadId = id))
                withTimeout(15_000) {
                    while (client.state.value.isRunning ||
                        client.state.value.sessions.none { it.sessionId == id && it.turnCount >= 1 } ||
                        client.state.value.items.none {
                            (it as? ConversationItem.MessageItem)?.role == TranscriptRole.ASSISTANT &&
                                it.content.contains("parity-reply")
                        }
                    ) delay(10)
                }
                val answer = client.state.value.items
                    .filterIsInstance<ConversationItem.MessageItem>()
                    .last { it.role == TranscriptRole.ASSISTANT }
                    .content
                Quad(id, answer, voiceOn, coreOn)
            }
            runBlocking(Dispatchers.IO) {
                val rt = AgentRuntimeBuilder.create().storage(root).buildStore()
                try {
                    val events = rt.diagnostics.querySessionEvents(SessionEventQuery(threadId))
                    val hostEvents = rt.hostLog.events()
                    val all = events + hostEvents
                    TurnOutcome(
                        reply = reply,
                        voiceRunning = voiceRunning,
                        coreRunning = coreRunning,
                        runFinishedCount = events.count { it.payload is SessionEventPayload.RunFinished },
                        voiceFactCount = all.count { (it.payload as? SessionEventPayload.Fact)?.ns == "voice" },
                        voiceUsageRecordCount = all.count { "voice.judge" in it.payload.toString() || "voice.realtime" in it.payload.toString() || "voice.ack" in it.payload.toString() },
                    )
                } finally {
                    rt.closeAndJoin()
                }
            }
        } finally {
            onMain(main) { client.close() }
            main.cancel()
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun fixtureModel(): ModelClient = object : ModelClient {
        override fun complete(request: ModelRequest) = flowOf(
            ModelEvent.ToolCall("done", "finish", """{"response":"parity-reply","outcome":"success"}"""),
            ModelEvent.Completed,
        )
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
