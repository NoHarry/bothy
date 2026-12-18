package cc.noharry.agent.appserver.pages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
}
