@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.pages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.jsonrpc.*
import cc.noharry.agent.appserver.runtime.RunFacts
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.*
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PageLogRestoreTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var facts: PluginFacts
    private var host = PluginHost(app, listOf(plugin()))

    @After fun stop() { host.setEnabled("pages", false); AppServerTesting.reset() }

    @Test fun aPrunedPageIsReadFromItsToolCallAfterTheStoreReopens() = runBlocking {
        host.setEnabled("pages", true); host.startAll()
        val html = "<p>" + "person's full page ".repeat(3000) + "</p>"
        val args = buildJsonObject { put("title", "A preserved page"); put("html", html) }.toString()
        val tool = host.additions.runTools.flatMap { it(RunFacts(app, "draw", child = false, webSearch = false,
            subagentTypes = emptySet(), appInFront = true)) }.single()
        val calls = AtomicInteger()
        val model = object : ModelClient {
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override fun complete(request: ModelRequest) = flow {
                if (calls.getAndIncrement() == 0) emit(ModelEvent.ToolCall("page", "mcp__pages__show_html", args))
                else emit(ModelEvent.ToolCall("done", "finish", """{"response":"drawn","outcome":"success"}"""))
                emit(ModelEvent.Completed)
            }
        }
        val runtime = AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).model(model)
            .settings(LoopSettings(backendTools = BackendTools.DIRECT)).tools(tool).buildAsync()
        val reference: String
        try {
            val result = runtime.startThread(ThreadOptions(threadId = "owner", approvalPolicy = ApprovalPolicy.APPROVE_ALL)).run("draw")
            assertEquals(result.toString(), TurnStatus.COMPLETED, result.status)
            val events = runtime.diagnostics.querySessionEvents(SessionEventQuery("owner"))
            LogProjectionHarness.check(PageProjection, events)
            val event = events.mapNotNull {
                it.payload as? SessionEventPayload.ToolResult
            }.single { it.callId == "page" }
            reference = Json.parseToJsonElement(event.content).jsonObject["page"]!!.jsonPrimitive.content
        } finally { runtime.closeAndJoin() }
        repeat(MAX_KEPT_PAGES + 1) { saveDrawnPage(app, "owner", "<p>new $it</p>") }
        assertNull(readDrawnPage(app, reference))
        host.setEnabled("pages", false); AppServerTesting.reset()
        host = PluginHost(app, listOf(plugin())); host.setEnabled("pages", true); host.startAll()
        val request = JsonRpcRequest(id = JsonPrimitive("read"), method = PageRequests.READ.name,
            params = ProtocolJson.encodeToJsonElement(PageRequests.READ.params, PageReadParams(reference)))
        val answer = host.additions.routes.getValue(PageRequests.READ.name)(request)
        assertEquals(html, ProtocolJson.decodeFromJsonElement(PageRequests.READ.result, answer).html)
        assertEquals(html, readDrawnPage(app, reference))
        assertTrue(File(app.filesDir, reference).isFile)
        assertEquals(MAX_KEPT_PAGES, File(app.filesDir, reference).parentFile!!.listFiles()!!.count { it.extension == "html" })
        File(app.filesDir, reference).delete()
        val clearingRead = object : PluginFacts by facts {
            override suspend fun event(threadId: String?, seq: Long): SessionEvent? {
                val event = facts.event(threadId, seq)
                deleteDrawnPages(app, "owner")
                return event
            }
        }
        assertNull(PageLog(app, clearingRead).read(reference))
        assertFalse(File(app.filesDir, reference).exists())
        assertEquals(html, PageLog(app, facts).read(reference))
    }
    private fun plugin() = object : AppServerPlugin {
        override val id = "pages"
        override fun apply(ctx: PluginContext) { facts = ctx.facts; PagesPlugin().apply(ctx) }
    }
}
