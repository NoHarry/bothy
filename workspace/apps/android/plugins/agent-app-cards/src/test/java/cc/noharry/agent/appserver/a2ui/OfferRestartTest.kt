package cc.noharry.agent.appserver.a2ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.view.WidgetCard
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
class OfferRestartTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown(): Unit = runBlocking {
        AppServerTesting.reset()
        OfferStore.clear()
    }

    @Test
    fun cardsPluginExposesReadRouteAndClearsOnSessionDelete() = runBlocking {
        val plugin = CardsPlugin(app)
        val host = AndroidAppServerHost.install(app, serverName = "cards-test", plugins = listOf(plugin), discoverManifestPlugins = false)
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("cards-test", "1.0"))
            assertTrue(ServerFeatures.CARDS in init.features)
            val session = client.createSession(SessionCreateParams(title = "Cards"))
            OfferStore.update(session.sessionId, "turn-1", 100L) {
                it.copy(cards = listOf(WidgetCard(title = "Weather", icon = null, value = null, subtitle = "Sunny", fields = emptyList(), items = emptyList())))
            }
            val readMethod = RequestMethod(CardsPlugin.CARDS_READ_METHOD, CardsReadParams.serializer(), CardsReadResult.serializer())
            val found = client.request(readMethod, CardsReadParams(session.sessionId))
            assertEquals("Weather", found.offer?.cards?.single()?.title)

            client.deleteSession(session.sessionId)
            val afterDelete = client.request(readMethod, CardsReadParams(session.sessionId))
            assertNull(afterDelete.offer)
        } finally {
            client.close()
            scope.cancel()
        }
    }
}
