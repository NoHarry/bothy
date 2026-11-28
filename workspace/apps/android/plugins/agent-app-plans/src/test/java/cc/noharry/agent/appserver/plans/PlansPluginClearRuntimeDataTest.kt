@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.PresentationReports
import cc.noharry.agent.appserver.protocol.PresentationState
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.AppServer
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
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
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies D4 with the REAL [PlansPlugin] (not a stand-in plugin) through the real `data/clear` protocol route:
 * - [PlansPlugin.preserveHostDataOnClear] is `true`.
 * - Clearing runtime data deletes conversations while preserving real plans, plan history,
 *   and queued/pending plan deliveries in `log.db` across clear.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class PlansPluginClearRuntimeDataTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root get() = File(app.noBackupFilesDir, "app-server")
    private lateinit var client: ServerClient

    @After
    fun tearDown() {
        if (::client.isInitialized) onMain { client.close() }
        main.cancel()
        PlanRunner.forgetBook()
        AppServerTesting.reset()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun realPlansPluginPlansHistoryAndQueuedDeliveriesSurviveClearRuntimeData() {
        PlanRunner.forgetBook()
        val realPlugin = PlansPlugin()
        assertTrue("D4: real PlansPlugin must opt in via preserveHostDataOnClear", realPlugin.preserveHostDataOnClear)
        installServer(realPlugin)

        val (oldThreadId, planId, queuedKey) = onMain { seedConversationAndQueuedPlan() }
        val result = onMain { client.request(SettingsRequests.DATA_CLEAR, DataClearParams()) }
        assertTrue("data/clear must succeed", result.cleared)

        assertClearedConversationAndPreservedPlans(oldThreadId, planId, queuedKey)
    }

    private fun installServer(realPlugin: PlansPlugin) {
        app.getSharedPreferences("app_server_plugins", Context.MODE_PRIVATE).edit().putBoolean("plans", true).commit()
        AppServer.install(
            app,
            AppServerConfig(
                name = "plans-clear-d4-test",
                approvals = ConfirmationMode.ALLOW_ALL_SESSION,
                plugins = listOf(realPlugin),
                simulatedBackend = true,
                simulatedModel = {
                    object : ModelClient {
                        override fun complete(request: ModelRequest) = flowOf(
                            ModelEvent.ToolCall("done", "finish", """{"response":"done","outcome":"success"}"""),
                            ModelEvent.Completed,
                        )
                    }
                },
            ),
        )
        client = ServerClient(
            AppServer.connect(app),
            ClientInfo("plans-d4-test"),
            ClientCapabilities(presentation = true),
            scope = main,
        )
    }

    private suspend fun seedConversationAndQueuedPlan(): Triple<String, String, String> {
        client.connect()
        client.notify(PresentationReports.STATE, PresentationState(ready = true, readingUntilEpochMillis = Long.MAX_VALUE))
        delay(50)
        client.request(ClientRequests.THREAD_START, Empty)
        withTimeout(10_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
        val threadId = client.state.value.activeSessionId
        client.request(ClientRequests.TURN_START, TurnStartParams("temporary conversation to clear", threadId = threadId))
        withTimeout(15_000) {
            while (client.state.value.isRunning || client.state.value.items.none {
                (it as? ConversationItem.MessageItem)?.role == TranscriptRole.ASSISTANT
            }) delay(10)
        }
        PlanRunner.loadPlans()
        val made = PlanRunner.write(app) {
            it.add("Morning reminder", "Take umbrella", null, PlanTrigger.Once(System.currentTimeMillis() - 100), null, emptyList())
        }.getOrThrow()
        PlanRunner.check(app)
        withTimeout(10_000) { while (client.state.value.plans.none { it.id == made.id }) delay(10) }
        val queuedKey = awaitQueuedDeliveryKey("plans:${made.id}:")
        return Triple(threadId, made.id, queuedKey)
    }

    private suspend fun awaitQueuedDeliveryKey(prefix: String): String {
        var found: String? = null
        withTimeout(10_000) {
            while (found == null) {
                val rt = AgentRuntimeBuilder.create().storage(root).buildStore()
                try {
                    found = rt.hostLog.events()
                        .mapNotNull { it.payload as? SessionEventPayload.DeliveryQueued }
                        .firstOrNull { it.key.startsWith(prefix) }
                        ?.key
                } finally {
                    rt.closeAndJoin()
                }
                if (found == null) delay(25)
            }
        }
        return found!!
    }

    private fun assertClearedConversationAndPreservedPlans(oldThreadId: String, planId: String, queuedKey: String) {
        runBlocking(Dispatchers.IO) {
            val rt = AgentRuntimeBuilder.create().storage(root).buildStore()
            try {
                assertFalse("old conversation must be deleted", rt.listThreads().any { it.id == oldThreadId })
                val hostEvents = rt.hostLog.events()
                val planFacts = hostEvents.mapNotNull { it.payload as? SessionEventPayload.Fact }.filter { it.ns == "plans" }
                assertTrue("real plan definition facts must survive data/clear", planFacts.any { planId in it.body.toString() })
                assertTrue("real plan fired history must survive data/clear", planFacts.any { it.kind == "fired" && planId in it.body.toString() })
                val queued = hostEvents.mapNotNull { it.payload as? SessionEventPayload.DeliveryQueued }
                assertTrue("queued plan delivery must survive data/clear", queued.any { it.key == queuedKey })
            } finally {
                rt.closeAndJoin()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val deferred = main.async { block() }
        val until = System.currentTimeMillis() + 25_000
        while (!deferred.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        return deferred.getCompleted()
    }
}
