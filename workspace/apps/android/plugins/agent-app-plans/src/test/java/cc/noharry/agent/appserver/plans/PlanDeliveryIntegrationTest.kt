@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.plans

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.appendAppDeliveryRecord
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Actual plans plugin -> MCP HTTP action -> RuntimeSession's durable P12 queue and recorded turn. Its SDK level
 * differs from the plans fixtures' API 28, so this process-wide server starts with fresh singletons.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PlanDeliveryIntegrationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val calls = AtomicInteger()
    private val models = AtomicInteger()
    private val serverFailure = AtomicReference<Throwable?>()
    private lateinit var ctx: PluginContext
    private lateinit var client: ServerClient
    private lateinit var http: HttpServer
    private lateinit var mcp: String
    private val root get() = File(app.noBackupFilesDir, "app-server")
    private fun ledger() = PlanLedger(ctx.facts, File(app.filesDir, "plans/plans.json"))

    @Test fun queuedFiringsSurviveRestartWithoutRepeatingTheMcpAndOnlySuccessfulDeliveryCreatesReminderHistory() {
        PlanRunner.forgetBook()
        startHttp()
        mcp = AppServerTesting.saveMcpServer(app, McpServerDraft(null, "Fixture device", McpServerKind.HTTP,
            url = "http://127.0.0.1:${http.address.port}/mcp", preferredId = "fixture-device")).getOrThrow()
        try {
            start(holding = true)
            val first = onMain { createAndFire("first", "First preserved reminder") }
            val firstKey = "plans:${first.id}:${first.lastDueAtMillis}"
            onMain { assertPending(first, firstKey, effects = 1) }
            restart(holding = false)
            onMain {
                awaitDone(firstKey)
                assertComplete(first.id, firstKey, "First preserved reminder")
                PlanRunner.check(app)
                PlanRunner.check(app)
                assertEquals(1, calls.get())
            }
            restart(holding = false)
            onMain {
                PlanRunner.check(app)
                assertComplete(first.id, firstKey, "First preserved reminder")
                assertEquals(1, calls.get())
                client.notify(PresentationReports.STATE, PresentationState(ready = true, readingUntilEpochMillis = Long.MAX_VALUE))
                delay(50)
            }
            val dropped = onMain { createAndFire("dropped", "A reminder that was dropped") }
            val droppedKey = "plans:${dropped.id}:${dropped.lastDueAtMillis}"
            onMain { dropAndCheck(dropped, droppedKey) }
            restart(holding = false)
            onMain { assertDropSurvivesRestart(dropped, droppedKey) }
            assertNull(serverFailure.get())
        } finally {
            if (::client.isInitialized) onMain {
                runCatching { client.request(PluginRequests.SET, PluginSetParams("plans", false)) }
                client.close()
            }
            AppServerTesting.reset()
            AppServerTesting.deleteMcpServer(app, mcp)
            http.stop(0)
            scope.cancel()
        }
    }

    private suspend fun assertPending(plan: Plan, key: String, effects: Int) {
        assertOrder(hostEvents(), plan.id, key, completed = false)
        val state = ledger().state()
        assertEquals(1, state.history.count { it.planId == plan.id }) // action result only
        assertTrue(state.history.none { it.planId == plan.id && it.note.code in reminded })
        assertTrue(PlanRunner.history.value.none { it.planId == plan.id && it.note.code in reminded })
        assertEquals(effects, calls.get())
    }

    private suspend fun dropAndCheck(plan: Plan, key: String) {
        assertPending(plan, key, effects = 2)
        // The queue does not naturally emit DROPPED; exercise its canonical terminal record while it is blocked.
        withStore { it.appendAppDeliveryRecord(SessionEventPayload.DeliveryDone(key,
            client.state.value.activeSessionId, null, "DROPPED")) }
        client.notify(PresentationReports.STATE, PresentationState(ready = true))
        withTimeout(10_000) { while (key !in ledger().state().delivered) delay(10) }
        PlanRunner.check(app)
        val state = ledger().state()
        assertTrue(state.history.none { it.planId == plan.id && it.note.code in reminded })
        assertEquals(1, state.history.count { it.planId == plan.id }) // action result remains
        assertEquals(2, calls.get())
        assertEquals(0, models.get())
    }

    private suspend fun assertDropSurvivesRestart(plan: Plan, key: String) {
        PlanRunner.check(app)
        val state = ledger().state()
        assertTrue(key in state.delivered)
        assertTrue(state.history.none { it.planId == plan.id && it.note.code in reminded })
        val events = hostEvents()
        assertTrue(events.none { (it.payload as? SessionEventPayload.DeliveryClaimed)?.key == key })
        assertEquals("DROPPED", events.mapNotNull { it.payload as? SessionEventPayload.DeliveryDone }.single { it.key == key }.outcome)
        assertEquals(2, calls.get())
    }

    private fun start(holding: Boolean) {
        // A process stops its plugins without changing the person's enabled preference.
        app.getSharedPreferences("app_server_plugins", Context.MODE_PRIVATE).edit().putBoolean("plans", true).commit()
        AppServer.install(app, AppServerConfig("plan-delivery-test", approvals = ConfirmationMode.ALLOW_ALL_SESSION,
            simulatedBackend = true, simulatedModel = { object : ModelClient {
                override fun complete(request: ModelRequest) = flowOf(ModelEvent.ToolCall("finish", "finish", """{"response":"done"}"""), ModelEvent.Completed)
                    .also { models.incrementAndGet() }
            } }, plugins = listOf(object : AppServerPlugin {
                override val id = "plans"
                override fun apply(context: PluginContext) { ctx = context; PlansPlugin().apply(context) }
            })))
        client = ServerClient(AppServer.connect(app), ClientInfo("plan-delivery-test"), ClientCapabilities(presentation = true), scope)
        onMain {
            client.connect()
            client.notify(PresentationReports.STATE, PresentationState(ready = true,
                readingUntilEpochMillis = if (holding) Long.MAX_VALUE else 0))
            delay(50)
            withTimeout(10_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
            PlanRunner.loadPlans()
        }
    }
    private fun restart(holding: Boolean) {
        onMain {
            client.request(PluginRequests.SET, PluginSetParams("plans", false))
            client.close()
            AppServerTesting.reset() // invalidates workers, joins the store, preserves all durable records
            PlanRunner.forgetBook()
        }
        start(holding)
    }
    private suspend fun createAndFire(title: String, message: String): Plan {
        val due = System.currentTimeMillis() - 100
        val made = PlanRunner.write(app) { it.add(title, message, null, PlanTrigger.Once(due), null,
            listOf(PlanAction(mcp, "set_light", buildJsonObject { put("value", title) }, "Fixture light"))) }.getOrThrow()
        PlanRunner.check(app)
        withTimeout(10_000) { while (ledger().state().queued.none { it.startsWith("plans:${made.id}:") }) delay(10) }
        return ledger().state().plans.single { it.id == made.id }
    }
    private suspend fun awaitDone(key: String) = withTimeout(10_000) {
        while (hostEvents().none { (it.payload as? SessionEventPayload.DeliveryDone)?.key == key }) delay(10)
    }
    private suspend fun assertComplete(planId: String, key: String, message: String) {
        val events = hostEvents()
        assertOrder(events, planId, key, completed = true)
        val done = events.mapNotNull { it.payload as? SessionEventPayload.DeliveryDone }.single { it.key == key }
        assertEquals("RECORDED", done.outcome)
        withStore { runtime ->
            val turn = runtime.diagnostics.querySessionEvents(SessionEventQuery(done.thread, turnId = done.turn))
            assertEquals("RECORDED", (turn.single { it.payload is SessionEventPayload.RunStarted }.payload as SessionEventPayload.RunStarted).kind)
            val end = turn.single { (it.payload as? SessionEventPayload.RunFinished)?.recovered == false }
            assertTrue(runtime.diagnostics.logStatus(done.thread).durableSeq >= end.seq)
            assertEquals(1, runtime.resumeThread(done.thread).items().filterIsInstance<cc.noharry.agent.ThreadItem.AgentMessage>().count { message in it.text })
        }
        val state = ledger().state()
        assertEquals(1, state.plans.single { it.id == planId }.firedCount)
        assertEquals(1, state.history.count { it.planId == planId && it.note.code in reminded })
        assertEquals(2, state.history.count { it.planId == planId })
        // This is the history the plugin publishes, refreshed by the real P12 completion without another check().
        withTimeout(10_000) {
            while (PlanRunner.history.value.count { it.planId == planId } != 2) delay(10)
        }
        assertEquals(1, PlanRunner.history.value.count { it.planId == planId && it.note.code in reminded })
    }
    private fun assertOrder(events: List<SessionEvent>, id: String, key: String, completed: Boolean) {
        fun fact(kind: String) = events.single { e -> (e.payload as? SessionEventPayload.Fact)?.let {
            it.ns == "plans" && it.kind == kind && (it.body as SessionJson.Object).values["planId"] == SessionJson.Text(id)
        } == true }
        val fired = fact("fired")
        val action = fact("action")
        val result = fact("action.done")
        val body = (result.payload as SessionEventPayload.Fact).body as SessionJson.Object
        assertEquals(SessionJson.Text("OK"), body.values["code"])
        assertEquals(SessionJson.Bool(true), body.values["ok"])
        val queued = events.single { (it.payload as? SessionEventPayload.DeliveryQueued)?.key == key }
        assertTrue(fired.seq < action.seq && action.seq < result.seq && result.seq < queued.seq)
        val claims = events.filter { (it.payload as? SessionEventPayload.DeliveryClaimed)?.key == key }
        val done = events.filter { (it.payload as? SessionEventPayload.DeliveryDone)?.key == key }
        if (completed) {
            assertEquals(1, claims.size); assertEquals(1, done.size)
            assertTrue(queued.seq < claims.single().seq && claims.single().seq < done.single().seq)
        } else { assertTrue(claims.isEmpty()); assertTrue(done.isEmpty()) }
    }
    private suspend fun hostEvents(): List<SessionEvent> = withStore { it.hostLog.events() }
    private suspend fun <T> withStore(block: suspend (cc.noharry.agent.AgentRuntime) -> T): T = withContext(Dispatchers.IO) {
        val runtime = AgentRuntimeBuilder.create().storage(root).buildStore()
        try { block(runtime) } finally { runtime.closeAndJoin() }
    }
    private fun startHttp() {
        http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/mcp") { exchange ->
            try {
                val request = Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
                val method = request["method"]?.jsonPrimitive?.content.orEmpty()
                if (request["id"] == null) { exchange.sendResponseHeaders(202, -1); exchange.close(); return@createContext }
                val result = when (method) {
                    "initialize" -> """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"fixture-device","version":"1"}}"""
                    "tools/list" -> """{"tools":[{"name":"set_light","description":"Sets the fixture light","inputSchema":{"type":"object","properties":{"value":{"type":"string"}}}}]}"""
                    "resources/list" -> """{"resources":[]}"""
                    "tools/call" -> { calls.incrementAndGet(); """{"content":[{"type":"text","text":"done"}],"isError":false}""" }
                    else -> "{}"
                }
                val bytes = """{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""".toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            } catch (error: Throwable) { serverFailure.set(error); exchange.sendResponseHeaders(500, -1); exchange.close() }
        }
        http.start()
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val result = scope.async { block() }
        val until = System.currentTimeMillis() + 40_000
        while (!result.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5)); Thread.sleep(5)
        }
        return result.getCompleted()
    }
    private val reminded = setOf("PLANS_NOTE_REMINDED", "PLANS_NOTE_LATE", "PLANS_NOTE_HANDED")
}
