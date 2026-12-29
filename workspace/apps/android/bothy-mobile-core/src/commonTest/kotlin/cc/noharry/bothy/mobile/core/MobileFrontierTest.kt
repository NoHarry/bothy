package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.store.CommitResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

class MobileFrontierTest {
    private val callCtx = ToolCallContext(
        sessionId = "s-1",
        runId = "r-1",
        requestId = "req-1",
        origin = null,
        turnId = TurnId("turn-1"),
    )
    private fun contextReq(sessionId: String): ContextContributionRequest =
        ContextContributionRequest(sessionId = SessionId(sessionId), turnId = TurnId("turn-1"), maxChars = 4_000)

    @Test
    fun askUserRoutesChoicesClampsTimeoutAndFailsClosedWhenUnavailable() = runTest {
        var seenChoices: List<String> = emptyList()
        var seenTimeout: Long? = null
        var seenTurnId: TurnId? = null
        val okProvider = MobileAskUserToolProvider { _, turnId, _, choices, timeout ->
            seenTurnId = turnId
            seenChoices = choices
            seenTimeout = timeout
            "Option A"
        }

        assertEquals("READ_ONLY", okProvider.listTools().single().effectKind)
        val okRes = okProvider.callTool(
            MobileAskUserToolProvider.TOOL_ASK_USER,
            """{"question":"Pick one?","choices":["Option A"," Option A ","Option B",""],"timeout_ms":100}""",
            callCtx,
        )
        assertTrue(okRes.success)
        assertEquals(ToolOutcomeKind.COMPLETED, okRes.outcomeKind)
        assertEquals(TurnId("turn-1"), seenTurnId)
        assertEquals(listOf("Option A", "Option B"), seenChoices)
        assertEquals(MobileAskUserToolProvider.MIN_TIMEOUT_MS, seenTimeout)
        val okObj = Json.parseToJsonElement(okRes.resultJson).jsonObject
        assertEquals("Option A", (okObj["answer"] as JsonPrimitive).contentOrNull)

        val highRes = okProvider.callTool(
            MobileAskUserToolProvider.TOOL_ASK_USER,
            """{"question":"Wait?","timeout_ms":9999999}""",
            callCtx,
        )
        assertTrue(highRes.success)
        assertEquals(MobileAskUserToolProvider.MAX_TIMEOUT_MS, seenTimeout)

        val headlessProvider = MobileAskUserToolProvider { _, _, _, _, _ -> null }
        val failRes = headlessProvider.callTool(
            MobileAskUserToolProvider.TOOL_ASK_USER,
            """{"question":"Anyone there?"}""",
            callCtx,
        )
        assertFalse(failRes.success)
        assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, failRes.outcomeKind)
        val failObj = Json.parseToJsonElement(failRes.resultJson).jsonObject
        assertEquals(MobileAskUserToolProvider.CODE_INTERACTION_UNAVAILABLE, (failObj["code"] as JsonPrimitive).contentOrNull)
    }

    @Test
    fun updateTodoEnforcesSingleInProgressInjectsContextAndClearsPerSession() = runTest {
        val provider = MobileTodoToolProvider()
        assertEquals("READ_ONLY", provider.listTools().single().effectKind)

        val res = provider.callTool(
            MobileTodoToolProvider.TOOL_UPDATE_TODO,
            """{"todos":[{"id":"a","content":"Inspect state","status":"done"},{"content":"Build plan","status":"in_progress"},{"content":"Run checks","status":"in_progress"}]}""",
            callCtx,
        )
        assertTrue(res.success)
        val obj = Json.parseToJsonElement(res.resultJson).jsonObject
        assertEquals(true, (obj["ok"] as JsonPrimitive).booleanOrNull)
        assertEquals(3, (obj["total"] as JsonPrimitive).intOrNull)
        assertEquals(1, (obj["completed"] as JsonPrimitive).intOrNull)
        assertEquals(1, (obj["in_progress"] as JsonPrimitive).intOrNull)
        assertEquals(1, (obj["pending"] as JsonPrimitive).intOrNull)
        val todosArr = obj["todos"] as JsonArray
        assertEquals("in_progress", ((todosArr[1] as JsonObject)["status"] as JsonPrimitive).contentOrNull)
        assertEquals("pending", ((todosArr[2] as JsonObject)["status"] as JsonPrimitive).contentOrNull)

        val contrib = provider.asContextContributor().contribute(contextReq("s-1"))
        assertNotNull(contrib)
        assertTrue(contrib.systemBlocks.single().contains("- [>] t2: Build plan"))
        assertNull(provider.asContextContributor().contribute(contextReq("s-other")))

        val allDone = provider.callTool(
            MobileTodoToolProvider.TOOL_UPDATE_TODO,
            """{"items":[{"id":"a","content":"Only task","status":"completed"}]}""",
            callCtx,
        )
        assertTrue(allDone.success)
        assertNull(provider.asContextContributor().contribute(contextReq("s-1")))

        provider.clearAll()
        assertTrue(provider.snapshot("s-1").isEmpty())
    }

    @Test
    fun webFetchExtractsHtmlAndFollowsSameHostRedirects() = runTest {
        val provider = MobileWebToolProvider(transport = scriptedWebTransport())
        val fetched = provider.callTool(MobileWebToolProvider.TOOL_WEB_FETCH, """{"url":"https://example.com/start"}""", callCtx)
        assertTrue(fetched.success)
        val fetchedObj = Json.parseToJsonElement(fetched.resultJson).jsonObject
        assertEquals(true, (fetchedObj["textExtracted"] as JsonPrimitive).booleanOrNull)
        val body = (fetchedObj["body"] as JsonPrimitive).contentOrNull.orEmpty()
        assertTrue(body.contains("Hello") && body.contains("World & Mobile") && !body.contains("bad()"))
    }

    @Test
    fun webFetchEnforcesSsrfAndRedirectPolicy() = runTest {
        val provider = MobileWebToolProvider(transport = scriptedWebTransport())
        val ssrfTargets = listOf(
            "http://localhost/admin",
            "http://127.0.0.1:8080/",
            "http://169.254.169.254/latest/meta-data",
            "http://10.0.0.1/",
            "http://192.168.1.5/",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "https://rebind.example.com/",
        )
        for (target in ssrfTargets) {
            val denied = provider.callTool(MobileWebToolProvider.TOOL_WEB_FETCH, """{"url":"$target"}""", callCtx)
            assertFalse(denied.success, "Expected SSRF denial for $target")
            val code = (Json.parseToJsonElement(denied.resultJson).jsonObject["code"] as JsonPrimitive).contentOrNull
            assertEquals(RuntimeErrorCode.NETWORK_PRIVATE_ADDRESS_DENIED.wireCode, code, "Target $target")
        }
        val downgrade = provider.callTool(MobileWebToolProvider.TOOL_WEB_FETCH, """{"url":"https://example.com/downgrade"}""", callCtx)
        assertFalse(downgrade.success)
        assertEquals(true, (Json.parseToJsonElement(downgrade.resultJson).jsonObject["refusedByPolicy"] as JsonPrimitive).booleanOrNull)

        val crossHost = provider.callTool(MobileWebToolProvider.TOOL_WEB_FETCH, """{"url":"https://example.com/cross"}""", callCtx)
        assertFalse(crossHost.success)
        assertEquals(true, (Json.parseToJsonElement(crossHost.resultJson).jsonObject["refusedByPolicy"] as JsonPrimitive).booleanOrNull)
    }

    private fun scriptedWebTransport(): MobileWebFetchTransport = MobileWebFetchTransport { req ->
        when (req.url) {
            "https://example.com/start" -> MobileWebFetchResponse(
                statusCode = 302,
                headers = mapOf("Location" to listOf("/final")),
            )
            "https://example.com/final" -> MobileWebFetchResponse(
                statusCode = 200,
                headers = mapOf("Content-Type" to listOf("text/html; charset=utf-8")),
                body = "<html><head><script>bad()</script></head><body><h1>Hello</h1><p>World &amp; Mobile</p></body></html>".encodeToByteArray(),
            )
            "https://example.com/downgrade" -> MobileWebFetchResponse(
                statusCode = 301,
                headers = mapOf("Location" to listOf("http://example.com/plain")),
            )
            "https://example.com/cross" -> MobileWebFetchResponse(
                statusCode = 302,
                headers = mapOf("Location" to listOf("https://other.example.org/page")),
            )
            "https://rebind.example.com/" -> throw MobileNetworkAddressDeniedException("rebind.example.com")
            else -> MobileWebFetchResponse(statusCode = 404, body = "not found".encodeToByteArray())
        }
    }

    @Test
    fun planModeBlocksMutatingMobileToolsAllowsReadOnlyAndInjectsInstructions() = runTest {
        var planMode = true
        val contributor = MobilePlanMode.asContextContributor { planMode }
        val activeContrib = contributor.contribute(contextReq("s-1"))
        assertNotNull(activeContrib)
        assertTrue(activeContrib.systemBlocks.single().contains("Plan Mode is ACTIVE"))

        val called = mutableListOf<String>()
        val wrapped = MobilePlanModeToolProvider(FakeDeviceProvider(called)) { planMode }
        wrapped.listTools()

        assertTrue(wrapped.callTool("android_observe", "{}", callCtx).success)
        assertTrue(wrapped.callTool("calendar.search_events", """{"query":"standup"}""", callCtx).success)
        assertTrue(wrapped.callTool("media.volume", """{"action":"get"}""", callCtx).success)

        val blockedTools = listOf(
            "android_action" to """{"action":"tap"}""",
            "calendar.create_event" to """{"title":"x"}""",
            "notification.create" to """{"title":"hi"}""",
            "media.control" to """{"action":"pause"}""",
            "media.volume" to """{"action":"set","percent":50}""",
            "user_memory" to """{"action":"remember","category":"home","content":"test"}""",
        )
        for ((tool, args) in blockedTools) {
            val res = wrapped.callTool(tool, args, callCtx)
            assertFalse(res.success, "Expected $tool blocked in Plan Mode")
            val code = (Json.parseToJsonElement(res.resultJson).jsonObject["code"] as JsonPrimitive).contentOrNull
            assertEquals(MobilePlanMode.ERROR_CODE, code)
        }
        assertEquals(listOf("android_observe", "calendar.search_events", "media.volume"), called)

        val policy = MobileTransactionPolicy(planModeSupplier = { planMode })
        val txDeny = policy.evaluate(
            "mcp__coffee__createOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"item":"latte"}""",
            "coffee",
        )
        assertTrue(txDeny is ToolPolicyDecision.Deny && txDeny.code == MobilePlanMode.ERROR_CODE)
        val hookDeny = policy.onPreToolUse(ToolUse("android_action", "{}", ToolSource.BACKEND, "c1"), HookContext("s1", "r1", "q1"))
        assertTrue(hookDeny is HookDecision.Deny && hookDeny.reason.contains(MobilePlanMode.ERROR_CODE))
        assertTrue(policy.onPreToolUse(ToolUse("ask_user", """{"question":"ok?"}""", ToolSource.BACKEND, "c2"), HookContext("s1", "r1", "q1")) is HookDecision.Allow)

        planMode = false
        assertNull(contributor.contribute(contextReq("s-1")))
        assertTrue(wrapped.callTool("android_action", """{"action":"tap"}""", callCtx).success)
    }

    @Test
    fun mobileFrontierPluginRegistersAllToolsContributorsAndLifecycleHooks() = runTest {
        val plugin = MobileFrontierPlugin(planModeSupplier = { true })
        val providers = mutableListOf<ToolProvider>()
        val contributors = mutableListOf<ContextContributor>()
        val hooks = mutableListOf<HostTurnLifecycleHook>()
        plugin.register(
            object : PluginRegistrar {
                override fun addToolProvider(provider: ToolProvider) { providers += provider }
                override fun addCompletionHook(hook: CompletionHook) = Unit
                override fun addCompletionHookFactory(factory: () -> CompletionHook) = Unit
                override fun addContextContributor(contributor: ContextContributor) { contributors += contributor }
                override fun setCompactionStrategy(strategy: CompactionStrategy) = Unit
                override fun addExtensionRoute(route: ExtensionRoute) = Unit
                override fun addTurnLifecycleHook(hook: HostTurnLifecycleHook) { hooks += hook }
                override fun addFeatureFlag(feature: String) = Unit
            },
            object : PluginRuntimeBridge {
                override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                    CommitResult.StoreBusy
            },
        )
        assertEquals(
            setOf(
                MobileAskUserToolProvider.PROVIDER_ID,
                MobileTodoToolProvider.PROVIDER_ID,
                MobileWebToolProvider.PROVIDER_ID,
                VirtualWorkspaceToolProvider.PROVIDER_ID,
            ),
            providers.map { it.providerId }.toSet(),
        )
        assertEquals(2, contributors.size)
        assertEquals(1, hooks.size)

        plugin.todoProvider.callTool(MobileTodoToolProvider.TOOL_UPDATE_TODO, """{"todos":[{"content":"Step 1","status":"in_progress"}]}""", callCtx)
        assertEquals(1, plugin.todoProvider.snapshot("s-1").size)
        hooks.single().beforeSessionDelete(SessionId("s-1"))
        assertTrue(plugin.todoProvider.snapshot("s-1").isEmpty())
    }

    private class FakeDeviceProvider(private val called: MutableList<String>) : ToolProvider {
        override val providerId: String = "fake_device"
        override suspend fun listTools(): List<ToolDescriptor> = listOf(
            ToolDescriptor("android_observe", "", "{}", effectKind = "READ_ONLY"),
            ToolDescriptor("android_action", "", "{}", effectKind = "MUTATING"),
            ToolDescriptor("calendar.search_events", "", "{}", effectKind = "READ_ONLY"),
            ToolDescriptor("calendar.create_event", "", "{}", effectKind = "MUTATING"),
            ToolDescriptor("notification.create", "", "{}", effectKind = "MUTATING"),
            ToolDescriptor("media.control", "", "{}", effectKind = "MUTATING"),
            ToolDescriptor("media.volume", "", "{}", effectKind = "MUTATING"),
            ToolDescriptor("user_memory", "", "{}", effectKind = "READ_ONLY"),
        )

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            called += toolName
            return ToolCallResult(success = true, resultJson = """{"ok":true}""")
        }
    }
}
