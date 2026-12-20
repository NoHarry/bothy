package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi

@ExperimentalAppServerApi
actual class MemoryPlugin actual constructor(
    profileRoot: String,
    private val page: String?,
) : AppServerPlugin {
    actual override val pluginId: String = PLUGIN_ID

    private val backend = KmpMemoryBackend(profileRoot, page)

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registerKmpMemoryPlugin(pluginId, backend, page, registrar)
    }

    actual override suspend fun onShutdown() {
        backend.resetInMemory()
    }

    actual suspend fun clearAll(): Boolean = backend.clearAll()

    actual companion object {
        actual const val PLUGIN_ID: String = MEMORY_PLUGIN_ID
        actual const val MEMORY_READ_METHOD: String = MEMORY_READ_ROUTE
    }
}
