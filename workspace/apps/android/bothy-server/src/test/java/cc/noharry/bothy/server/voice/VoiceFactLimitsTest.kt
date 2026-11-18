@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import cc.noharry.bothy.voice.VoiceHandOver
import cc.noharry.bothy.voice.VoiceHandOverMode
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real plugin facts, with no microphone or speech service. Limits apply before anything reaches SQLite. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class VoiceFactLimitsTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var host: PluginHost
    private lateinit var ctx: PluginContext
    private val root get() = File(app.noBackupFilesDir, "app-server")

    @After fun close() { if (::host.isInitialized) host.setEnabled("voice", false); AppServerTesting.reset() }

    @Test fun heardAndPlayedTextAreBoundedWithoutSplittingASurrogatePair() = runBlocking {
        start()
        VoiceHistory.heard(VoiceHandOver("a".repeat(1999) + "😀tail", VoiceHandOverMode.NEW_TURN), "fixture")
        VoiceHistory.spoken("b".repeat(399) + "😀tail", "FINAL")
        withStore { runtime ->
            withTimeout(5000) { while (facts(runtime).size < 2) delay(5) }
            val rows = facts(runtime).associateBy { (it.payload as SessionEventPayload.Fact).kind }
            assertEquals("a".repeat(1999), text(rows.getValue("heard")))
            assertEquals("b".repeat(399), text(rows.getValue("spoken")))
            assertTrue(rows.values.all { event ->
                val body = (event.payload as SessionEventPayload.Fact).body as SessionJson.Object
                body.values.keys.none { it in setOf("audio", "wav", "pcm") }
            })
        }
    }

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

    @Test fun frequentVoicePostsAllowThirtyThenRefillOnePerSecond() = runBlocking {
        start()
        repeat(31) { VoiceHistory.heard(VoiceHandOver("heard-$it", VoiceHandOverMode.NEW_TURN), "fixture") }
        withStore { runtime ->
            withTimeout(5000) { while (facts(runtime).size < 30) delay(5) }
            assertEquals(30, facts(runtime).size)
            delay(1100)
            VoiceHistory.heard(VoiceHandOver("after-refill", VoiceHandOverMode.NEW_TURN), "fixture")
            withTimeout(5000) { while (facts(runtime).size < 31) delay(5) }
            assertEquals(31, facts(runtime).size)
            assertEquals("after-refill", text(facts(runtime).last()))
        }
    }

    @Test fun voiceCredentialsAreRegisteredBeforeTheFirstDurableFact() = runBlocking {
        val secret = "fixture-only-voice-credential-0123456789"
        File(app.noBackupFilesDir, "jev-api-key").apply { parentFile.mkdirs(); writeText(secret) }
        start()
        VoiceHistory.accepted(VoiceHandOver("Please keep $secret private", VoiceHandOverMode.NEW_TURN), VoiceHistory.target())
        withStore { runtime ->
            val stored = facts(runtime).single()
            assertFalse(text(stored).contains(secret))
            assertTrue(text(stored).contains("Please keep"))
        }
    }

    private fun start() {
        host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "voice"
            override fun apply(context: PluginContext) {
                ctx = object : PluginContext by context { override fun currentThread() = "voice-fixture" }
                VoiceHistory.attach(ctx)
            }
        }))
        host.setEnabled("voice", true); host.startAll()
    }
    private suspend fun facts(runtime: AgentRuntime) = runtime.diagnostics.querySessionEvents(
        SessionEventQuery("voice-fixture", types = setOf(SessionEventType.FACT)))
    private fun text(event: SessionEvent): String = (((event.payload as SessionEventPayload.Fact).body as SessionJson.Object)
        .values.getValue("text") as SessionJson.Text).value
    private suspend fun <T> withStore(block: suspend (AgentRuntime) -> T): T = withContext(Dispatchers.IO) {
        val runtime = AgentRuntimeBuilder.create().storage(root).buildStore()
        try { block(runtime) } finally { runtime.closeAndJoin() }
    }
}
