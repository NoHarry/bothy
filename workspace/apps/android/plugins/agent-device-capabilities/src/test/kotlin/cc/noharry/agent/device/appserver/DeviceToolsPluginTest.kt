package cc.noharry.agent.device.appserver

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.AppServerTesting
import cc.noharry.agent.appserver.PluginDiscovery
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.InitializeParams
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DeviceToolsPluginTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun freshSwitches() {
        app.getSharedPreferences("device_tools_config", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun bare() = runBlocking { AppServerTesting.reset() }

    @Test
    fun manifestDiscoveryFindsPluginUnlessIgnored() {
        assertTrue(DeviceToolsPlugin in PluginDiscovery.find(app))
        assertFalse(DeviceToolsPlugin in PluginDiscovery.find(app, ignoredPlugins = setOf("device-tools")))
    }

    @Test
    fun defaultEnabledFlagsAndExtensionRoutesWorkOnAppServer() = runBlocking {
        DeviceToolsPlugin.bindContext(app)
        val host = AndroidAppServerHost.install(
            context = app,
            serverName = "device-tools-test",
            discoverManifestPlugins = true,
        )
        host.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = AppClient(host.openInProcessChannel(), scope)
        try {
            val init = client.initialize(InitializeParams("device-tools-test", "1.0"))
            assertTrue(ServerFeatures.DEVICE_MEDIA in init.features)
            val listMethod = RequestMethod(DEVICE_TOOLS_LIST_METHOD, Empty.serializer(), DeviceToolsListResult.serializer())
            val setMethod = RequestMethod(DEVICE_TOOLS_SET_ENABLED_METHOD, EnabledParams.serializer(), Empty.serializer())
            val initial = client.request(listMethod, Empty).servers
            assertEquals(listOf(DEVICE_CALENDAR_TOOL_SERVER, DEVICE_NOTIFICATIONS_TOOL_SERVER, DEVICE_MEDIA_TOOL_SERVER), initial.map { it.id })
            assertEquals(listOf(false, false, true), initial.map { it.enabled })

            client.request(setMethod, EnabledParams(DEVICE_CALENDAR_TOOL_SERVER, true))
            client.request(setMethod, EnabledParams(DEVICE_MEDIA_TOOL_SERVER, false))
            val updated = client.request(listMethod, Empty).servers
            assertTrue(updated.first { it.id == DEVICE_CALENDAR_TOOL_SERVER }.enabled)
            assertFalse(updated.first { it.id == DEVICE_MEDIA_TOOL_SERVER }.enabled)
        } finally {
            client.close()
            scope.cancel()
        }
    }
}
