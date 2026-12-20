package cc.noharry.agent.appserver.memory

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryPluginTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown(): Unit = runBlocking {
        AppServerTesting.reset()
        UserMemoryStore.stop()
        UserMemoryStore.deleteBook(app)
    }

    @Test
    fun routesReadWriteToggleDeleteAndClearWorkOnAppServer() = runBlocking {
        val plugin = MemoryPlugin(app, page = "Settings -> Memory")
        val host = AndroidAppServerHost.install(
            context = app,
            serverName = "memory-test",
            plugins = listOf(plugin),
            discoverManifestPlugins = false,
        )
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("memory-test", "1.0"))
            assertTrue(ServerFeatures.MEMORY in init.features)
            val readMethod = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())

            val written = client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.HOME, "Prefer 22C in cabin"))
            assertTrue(written.saved)
            assertTrue(written.created)
            val view = client.request(readMethod, Empty)
            assertTrue(view.enabled)
            assertEquals(1, view.memories.size)
            assertEquals("Prefer 22C in cabin", view.memories.single().content)

            val refused = client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.OTHER, "My password is 123456"))
            assertFalse(refused.saved)

            client.request(MemoryRequests.SET_ENABLED, FlagParams(false))
            assertFalse(client.request(readMethod, Empty).enabled)
            client.request(MemoryRequests.SET_ENABLED, FlagParams(true))
            assertTrue(client.request(readMethod, Empty).enabled)

            client.request(MemoryRequests.DELETE, IdParams(view.memories.single().id))
            assertTrue(client.request(readMethod, Empty).memories.isEmpty())

            client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.IDENTITY, "Call me Sam"))
            assertTrue(client.request(MemoryRequests.CLEAR, Empty).done)
            assertTrue(client.request(readMethod, Empty).memories.isEmpty())
        } finally {
            client.close()
            scope.cancel()
        }
    }
}
