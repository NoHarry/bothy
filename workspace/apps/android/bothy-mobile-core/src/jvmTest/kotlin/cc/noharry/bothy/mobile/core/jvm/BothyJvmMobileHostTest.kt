package cc.noharry.bothy.mobile.core.jvm

import cc.noharry.agent.appserver.a2ui.CardsPlugin
import cc.noharry.agent.appserver.a2ui.CardsReadParams
import cc.noharry.agent.appserver.a2ui.CardsReadResult
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.mobile.core.MOBILE_FEATURE_FLAG
import cc.noharry.bothy.mobile.core.MobileFrontierPlugin
import cc.noharry.bothy.mobile.core.clearAllSessionsPaginated
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive

class BothyJvmMobileHostTest {
    @Test
    fun jvmMobileHostExposesUnifiedCardsPagesAndMemoryPlugins() = runBlocking {
        val dir = Files.createTempDirectory("bothy-jvm-mobile-host").toFile()
        val host = BothyJvmMobileHost.open(profileDir = dir)
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("bothy-jvm-test", "1.0"))
            assertTrue("models" in init.features)
            assertTrue(MOBILE_FEATURE_FLAG in init.features)
            assertTrue(ServerFeatures.CARDS in init.features)
            assertTrue(PagesPlugin.PLUGIN_ID in init.features)
            assertTrue(ServerFeatures.MEMORY in init.features)

            val plugins = client.request(PluginRequests.LIST, Empty).plugins.map { it.id }.toSet()
            assertTrue(setOf("models", "mobile-core", MobileFrontierPlugin.PLUGIN_ID, "cards", "pages", "memory").all { it in plugins })

            assertFalse(host.server.currentConfig().planMode)
            val planOn = client.request(ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("planMode", JsonPrimitive(true)))
            assertTrue(planOn.planMode)
            assertTrue(host.server.currentConfig().planMode)
            val planOff = client.request(ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("planMode", JsonPrimitive(false)))
            assertFalse(planOff.planMode)

            val session = client.createSession(SessionCreateParams(title = "JVM Host"))
            val writeOk = client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.HOME, "Prefer dark mode"))
            assertTrue(writeOk.saved)
            val writeSecret = client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.OTHER, "password is 123456"))
            assertFalse(writeSecret.saved)
            val readMem = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
            assertEquals("Prefer dark mode", client.request(readMem, Empty).memories.single().content)

            val cardsMethod = RequestMethod(CardsPlugin.CARDS_READ_METHOD, CardsReadParams.serializer(), CardsReadResult.serializer())
            assertNull(client.request(cardsMethod, CardsReadParams(session.sessionId)).offer)

            client.request(FeatureRequests.APP_IN_FRONT, FlagParams(true))
            assertNull(client.request(PageRequests.READ, PageReadParams("drawn-pages/none/page-1.html")).html)
        } finally {
            client.close()
            scope.cancel()
            host.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun dataClearDeletesAllSessionsAndMemoriesAcrossRestartAndMultiplePages() = runBlocking {
        val dir = Files.createTempDirectory("bothy-jvm-clear").toFile()
        val readMem = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
        try {
            withHostClient(dir) { host, client ->
                repeat(5) { idx -> client.createSession(SessionCreateParams(title = "Paged-$idx")) }
                assertEquals(5, client.listSessions(SessionListParams(limit = 50)).items.size)
                clearAllSessionsPaginated(openChannel = { host.openInProcessChannel("paged-test") }, pageSize = 2)
                assertTrue(client.listSessions(SessionListParams(limit = 50)).items.isEmpty())

                repeat(3) { idx -> client.createSession(SessionCreateParams(title = "Clear-$idx")) }
                assertTrue(client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.IDENTITY, "Sam")).saved)
                assertTrue(client.request(SettingsRequests.DATA_CLEAR, DataClearParams(also = listOf("memory"))).cleared)
                assertTrue(client.listSessions(SessionListParams(limit = 50)).items.isEmpty())
                assertTrue(client.request(readMem, Empty).memories.isEmpty())
            }
            withHostClient(dir) { _, client ->
                assertTrue(client.listSessions(SessionListParams(limit = 50)).items.isEmpty())
                assertTrue(client.request(readMem, Empty).memories.isEmpty())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun withHostClient(
        dir: java.io.File,
        block: suspend (cc.noharry.agent.appserver.JvmAppServerHost, AppClient) -> Unit,
    ) {
        val host = BothyJvmMobileHost.open(profileDir = dir)
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            client.initialize(InitializeParams("bothy-jvm-clear-test", "1.0"))
            block(host, client)
        } finally {
            client.close()
            scope.cancel()
            host.shutdown()
        }
    }
}
