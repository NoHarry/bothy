package cc.noharry.agent.appserver.pages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.core.ConnectionCeiling
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageReadResult
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.client.AppClient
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
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.OperationReceipt
import cc.noharry.agent.store.TreeId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PagesPluginTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown(): Unit = runBlocking {
        AppServerTesting.reset()
        deleteDrawnPages(app, null)
    }

    @Test
    fun pageReadRouteAndSessionDeleteHookWorkOnCanonicalAppServer() = runBlocking {
        val plugin = PagesPlugin(app, whenToDraw = listOf("Draw structured tables."))
        val host = AndroidAppServerHost.install(
            context = app,
            serverName = "pages-test",
            plugins = listOf(plugin),
            discoverManifestPlugins = false,
        )
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("pages-test", "1.0"))
            assertTrue(PagesPlugin.PLUGIN_ID in init.features)
            client.request(FeatureRequests.APP_IN_FRONT, FlagParams(true))
            val session = client.createSession(SessionCreateParams(title = "Pages"))
            val ref = saveDrawnPage(app, session.sessionId, "<html><body>Hello</body></html>")
            val read = client.request(PageRequests.READ, PageReadParams(ref))
            assertEquals("<html><body>Hello</body></html>", read.html)

            client.deleteSession(session.sessionId)
            assertNull(readDrawnPage(app, ref))
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun androidContextConstructorRecoversFromFlogOnDiskMissAndClearsFallbackOnDelete() = runBlocking {
        val store = MemorySessionStore()
        val runtime = DefaultAgentRuntime(store = store, config = RuntimeConfig(modelClient = StubClient))
        val bridge = object : PluginRuntimeBridge {
            override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                runtime.contributeExtension(sessionId, contribution)
        }
        try {
            val session = runtime.createSession()
            val html = "<html><body><h1>Android Flog Recovery</h1></body></html>"
            val first = RecordingRegistrar()
            PagesPlugin(app, storeProvider = { store }).register(first, bridge)
            val saved = first.providers.single().callTool(
                "show_html",
                """{"title":"Plan","html":"$html"}""",
                ToolCallContext(session.id.value, "r1", "t1"),
            )
            assertTrue(saved.success)
            val ref = Json.parseToJsonElement(saved.resultJson).jsonObject["page"]!!.jsonPrimitive.content

            // Simulate missing disk cache + fresh plugin instance (cold restart): must recover from .flog and restore disk.
            assertTrue(deleteDrawnPages(app, session.id.value))
            assertNull(readDrawnPage(app, ref))
            val restarted = RecordingRegistrar()
            PagesPlugin(app, storeProvider = { store }).register(restarted, bridge)
            assertEquals(html, readViaRoute(restarted, ref))
            assertEquals(html, readDrawnPage(app, ref))

            // Deleting session must wipe disk cache AND in-memory PageLog fallback so pages/read returns null.
            restarted.hooks.forEach { it.beforeSessionDelete(session.id) }
            runtime.deleteSession(session.id)
            assertNull(readDrawnPage(app, ref))
            assertNull(readViaRoute(restarted, ref))
        } finally {
            runtime.shutdown()
        }
    }

    @Test
    fun androidSessionDeleteClearsInMemoryFallbackEvenWithoutStore() = runBlocking {
        val reg = RecordingRegistrar()
        val okBridge = object : PluginRuntimeBridge {
            override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
                CommitResult.Committed(
                    1L,
                    emptyMap(),
                    OperationReceipt(OperationId("op"), "digest", TreeId("tree"), 1L, emptyMap(), committedAtEpochMillis = 0L),
                )
        }
        PagesPlugin(app).register(reg, okBridge)
        val saved = reg.providers.single().callTool(
            "show_html",
            """{"title":"Cached","html":"<html><body>Fallback</body></html>"}""",
            ToolCallContext("s-fallback", "r1", "t1"),
        )
        assertTrue(saved.success)
        val ref = Json.parseToJsonElement(saved.resultJson).jsonObject["page"]!!.jsonPrimitive.content
        reg.hooks.forEach { it.beforeSessionDelete(SessionId("s-fallback")) }
        assertNull(readDrawnPage(app, ref))
        assertNull(readViaRoute(reg, ref))
    }

    private suspend fun readViaRoute(registrar: RecordingRegistrar, ref: String): String? {
        val route = registrar.routes.first { it.method == PageRequests.READ.name }
        val raw = route.handler.handle(
            ProtocolJson.encodeToJsonElement(PageReadParams.serializer(), PageReadParams(ref)),
            ExtensionRpcContext("android-test", PageRequests.READ.name, ConnectionCeiling(), null),
        )
        return ProtocolJson.decodeFromJsonElement(PageReadResult.serializer(), requireNotNull(raw)).html
    }

    private object StubClient : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
    }

    private class RecordingRegistrar : PluginRegistrar {
        val providers = mutableListOf<ToolProvider>()
        val routes = mutableListOf<ExtensionRoute>()
        val hooks = mutableListOf<HostTurnLifecycleHook>()
        override fun addToolProvider(provider: ToolProvider) { providers += provider }
        override fun addCompletionHook(hook: CompletionHook) = Unit
        override fun addCompletionHookFactory(factory: () -> CompletionHook) = Unit
        override fun addContextContributor(contributor: ContextContributor) = Unit
        override fun setCompactionStrategy(strategy: CompactionStrategy) = Unit
        override fun addExtensionRoute(route: ExtensionRoute) { routes += route }
        override fun addTurnLifecycleHook(hook: HostTurnLifecycleHook) { hooks += hook }
        override fun addFeatureFlag(feature: String) = Unit
    }
}
