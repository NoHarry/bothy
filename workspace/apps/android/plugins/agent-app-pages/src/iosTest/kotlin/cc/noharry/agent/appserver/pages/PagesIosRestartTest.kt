@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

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
import cc.noharry.agent.store.file.engine.FlogSessionStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

class PagesIosRestartTest {
    @Test
    fun drawnPageSurvivesFullIosFlogStoreRestartAndClearsAfterSessionDelete() = runBlocking {
        val dir = "${NSTemporaryDirectory()}pages-ios-restart-${NSUUID().UUIDString}"
        val html = "<html><body><h1>Durable iOS Page</h1></body></html>"
        try {
            val (sessionId, ref) = writePageInFirstRun(dir, html)
            assertEquals(html, readPageInFreshRun(dir, ref, deleteSessionId = null))
            assertNull(readPageInFreshRun(dir, ref, deleteSessionId = sessionId))
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
        }
    }

    private suspend fun writePageInFirstRun(root: String, html: String): Pair<SessionId, String> {
        val store = FlogSessionStore(root)
        val runtime = DefaultAgentRuntime(store = store, config = RuntimeConfig(modelClient = StubModelClient))
        return try {
            val session = runtime.createSession()
            val reg = SimpleRegistrar()
            PagesPlugin(storeProvider = { store }).register(reg, runtimeBridge(runtime))
            val res = reg.providers.single().callTool(
                "show_html",
                """{"title":"iOS","html":"$html"}""",
                ToolCallContext(session.id.value, "r1", "t1"),
            )
            assertTrue(res.success)
            val ref = Json.parseToJsonElement(res.resultJson).jsonObject["page"]!!.jsonPrimitive.content
            session.id to ref
        } finally {
            runtime.shutdown()
            store.close()
        }
    }

    private suspend fun readPageInFreshRun(root: String, ref: String, deleteSessionId: SessionId?): String? {
        val store = FlogSessionStore(root)
        val runtime = DefaultAgentRuntime(store = store, config = RuntimeConfig(modelClient = StubModelClient))
        return try {
            val reg = SimpleRegistrar()
            PagesPlugin(storeProvider = { store }).register(reg, runtimeBridge(runtime))
            if (deleteSessionId != null) runtime.deleteSession(deleteSessionId)
            val route = reg.routes.first { it.method == PageRequests.READ.name }
            val raw = route.handler.handle(
                ProtocolJson.encodeToJsonElement(PageReadParams.serializer(), PageReadParams(ref)),
                ExtensionRpcContext("ios-restart-test", PageRequests.READ.name, ConnectionCeiling(), null),
            )
            ProtocolJson.decodeFromJsonElement(PageReadResult.serializer(), assertNotNull(raw)).html
        } finally {
            runtime.shutdown()
            store.close()
        }
    }

    private fun runtimeBridge(runtime: DefaultAgentRuntime) = object : PluginRuntimeBridge {
        override suspend fun contributeExtension(sessionId: SessionId, contribution: ExtensionContribution): CommitResult =
            runtime.contributeExtension(sessionId, contribution)
    }

    private object StubModelClient : ModelClient {
        override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(ModelEvent.Completed)
    }

    private class SimpleRegistrar : PluginRegistrar {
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
