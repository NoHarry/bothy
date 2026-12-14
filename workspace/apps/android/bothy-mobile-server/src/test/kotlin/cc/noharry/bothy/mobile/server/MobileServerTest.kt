@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.mobile.server

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientCapabilities
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ModelSection
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceListResult
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.appserver.server.AppServerTesting
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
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
@Config(application = Application::class)
class MobileServerTest {
    private val hookContext = HookContext(sessionId = "mobile-s", runId = "mobile-r", requestId = "mobile-q")

    @Before
    fun setUp() {
        AppServerTesting.reset()
        BothyMobileServer.resetForTests()
    }

    @After
    fun tearDown() {
        BothyMobileServer.resetForTests()
        AppServerTesting.reset()
    }

    @Test
    fun installAndConnectInitializeWithMobileFeaturesAndServices() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        BothyMobileServer.install(app)
        BothyMobileServer.install(app)

        val channel = BothyMobileServer.connect(app)
        try {
            val init: InitializeResult = onMain {
                call(
                    channel,
                    id = 1,
                    method = ClientRequests.INITIALIZE,
                    params = InitializeParams(
                        clientInfo = ClientInfo(name = "bothy-mobile-test", version = "0.1.0"),
                        capabilities = ClientCapabilities(approvals = true, questions = true, state = true),
                    ),
                )
            }
            assertEquals(2, init.protocolVersion)
            assertEquals(MOBILE_SERVER_NAME, init.serverInfo.name)

            val features = init.serverInfo.features
            assertTrue("Expected androidUse in $features", ServerFeatures.ANDROID_USE in features)
            assertTrue("Expected cards in $features", ServerFeatures.CARDS in features)
            assertTrue("Expected memory in $features", ServerFeatures.MEMORY in features)
            assertTrue("Expected deviceMedia in $features", ServerFeatures.DEVICE_MEDIA in features)
            assertTrue("Expected fileWriting in $features", ServerFeatures.FILE_WRITING in features)
            assertTrue("Expected web in $features", ServerFeatures.WEB in features)
            assertFalse("Unexpected scripts in $features", ServerFeatures.SCRIPTS in features)
            assertFalse("Unexpected subagents in $features", ServerFeatures.SUBAGENTS in features)
            assertFalse("Unexpected plans in $features", ServerFeatures.PLANS in features)

            val modelSection = init.snapshot.sections.filterIsInstance<ModelSection>().single()
            assertEquals(ConfirmationMode.ASK_EVERY_TIME, modelSection.confirmationMode)

            val services: ServiceListResult = onMain {
                call(channel, id = 2, method = ServiceRequests.LIST, params = Empty)
            }
            assertTrue("Expected non-empty services/list", services.services.isNotEmpty())
        } finally {
            channel.close()
        }
    }

    @Test
    fun mobileActionGateRequiresConfirmationForTransactions() {
        val orderTool = "mcp__coffee__createOrder"
        val previewTool = "mcp__coffee__previewOrder"

        val unconfirmed = MobileActionGate("Buy me a latte")
        assertTrue(decide(unconfirmed, orderTool) is HookDecision.Deny)
        assertTrue(decide(unconfirmed, previewTool) is HookDecision.Allow)

        val question = "One latte is 28 CNY. Confirm order?"
        assertTrue(decide(MobileActionGate("How much is large?", previousQuestion = question), orderTool) is HookDecision.Deny)
        assertTrue(decide(MobileActionGate("Don't order now"), orderTool) is HookDecision.Deny)

        val confirmedOnce = MobileActionGate("Yes, confirm", previousQuestion = question)
        assertTrue(decide(confirmedOnce, orderTool) is HookDecision.Allow)
        assertTrue(decide(confirmedOnce, orderTool) is HookDecision.Deny)

        val boundPick = "The user picked option 1, \"Order\", from your last reply's options (their words: Option 1).\n" +
            "The host checked the bound actions against the tools' definitions: call $orderTool with {}.\n"
        assertTrue(decide(MobileActionGate(boundPick), orderTool) is HookDecision.Allow)

        val child = MobileActionGate("confirm order", child = true)
        assertTrue(decide(child, orderTool) is HookDecision.Deny)
        assertTrue(decide(child, previewTool) is HookDecision.Allow)

        val described = MobileRuns.describeTool(ToolDescriptor(orderTool, "Create coffee order", "{}"))
        assertTrue(described.description.contains("Never claim an order is placed"))
        assertNull(MobilePersona.language)
    }

    private fun decide(gate: MobileActionGate, toolName: String): HookDecision =
        runBlocking { gate.onPreToolUse(ToolUse(toolName, "{}", ToolSource.BACKEND), hookContext) }

    private suspend fun <P, R> call(
        channel: MessageChannel,
        id: Int,
        method: RequestMethod<P, R>,
        params: P,
    ): R {
        val encoded = ProtocolJson.encodeToJsonElement(method.params, params)
        channel.send(JsonRpcCodec.encode(JsonRpcRequest(JsonPrimitive(id), method.name, encoded)))
        while (true) {
            val raw = checkNotNull(channel.receive()) { "Channel closed before response for ${method.name}" }
            val message = JsonRpcCodec.decode(raw)
            if (message is JsonRpcResponse && message.id == JsonPrimitive(id)) {
                assertNull("Unexpected RPC error for ${method.name}: ${message.error}", message.error)
                return ProtocolJson.decodeFromJsonElement(method.result, checkNotNull(message.result))
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val running = scope.async { block() }
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (!running.isCompleted && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(IDLE_MS))
                Thread.sleep(IDLE_MS)
            }
            check(running.isCompleted) { "Timed out waiting for mobile server protocol call." }
            return running.getCompleted()
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val IDLE_MS = 5L
    }
}
