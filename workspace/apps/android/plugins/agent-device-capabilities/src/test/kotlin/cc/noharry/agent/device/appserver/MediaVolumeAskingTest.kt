package cc.noharry.agent.device.appserver

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.model.WireModelClientSpec
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MediaVolumeAskingTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun freshState() {
        app.getSharedPreferences("device_tools_config", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() = runBlocking { AppServerTesting.reset() }

    @Test
    fun mediaCallActsClassifiesGetAsReadOnly() {
        assertEquals(false, mediaCallActs("media.volume", """{"action":"get"}"""))
        assertNull(mediaCallActs("media.volume", """{"action":"set","percent":30}"""))
        assertNull(mediaCallActs("media.control", """{"action":"pause"}"""))
    }

    @Test
    fun mediaVolumeToolRunsThroughCanonicalAppServerApprovalFlow() = runBlocking {
        DeviceToolsPlugin.bindContext(app)
        val asked = mutableListOf<String>()
        val host = AndroidAppServerHost.install(
            context = app,
            clientFactory = WireModelClientFactory { _: WireModelClientSpec -> VolumeScriptModel },
            serverName = "media-volume-test",
            profilePolicy = ProfilePermissionPolicy(maxApprovalPolicy = ApprovalPolicy.ASK),
            plugins = listOf(DeviceToolsPlugin),
            discoverManifestPlugins = false,
        )
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(
            channel = host.openInProcessChannel(),
            scope = scope,
            onApprovalRequest = { req ->
                asked += req.tool
                ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
            },
        )
        try {
            client.initialize(InitializeParams("media-volume-test", "1.0"))
            val s1 = client.createSession(SessionCreateParams(title = "ask")).sessionId
            client.subscribe(s1, focus = true)
            val done1 = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == s1 }
            }
            client.startTurn(TurnStartParams(s1, "volume set"))
            val res1 = withTimeout(15_000L) { done1.await() }
            assertTrue("expected approval prompt for mutating volume tool, got $asked", asked.any { it.contains("media.volume") || it.contains("media_volume") })
            assertTrue("expected volume payload in answer: ${res1.finalResponse}", res1.finalResponse.contains("volumePercent"))

            client.setConfigOption(ConfigSetOptionParams("approvalMode", JsonPrimitive(ApprovalMode.DENY_ALL.name)))
            val s2 = client.createSession(SessionCreateParams(title = "deny")).sessionId
            client.subscribe(s2, focus = true)
            val askedBeforeDeny = asked.size
            val done2 = scope.async(start = CoroutineStart.UNDISPATCHED) {
                client.notificationsOf(ServerNotifications.TURN_COMPLETED).first { it.sessionId == s2 }
            }
            client.startTurn(TurnStartParams(s2, "volume set"))
            val res2 = withTimeout(15_000L) { done2.await() }
            assertEquals(askedBeforeDeny, asked.size)
            assertFalse("DENY_ALL must block mutating volume tool: ${res2.finalResponse}", res2.finalResponse.contains("volumePercent"))
        } finally {
            client.close()
            scope.cancel()
        }
    }

    private object VolumeScriptModel : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private val seq = AtomicLong(0L)

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val lastTool = request.messages.lastOrNull { it.role == "tool" }
            if (lastTool != null) {
                emit(ModelEvent.TextDelta(lastTool.content))
                emit(ModelEvent.Completed)
                return@flow
            }
            val toolName = request.tools.firstOrNull { it.name.endsWith("media_volume") || it.name == "media.volume" }?.name
                ?: error("media.volume tool not found in ${request.tools.map { it.name }}")
            val callId = "call-${seq.incrementAndGet()}"
            emit(ModelEvent.ToolCall(callId, toolName, """{"action":"set","percent":30}"""))
            emit(ModelEvent.Completed)
        }
    }
}
