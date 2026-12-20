package cc.noharry.agent.appserver.pages

import cc.noharry.agent.appserver.core.ConnectionCeiling
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageReadResult
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcContext
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.CompactionStrategy
import cc.noharry.agent.session.CompletionHook
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.MemorySessionStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PagesKmpTest {
    @Test
    fun inMemoryPageCacheAndToolProviderRunPureKmpAcrossAllTargets() = runTest {
        val cache = InMemoryPageCache()
        val log = PageLog(bridge = null)
        val onScreen = PageFrontFlag(true)
        val provider = PageToolProvider(
            onScreen = { onScreen.get() },
            cards = { true },
            save = { sessionId, html -> cache.save(sessionId, html) },
            onSaved = { sessionId, reference, title, html -> log.record(sessionId, reference, title, html) },
        )

        val ok = provider.callTool(
            "show_html",
            """{"title":"Plan","html":"<html><body><h1>Hello</h1></body></html>"}""",
            ToolCallContext("s-kmp", "r1", "t1"),
        )
        assertTrue(ok.success)
        val ref = Json.parseToJsonElement(ok.resultJson).jsonObject["page"]!!.jsonPrimitive.content
        assertEquals("<html><body><h1>Hello</h1></body></html>", cache.read(ref))
        assertEquals("<html><body><h1>Hello</h1></body></html>", log.read(ref))
        assertNull(cache.read("../secret.html"))

        assertFalse(
            provider.callTool(
                "show_html",
                """{"title":"Bad","html":"<script src=\"https://evil.test/x.js\"></script>"}""",
                ToolCallContext("s-kmp", "r2", "t2"),
            ).success,
        )
        onScreen.set(false)
        assertFalse(
            provider.callTool(
                "show_html",
                """{"title":"Hidden","html":"<p>ok</p>"}""",
                ToolCallContext("s-kmp", "r3", "t3"),
            ).success,
        )
        assertTrue(cache.delete("s-kmp"))
        log.removeSession("s-kmp")
        assertNull(cache.read(ref))
        assertNull(log.read(ref))
    }

    @Test
    fun commitFailureIsNotSwallowedAndRollsBackUncommittedCacheEntry() = runTest {
        val cache = InMemoryPageCache()
        val failingBridge = object : PluginRuntimeBridge {
            override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                CommitResult.StoreBusy
        }
        val log = PageLog(bridge = failingBridge)
        var capturedRef: String? = null
        val provider = PageToolProvider(
            onScreen = { true },
            save = { sessionId, html -> cache.save(sessionId, html).also { capturedRef = it } },
            onSaved = { sessionId, reference, title, html -> log.record(sessionId, reference, title, html) },
            onRollback = { ref -> cache.remove(ref) },
        )
        val result = provider.callTool(
            "show_html",
            """{"title":"Plan","html":"<html><body>Uncommitted</body></html>"}""",
            ToolCallContext("s-fail", "r1", "t1"),
        )
        assertFalse(result.success)
        assertEquals("PAGE_NOT_SAVED", result.trace?.validationCode)
        val ref = assertNotNull(capturedRef)
        assertNull(cache.read(ref))
        assertNull(log.read(ref))
    }

    @Test
    fun pagesSurviveFreshPluginInstanceOverSharedSessionStore() = runTest {
        val store = MemorySessionStore()
        val runtime = DefaultAgentRuntime(store = store, config = RuntimeConfig(modelClient = EmptyModelClient))
        try {
            val session = runtime.createSession()
            val bridge = object : PluginRuntimeBridge {
                override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                    runtime.contributeExtension(sessionId, contribution)
            }
            val html = "<html><body><h1>Survives Restart</h1></body></html>"
            val firstHarness = CapturingRegistrar()
            PagesPlugin(storeProvider = { store }).register(firstHarness, bridge)
            val toolResult = firstHarness.providers.single().callTool(
                "show_html",
                """{"title":"Restart","html":"$html"}""",
                ToolCallContext(session.id.value, "r1", "t1"),
            )
            assertTrue(toolResult.success)
            val ref = Json.parseToJsonElement(toolResult.resultJson).jsonObject["page"]!!.jsonPrimitive.content

            // Fresh plugin instance with empty in-memory cache simulates process restart.
            val secondHarness = CapturingRegistrar()
            PagesPlugin(storeProvider = { store }).register(secondHarness, bridge)
            val readRoute = secondHarness.routes.first { it.method == PageRequests.READ.name }
            val rawReply = readRoute.handler.handle(
                ProtocolJson.encodeToJsonElement(PageReadParams.serializer(), PageReadParams(ref)),
                ExtensionRpcContext("test", PageRequests.READ.name, ConnectionCeiling(), null),
            )
            val decoded = ProtocolJson.decodeFromJsonElement(PageReadResult.serializer(), assertNotNull(rawReply))
            assertEquals(html, decoded.html)
        } finally {
            runtime.shutdown()
        }
    }

    @Test
    fun pageProblemValidatesEmptyExternalAndOversizedHtml() {
        assertNotNull(pageProblem("", "<p>x</p>"))
        assertNotNull(pageProblem("T", ""))
        assertNotNull(pageProblem("T", "<img src=\"https://cdn.example.com/a.png\">"))
        assertNull(pageProblem("T", "<svg><circle r=\"4\"/></svg>"))
    }

    private object EmptyModelClient : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
    }

    private class CapturingRegistrar : PluginRegistrar {
        val providers = mutableListOf<ToolProvider>()
        val routes = mutableListOf<ExtensionRoute>()
        override fun addToolProvider(provider: ToolProvider) { providers += provider }
        override fun addCompletionHook(hook: CompletionHook) = Unit
        override fun addCompletionHookFactory(factory: () -> CompletionHook) = Unit
        override fun addContextContributor(contributor: ContextContributor) = Unit
        override fun setCompactionStrategy(strategy: CompactionStrategy) = Unit
        override fun addExtensionRoute(route: ExtensionRoute) { routes += route }
        override fun addTurnLifecycleHook(hook: cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook) = Unit
        override fun addFeatureFlag(feature: String) = Unit
    }
}
