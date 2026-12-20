@file:OptIn(cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class)

package cc.noharry.agent.appserver.a2a

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.protocol.A2aProfileDraft
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class A2aPluginTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown(): Unit = runBlocking {
        AppServerTesting.reset()
    }

    @Test
    fun a2aPluginRegistersRoutesManagesProfilesAndServerToken() = runBlocking {
        val hostConfig = object : A2aHost {
            override val localServer: Boolean = true
            override val nicknames: List<String> = listOf("个人助手")
        }
        val plugin = A2aPlugin(app, host = hostConfig)
        val host = AndroidAppServerHost.install(app, serverName = "a2a-test", plugins = listOf(plugin), discoverManifestPlugins = false)
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("a2a-test", "1.0"))
            assertTrue(A2aPlugin.FEATURE_A2A in init.features)

            val token = client.request(SettingsRequests.A2A_SERVER_TOKEN, Empty).text
            assertEquals(64, token.length)

            val saved = client.request(
                SettingsRequests.A2A_PROFILE_SAVE,
                A2aProfileDraft(
                    label = "Grok Bot",
                    moduleId = DIRECT_MODULE_ID,
                    endpoint = "https://grok.example.com/a2a",
                    allowLoopback = false,
                    description = "Personal assistant",
                    token = "tok-123",
                ),
            )
            assertNull(saved.error)

            val readMethod = RequestMethod(A2aPlugin.A2A_READ_METHOD, Empty.serializer(), A2aReadResult.serializer())
            val state = client.request(readMethod, Empty)
            val created = state.a2aClients.profiles.first { it.label == "Grok Bot" }
            assertFalse(created.enabled)

            client.request(SettingsRequests.A2A_PROFILE_SET_ENABLED, EnabledParams(created.id, enabled = true))
            assertTrue(client.request(readMethod, Empty).a2aClients.profiles.first { it.id == created.id }.enabled)

            client.request(SettingsRequests.A2A_PROFILE_SET_ENABLED, EnabledParams(created.id, enabled = false))
            assertFalse(client.request(readMethod, Empty).a2aClients.profiles.first { it.id == created.id }.enabled)

            client.request(SettingsRequests.A2A_PROFILE_DELETE, IdParams(created.id))
            assertTrue(client.request(readMethod, Empty).a2aClients.profiles.none { it.id == created.id })
        } finally {
            client.close()
            scope.cancel()
        }
    }
}
