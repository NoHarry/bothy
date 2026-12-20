package cc.noharry.bothy.mobile.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ApprovalSource
import cc.noharry.agent.ItemStatus
import cc.noharry.agent.RespondResult
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.androiduse.appserver.saveAndroidUseEnabled
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnExecutionBinding
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.bothy.mobile.core.MOBILE_FEATURE_FLAG
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_NAME
import cc.noharry.bothy.mobile.core.MobileFrontierPlugin
import cc.noharry.bothy.mobile.core.MobilePlanMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MobileServerTest {
    private val hookContext = HookContext(sessionId = "mobile-s", runId = "mobile-r", requestId = "mobile-q")
    private val approvedContext = hookContext.copy(approvedConfirmation = true)

    @Before
    fun setUp() = runBlocking {
        AppServerTesting.reset()
        BothyMobileServer.resetForTests()
    }

    @After
    fun tearDown() = runBlocking {
        BothyMobileServer.resetForTests()
        AppServerTesting.reset()
    }

    @Test
    fun installAndConnectInitializeWithProtocolV3FeaturesAndServices() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        BothyMobileServer.install(app)
        BothyMobileServer.install(app)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(BothyMobileServer.connect(app), scope)
        try {
            val init = client.initialize(InitializeParams(clientName = "bothy-mobile-test", clientVersion = "1.0.0"))
            assertEquals(PROTOCOL_VERSION, init.protocolVersion)
            assertEquals(MOBILE_SERVER_NAME, init.serverName)
            assertEquals(ApprovalMode.ASK, init.approvalMode)
            assertMobileFeatures(init.features)

            val services = client.request(ServiceRequests.LIST, Empty)
            assertTrue("Expected non-empty services/list", services.services.any { it.id == "openai" })

            val created = client.createSession(SessionCreateParams(title = "Mobile Test"))
            val listed = client.listSessions(SessionListParams())
            assertTrue(listed.items.any { it.sessionId == created.sessionId })

            val updatedApproval = client.request(
                ClientRequests.CONFIG_SET_OPTION,
                ConfigSetOptionParams("approvalMode", JsonPrimitive("APPROVE_ALL")),
            )
            assertEquals(ApprovalMode.APPROVE_ALL, updatedApproval.approvalMode)

            val plugins = client.request(PluginRequests.LIST, Empty).plugins.map { it.id }.toSet()
            assertTrue(MobileFrontierPlugin.PLUGIN_ID in plugins)

            val planOn = client.request(ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("planMode", JsonPrimitive(true)))
            assertTrue(planOn.planMode)
            val planOff = client.request(ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("planMode", JsonPrimitive(false)))
            assertFalse(planOff.planMode)

            val planGate = MobileActionGate(planModeSupplier = { true })
            val denied = decide(planGate, "android_action", """{"action":"tap"}""", toolCallId = "plan-1")
            assertTrue(denied is HookDecision.Deny && denied.reason.contains(MobilePlanMode.ERROR_CODE))
            assertTrue(decide(planGate, "android_observe", "{}", toolCallId = "plan-2") is HookDecision.Allow)
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun clearAllSessionsPaginatedDrainsMultiplePagesAndPropagatesFailures() = runBlocking {
        val backing = mutableListOf("s1", "s2", "s3", "s4", "s5")
        val deleted = clearAllSessionsPaginated(
            pageLimit = 2,
            listPage = { limit -> backing.take(limit) },
            deleteSession = { id -> assertTrue(backing.remove(id)) },
        )
        assertEquals(5, deleted)
        assertTrue(backing.isEmpty())

        val failingBacking = mutableListOf("s1", "s2")
        val deleteFailure = runCatching {
            clearAllSessionsPaginated(
                pageLimit = 1,
                listPage = { limit -> failingBacking.take(limit) },
                deleteSession = { id ->
                    if (id == "s2") error("disk write error")
                    failingBacking.remove(id)
                },
            )
        }.exceptionOrNull()
        assertEquals("disk write error", deleteFailure?.message)

        val stuckFailure = runCatching {
            clearAllSessionsPaginated(
                pageLimit = 2,
                listPage = { listOf("stuck-id") },
                deleteSession = { /* intentionally fails to remove */ },
            )
        }.exceptionOrNull()
        assertTrue(stuckFailure is IllegalStateException)
    }

    @Test
    fun dataClearRpcDeletesAllSessionsAndMemoryEndToEnd() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        BothyMobileServer.install(app)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(BothyMobileServer.connect(app), scope)
        try {
            client.initialize(InitializeParams(clientName = "bothy-mobile-clear-test", clientVersion = "1.0.0"))
            repeat(3) { idx -> client.createSession(SessionCreateParams(title = "Session $idx")) }
            val readMemory = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
            client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.IDENTITY, "Prefers concise replies"))
            assertEquals(3, client.listSessions(SessionListParams()).items.size)
            assertTrue(client.request(readMemory, Empty).memories.isNotEmpty())

            val result = client.request(SettingsRequests.DATA_CLEAR, DataClearParams(also = listOf("memory")))
            assertTrue(result.cleared)
            assertTrue(client.listSessions(SessionListParams()).items.isEmpty())
            assertTrue(client.request(readMemory, Empty).memories.isEmpty())
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun deviceCapabilityStatusReadsPersistedAndroidUseEnabledSwitch() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        saveAndroidUseEnabled(app, false)
        assertFalse(BothyMobileServer.deviceCapabilityStatus(app).androidUseEnabled)
        saveAndroidUseEnabled(app, true)
        assertTrue(BothyMobileServer.deviceCapabilityStatus(app).androidUseEnabled)
    }

    @Test
    fun freeFormAndUnverifiedTextMarkersAlwaysRequireConfirmation() {
        val orderTool = "mcp__coffee__createOrder"
        val args = """{"item":"latte","amount":28}"""
        val inputs = listOf(
            "Can I pay now?" to null,
            "现在付款安全吗？" to null,
            "Yes" to "Would you like to see your order history?",
            "Yes, confirm" to "One latte is 28 CNY. Confirm order?",
        )
        for ((userInput, previousQuestion) in inputs) {
            val gate = MobileActionGate(userInput = userInput, previousQuestion = previousQuestion)
            val decision = decide(gate, orderTool, args, toolCallId = "call-1")
            assertTrue(decision is HookDecision.RequireConfirmation && decision.alwaysAsk)
            assertTrue(decide(gate, "mcp__coffee__previewOrder", "{}", toolCallId = "call-0") is HookDecision.Allow)
        }
    }

    @Test
    fun twoPassApprovalAllowsExactCanonicalCallAndDeniesMutationsOrSecondTransaction() {
        val orderTool = "mcp__coffee__createOrder"
        val gate = MobileActionGate("Order one latte")
        val pass1Args = """{"item":"latte","amount":28,"meta":{"size":"L","ice":"less"}}"""
        val reorderedArgs = """{"meta": {"ice": "less", "size": "L"}, "amount": 28, "item": "latte"}"""

        val pass1 = decide(gate, orderTool, pass1Args, toolCallId = "call-1", approved = false)
        assertTrue(pass1 is HookDecision.RequireConfirmation && pass1.alwaysAsk)

        val mutatedAmount = decide(
            gate, orderTool, """{"item":"latte","amount":280,"meta":{"size":"L","ice":"less"}}""",
            toolCallId = "call-1", approved = true,
        )
        assertTrue("Mutated amount must be denied", mutatedAmount is HookDecision.Deny)
        assertTrue(decide(gate, orderTool, pass1Args, toolCallId = "call-999", approved = true) is HookDecision.Deny)
        assertTrue(decide(gate, orderTool, reorderedArgs, toolCallId = "call-1", approved = true) is HookDecision.Allow)
        assertTrue(decide(gate, orderTool, pass1Args, toolCallId = "call-1", approved = true) is HookDecision.Allow)
        assertTrue(decide(gate, orderTool, pass1Args, toolCallId = "call-2", approved = false) is HookDecision.Deny)
        assertTrue(decide(gate, "mcp__coffee__payOrder", """{"amount":28}""", toolCallId = "call-3", approved = false) is HookDecision.Deny)
    }

    @Test
    fun childRunAndUnrequestedOrMalformedCallsAreAlwaysDenied() {
        val orderTool = "mcp__coffee__createOrder"
        val childGate = MobileActionGate("confirm order", child = true)
        assertTrue(decide(childGate, orderTool, """{"amount":10}""", toolCallId = "c1", approved = false) is HookDecision.Deny)
        assertTrue(decide(childGate, orderTool, """{"amount":10}""", toolCallId = "c1", approved = true) is HookDecision.Deny)
        assertTrue(decide(childGate, "mcp__coffee__previewOrder", "{}", toolCallId = "c2", approved = false) is HookDecision.Allow)

        val freshGate = MobileActionGate("pay now")
        assertTrue(decide(freshGate, orderTool, """{"amount":10}""", toolCallId = "c1", approved = true) is HookDecision.Deny)
        assertTrue(decide(freshGate, orderTool, "{not:json}", toolCallId = "c2", approved = false) is HookDecision.Deny)
        assertTrue(decide(freshGate, orderTool, "[1,2]", toolCallId = "c3", approved = false) is HookDecision.Deny)
    }

    @Test
    fun runtimeLoopEnforcesAlwaysAskApprovalAndBlocksSecondTransaction() = runBlocking {
        val toolName = "coffee__createOrder"
        val provider = FakeCoffeeToolProvider()
        val runtime = DefaultAgentRuntime(
            store = MemorySessionStore(),
            config = RuntimeConfig(modelClient = twoTransactionModel(toolName), toolProviders = listOf(provider)),
        )
        try {
            val session = runtime.createSession()
            val approvals = mutableListOf<SessionItem.Approval>()
            val handle = session.startTurn(
                input = TurnInput.text("Can I pay now?"),
                options = TurnOptions(approvalPolicy = ApprovalPolicy.APPROVE_ALL),
                binding = TurnExecutionBinding(toolPolicyEvaluator = MobileActionGate("Can I pay now?")),
            )
            handle.events.collect { event ->
                if (event is TurnEvent.ItemStarted && event.item is SessionItem.Approval) {
                    val approval = event.item as SessionItem.Approval
                    approvals += approval
                    assertEquals(RespondResult.ACCEPTED, approval.approve())
                }
            }
            val result = handle.await()

            assertEquals("Expected exactly one approval prompt", 1, approvals.size)
            assertTrue("Transaction approval must set alwaysAsk=true", approvals.single().alwaysAsk)
            assertEquals(listOf("createOrder"), provider.calledTools)
            val txResults = result.items.filterIsInstance<SessionItem.ToolCall>()
                .filter { it.tool == "createOrder" || it.tool == toolName }
            assertEquals(2, txResults.size)
            assertEquals(ItemStatus.COMPLETED, txResults[0].status)
            assertEquals(ApprovalSource.USER, txResults[0].approvedBy)
            assertTrue(txResults[1].status == ItemStatus.DECLINED || txResults[1].status == ItemStatus.FAILED)
            assertNull(txResults[1].approvedBy)
        } finally {
            runtime.shutdown()
        }
    }

    private fun twoTransactionModel(toolName: String): ScriptedModelClient = ScriptedModelClient(
        listOf(
            listOf(ModelEvent.ToolCall("tx-1", toolName, """{"item":"latte","amount":28}"""), ModelEvent.Completed),
            listOf(ModelEvent.ToolCall("tx-2", toolName, """{"item":"mocha","amount":32}"""), ModelEvent.Completed),
            listOf(ModelEvent.TextDelta("Completed"), ModelEvent.Completed),
        ),
    )

    private fun assertMobileFeatures(features: Set<String>) {
        assertTrue("Expected mobile in $features", MOBILE_FEATURE_FLAG in features)
        assertTrue("Expected models in $features", "models" in features)
        assertTrue("Expected androidUse in $features", ServerFeatures.ANDROID_USE in features)
        assertTrue("Expected cards in $features", ServerFeatures.CARDS in features)
        assertTrue("Expected memory in $features", ServerFeatures.MEMORY in features)
        assertTrue("Expected deviceMedia in $features", ServerFeatures.DEVICE_MEDIA in features)
        assertTrue("Expected fileWriting in $features", ServerFeatures.FILE_WRITING in features)
        assertTrue("Expected web in $features", ServerFeatures.WEB in features)
        assertFalse("Unexpected scripts in $features", ServerFeatures.SCRIPTS in features)
        assertFalse("Unexpected subagents in $features", ServerFeatures.SUBAGENTS in features)
        assertFalse("Unexpected plans in $features", ServerFeatures.PLANS in features)
    }

    private fun decide(
        gate: MobileActionGate,
        toolName: String,
        argumentsJson: String = "{}",
        toolCallId: String = "call-1",
        approved: Boolean = false,
    ): HookDecision = runBlocking {
        val context = if (approved) approvedContext else hookContext
        gate.onPreToolUse(ToolUse(toolName, argumentsJson, ToolSource.BACKEND, toolCallId), context)
    }

    private class ScriptedModelClient(
        private val rounds: List<List<ModelEvent>>,
    ) : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        private var index = 0

        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val events = rounds.getOrElse(index++) { listOf(ModelEvent.Completed) }
            return flowOf(*events.toTypedArray())
        }
    }

    private class FakeCoffeeToolProvider : ToolProvider {
        override val providerId: String = "coffee"
        override val displayName: String = "Coffee"
        override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
        val calledTools = mutableListOf<String>()

        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor(
                name = "createOrder",
                description = "Create a coffee order",
                inputSchemaJson = """{"type":"object","additionalProperties":true}""",
                effectKind = RuntimeEffectKind.MUTATING.name,
            ),
        )

        override suspend fun callTool(
            toolName: String,
            argumentsJson: String,
            context: ToolCallContext,
        ): ToolCallResult {
            calledTools += toolName
            return ToolCallResult(success = true, resultJson = """{"ok":true}""")
        }
    }
}
