package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.core.ConnectionCeiling
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.DataClearResult
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcContext
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.store.CommitResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MobileCoreTest {
    @Test
    fun identifiesTransactionToolsAndNormalizesJson() {
        assertTrue(isTransactionTool("mcp__coffee__createOrder"))
        assertTrue(isTransactionTool("submit_order"))
        assertTrue(isTransactionTool("payOrder"))
        assertTrue(isTransactionTool("checkout"))
        assertFalse(isTransactionTool("mcp__coffee__previewOrder"))
        assertFalse(isTransactionTool("get_weather"))

        val a = normalizeTransactionArguments("""{"b":2,"a":1}""")
        val b = normalizeTransactionArguments("""{"a": 1, "b": 2}""")
        assertEquals("""{"a":1,"b":2}""", a)
        assertEquals(a, b)
        assertNull(normalizeTransactionArguments("[1,2]"))
        assertNull(normalizeTransactionArguments("not-json"))
    }

    @Test
    fun transactionPolicyRequiresAlwaysAskOnceAndDeniesSecondOrChild() = runTest {
        val policy = MobileTransactionPolicy()
        val first = policy.evaluate(
            "mcp__coffee__createOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"item":"latte"}""",
            "coffee",
        )
        assertTrue(first is ToolPolicyDecision.Ask && first.alwaysAsk)

        val second = policy.evaluate(
            "mcp__coffee__createOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"item":"mocha"}""",
            "coffee",
        )
        assertTrue(second is ToolPolicyDecision.Deny)

        val child = MobileTransactionPolicy(child = true).evaluate(
            "payOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"amount":10}""",
            "coffee",
        )
        assertTrue(child is ToolPolicyDecision.Deny)
    }

    @Test
    fun transactionHookEnforcesCanonicalTwoPassConfirmation() = runTest {
        val gate = MobileTransactionPolicy()
        val ctx = HookContext("s1", "r1", "q1")
        val approved = ctx.copy(approvedConfirmation = true)
        val args1 = """{"item":"latte","amount":28}"""
        val argsReordered = """{"amount":28,"item":"latte"}"""

        val pass1 = gate.onPreToolUse(ToolUse("mcp__coffee__createOrder", args1, ToolSource.BACKEND, "c1"), ctx)
        assertTrue(pass1 is HookDecision.RequireConfirmation && pass1.alwaysAsk)

        val mutated = gate.onPreToolUse(
            ToolUse("mcp__coffee__createOrder", """{"item":"latte","amount":999}""", ToolSource.BACKEND, "c1"),
            approved,
        )
        assertTrue(mutated is HookDecision.Deny)

        val pass2 = gate.onPreToolUse(ToolUse("mcp__coffee__createOrder", argsReordered, ToolSource.BACKEND, "c1"), approved)
        assertTrue(pass2 is HookDecision.Allow)

        val second = gate.onPreToolUse(ToolUse("mcp__coffee__payOrder", """{"amount":28}""", ToolSource.BACKEND, "c2"), ctx)
        assertTrue(second is HookDecision.Deny)
    }

    @Test
    fun configPersistenceStripsApiKeysFromDiskAndRehydratesFromSecretStore() = runTest {
        var rawDisk: ByteArray? = null
        val secrets = LinkedHashMap<String, String>()
        val persistence = MobileConfigPersistence(
            fileStore = object : MobileRawFileStore {
                override suspend fun readBytes(): ByteArray? = rawDisk
                override suspend fun writeBytes(bytes: ByteArray) { rawDisk = bytes }
            },
            secretStore = object : MobileSecretStore {
                override fun getString(account: String): String? = secrets[account]
                override fun putString(account: String, value: String) { secrets[account] = value }
                override fun delete(account: String) { secrets.remove(account) }
            },
        )
        val input = """{"activeProviderId":"openai","apiKey":"sk-secret-active","providers":{"openai":{"baseUrl":"https://api.openai.com/v1","apiKey":"sk-secret-provider"}}}"""
        persistence.writeConfigBytes(input.encodeToByteArray())

        val onDisk = assertNotNull(rawDisk).decodeToString()
        assertFalse(onDisk.contains("sk-secret-active"))
        assertFalse(onDisk.contains("sk-secret-provider"))
        assertEquals("sk-secret-active", secrets["bothy.mobile.active.apiKey"])
        assertEquals("sk-secret-provider", secrets["bothy.mobile.provider.openai.apiKey"])

        val hydrated = assertNotNull(persistence.readConfigBytes()).decodeToString()
        assertTrue(hydrated.contains("sk-secret-active"))
        assertTrue(hydrated.contains("sk-secret-provider"))
    }

    @Test
    fun mobilePluginBundleDoesNotFakeClearWhenSessionsFailOrUnconfigured() = runTest {
        val unconfigured = createMobilePluginBundle(profileRoot = "/nonexistent-test-profile")
        val route = captureDataClearRoute(unconfigured.catalogPlugin)
        val params = ProtocolJson.encodeToJsonElement(DataClearParams.serializer(), DataClearParams(also = listOf("memory")))
        val ctx = ExtensionRpcContext("test", SettingsRequests.DATA_CLEAR.name, ConnectionCeiling(), null)
        assertFailsWith<IllegalStateException> { route.handler.handle(params, ctx) }

        val failing = createMobilePluginBundle(
            profileRoot = "/nonexistent-test-profile",
            onClearSessions = { throw IllegalStateException("delete failed") },
        )
        assertFailsWith<IllegalStateException> { captureDataClearRoute(failing.catalogPlugin).handler.handle(params, ctx) }

        val falsePlugin = MobileCatalogPlugin(onClearData = { false })
        val raw = captureDataClearRoute(falsePlugin).handler.handle(params, ctx)
        assertFalse(ProtocolJson.decodeFromJsonElement(DataClearResult.serializer(), assertNotNull(raw)).cleared)
    }

    private suspend fun captureDataClearRoute(plugin: MobileCatalogPlugin): ExtensionRoute {
        val routes = mutableListOf<ExtensionRoute>()
        plugin.register(
            object : PluginRegistrar {
                override fun addToolProvider(provider: ToolProvider) = Unit
                override fun addCompletionHook(hook: CompletionHook) = Unit
                override fun addCompletionHookFactory(factory: () -> CompletionHook) = Unit
                override fun addContextContributor(contributor: ContextContributor) = Unit
                override fun setCompactionStrategy(strategy: CompactionStrategy) = Unit
                override fun addExtensionRoute(route: ExtensionRoute) { routes += route }
                override fun addTurnLifecycleHook(hook: HostTurnLifecycleHook) = Unit
                override fun addFeatureFlag(feature: String) = Unit
            },
            object : PluginRuntimeBridge {
                override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                    CommitResult.StoreBusy
            },
        )
        return routes.first { it.method == SettingsRequests.DATA_CLEAR.name }
    }
}
