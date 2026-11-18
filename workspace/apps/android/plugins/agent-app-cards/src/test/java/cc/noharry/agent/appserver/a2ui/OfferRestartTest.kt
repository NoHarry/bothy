@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.a2ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.appserver.runtime.PreviousExchange
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LogProjectionHarness
import cc.noharry.agent.spi.*
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A checked call survives process-owned cache teardown; a later conversation turn makes it stale. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class OfferRestartTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var host: PluginHost
    private lateinit var log: OffersLog
    private val root get() = File(app.noBackupFilesDir, "app-server")

    @After fun close() { if (::host.isInitialized) host.setEnabled("cards", false); OfferStore.clear(); AppServerTesting.reset() }

    @Test fun checkedToolArgumentsAndTheSelectedCallSurviveTwoRestartsWithoutRebinding() = runBlocking {
        open()
        val tool = object : ToolProvider {
            override val providerId = "fixture-lamp"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun listTools() = listOf(ToolDescriptor("set", "Set lamp",
                """{"type":"object","required":["color"],"properties":{"color":{"type":"string","enum":["blue","red"]}}}"""))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = error("registration must not execute tools")
        }
        val provider = OfferToolProvider(BindableTools(listOf(tool)), persist = log::update)
        val registered = provider.callTool(OFFER_OPTIONS_TOOL, """{"options":[{"label":"Blue","tool":"set","arguments":{"color":"blue"}},{"label":"Red","tool":"set","arguments":{"color":"red"}}]}""",
            ToolCallContext("owner", "offer-turn", "offer-turn"))
        assertTrue(registered.resultJson, registered.success)
        restart()
        val offer = log.view.thread("owner").offered()!!
        assertEquals(listOf("Blue", "Red"), offer.options.map { it.label })
        val previous = PreviousExchange("owner", "offer-turn", "pick a color", "1. Red\n2. Blue", "COMPLETED", "SUCCESS")
        val input = log.prepareInput("owner", "2", previous)!!
        restart()
        val restored = log.view.thread("owner")
        assertEquals("Blue", restored.pick!!.label)
        assertEquals("""{"color":"blue"}""", restored.pick!!.calls.single().argumentsJson)
        assertEquals("mcp__fixture-lamp__set", restored.pick!!.calls.single().qualifiedName)
        assertEquals(input, restored.pick!!.input)
        assertNull(log.view.thread("another").offer)
        withStore { runtime ->
            val events = runtime.diagnostics.querySessionEvents(SessionEventQuery("owner"))
            LogProjectionHarness.check(OffersProjection, events, restored, snapshots = events.size)
            assertEquals(1, events.count { (it.payload as? SessionEventPayload.Fact)?.kind == "pick" })
            runtime.resumeThread("owner").record(RecordedTurn("unrelated", "done", "fixture", turnId = "new-turn"))
        }
        restart()
        assertNull(log.view.thread("owner").offered())
        assertNull(log.prepareInput("owner", "2", previous))
    }

    private fun open() {
        host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "cards"
            override fun apply(context: PluginContext) { log = OffersLog(context.facts) }
        }))
        host.setEnabled("cards", true); host.startAll()
    }
    private fun restart() { host.setEnabled("cards", false); AppServerTesting.reset(); OfferStore.clear(); open() }
    private suspend fun <T> withStore(block: suspend (cc.noharry.agent.AgentRuntime) -> T): T = withContext(Dispatchers.IO) {
        val runtime = AgentRuntimeBuilder.create().storage(root).buildStore()
        try { block(runtime) } finally { runtime.closeAndJoin() }
    }
}
