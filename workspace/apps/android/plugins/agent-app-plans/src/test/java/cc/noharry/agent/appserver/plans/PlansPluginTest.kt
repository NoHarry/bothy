package cc.noharry.agent.appserver.plans

import android.app.AlarmManager
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.PlanAction
import cc.noharry.agent.appserver.protocol.PlanDraft
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolCallContext
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PlansPluginTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms

    @Before
    fun cleanBefore() {
        PlanRunner.stop(app)
        PlanRunner.forgetBook()
        File(app.filesDir, "plans/plans.json").delete()
    }

    @After
    fun cleanAfter(): Unit = runBlocking {
        AppServerTesting.reset()
        PlanRunner.stop(app)
        PlanRunner.forgetBook()
        File(app.filesDir, "plans/plans.json").delete()
    }

    @Test
    fun plansPluginLifecycleRoutesAlarmAndContextContributorWorkEndToEnd() = runBlocking {
        val plugin = PlansPlugin(app)
        val host = AndroidAppServerHost.install(app, serverName = "plans-test", plugins = listOf(plugin), discoverManifestPlugins = false)
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("plans-test", "1.0"))
            assertTrue(ServerFeatures.PLANS in init.features)

            val futureAt = System.currentTimeMillis() + 3_600_000L
            val save = client.request(FeatureRequests.PLAN_CREATE, PlanDraft("拿快递", "下楼拿快递", null, PlanTrigger.Once(futureAt)))
            assertNull(save.error)

            val readMethod = RequestMethod(PlansPlugin.PLANS_READ_METHOD, cc.noharry.agent.appserver.protocol.Empty.serializer(), PlansReadResult.serializer())
            val read = client.request(readMethod, cc.noharry.agent.appserver.protocol.Empty)
            assertEquals(1, read.plans.size)
            val planId = read.plans.single().id
            assertEquals(1, alarms.size)

            val ctx = PlanContextContributor().contribute(ContextContributionRequest(SessionId("s1"), TurnId("t1"), maxChars = 4096))
            assertTrue(ctx.systemBlocks.joinToString("\n").contains("拿快递"))

            client.request(FeatureRequests.PLAN_SET_ENABLED, EnabledParams(planId, enabled = false))
            assertFalse(client.request(readMethod, cc.noharry.agent.appserver.protocol.Empty).plans.single().enabled)

            client.request(FeatureRequests.PLAN_DELETE, IdParams(planId))
            assertTrue(client.request(readMethod, cc.noharry.agent.appserver.protocol.Empty).plans.isEmpty())
            assertTrue(alarms.isEmpty())
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun planToolAndEffectsEnforcePolicyAndDeliverOnce() = runBlocking {
        val delivered = mutableListOf<String>()
        val actionsCalled = mutableListOf<String>()
        val sink = object : PlanDeliverySink {
            override suspend fun deliver(display: String, reply: String, modelText: String?, firingKey: String) {
                delivered += "$firingKey:$reply"
            }
        }
        val bridge = object : PlanMcpBridge {
            override suspend fun callAction(action: PlanAction): cc.noharry.agent.appserver.protocol.Finding? {
                actionsCalled += action.tool
                return null
            }
        }
        PlanRunner.start(app, bridge, sink) { ConfirmationMode.ASK_EVERY_TIME }
        val tool = PlanToolProvider(PlanHost(app, bridge) { PlanRunner.running })
        val res = tool.callTool(
            PLAN_TOOL,
            """{"action":"create","title":"喝水","message":"记得喝水","when":{"in_minutes":10}}""",
            ToolCallContext("s1", "r1", "t1"),
        )
        assertTrue(res.success)
        assertEquals(true, Json.parseToJsonElement(res.resultJson).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull)

        val ledger = PlanLedger(File(app.filesDir, "plans/effects-test.json"))
        val plan = ledger.change { it.add("到点提醒", "起来活动一下", null, PlanTrigger.Once(1000L), null) }.getOrThrow()
        ledger.recordFired(plan, 1000L, 1000L, late = false, reading = null)
        val effects = PlanEffects(
            ledger = ledger,
            policy = AutomationPolicy(emptyList()),
            mode = ConfirmationMode.ASK_EVERY_TIME,
            call = { bridge.callAction(it) },
            deliver = { sink.deliver(it.plan.title, it.plan.message, it.plan.instruction, it.key) },
        )
        effects.recover()
        effects.recover()
        assertEquals(1, delivered.size)
        assertTrue(actionsCalled.isEmpty())
    }
}
