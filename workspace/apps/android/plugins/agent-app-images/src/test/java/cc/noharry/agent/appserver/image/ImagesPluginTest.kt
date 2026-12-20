package cc.noharry.agent.appserver.image

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.ImageModelRequests
import cc.noharry.agent.appserver.protocol.ImageModelSaveParams
import cc.noharry.agent.appserver.protocol.InitializeParams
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
class ImagesPluginTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown(): Unit = runBlocking {
        AppServerTesting.reset()
        saveImageModelConfig(app, ImageModelConfig(), clearKey = true)
        deleteSessionPictures(app, null)
    }

    @Test
    fun imageModelReadAndSaveRoutesWorkOnCanonicalAppServer() = runBlocking {
        val plugin = ImagesPlugin(app, shownOn = "overlay")
        val host = AndroidAppServerHost.install(app, serverName = "images-test", plugins = listOf(plugin), discoverManifestPlugins = false)
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("images-test", "1.0"))
            assertTrue(ImagesPlugin.PLUGIN_ID in init.features)
            val saved = client.request(
                ImageModelRequests.SAVE,
                ImageModelSaveParams(
                    config = ImageModelConfig(enabled = true, baseUrl = "https://img.example.com/v1", model = "flux-1"),
                    replacementKey = "sk-img-secret",
                ),
            )
            assertNull(saved.problem)
            assertTrue(saved.config.ready)
            val read = client.request(ImageModelRequests.READ, Empty)
            assertEquals("flux-1", read.model)
            assertTrue(read.hasApiKey)
        } finally {
            client.close()
            scope.cancel()
        }
    }
}
