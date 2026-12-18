package cc.noharry.agent.appserver.memory

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ServerFeatures

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`memory`) providing the `user_memory` tool, per-turn memory
 * `ContextContributor`, and `memory/{read,setEnabled,write,delete,clear}` extension routes.
 */
@ExperimentalAppServerApi
class MemoryPlugin(
    private val context: Context,
    private val page: String? = null,
) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    private val appContext: Context = context.applicationContext ?: context

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        UserMemoryStore.start(appContext, page)
        registrar.addFeatureFlag(ServerFeatures.MEMORY)
        registrar.addToolProvider(UserMemoryToolProvider(appContext, page))
        registrar.addContextContributor(UserMemoryContextContributor(appContext))
        memoryExtensionRoutes(appContext, pluginId).forEach(registrar::addExtensionRoute)
    }

    override suspend fun onShutdown() {
        UserMemoryStore.stop()
    }

    /** Clears stored memories whether the plugin is running or stopped. */
    fun clearData(): Boolean = UserMemoryStore.deleteBook(appContext)

    companion object {
        const val PLUGIN_ID: String = "memory"
        const val MEMORY_READ_METHOD: String = "memory/read"
    }
}
