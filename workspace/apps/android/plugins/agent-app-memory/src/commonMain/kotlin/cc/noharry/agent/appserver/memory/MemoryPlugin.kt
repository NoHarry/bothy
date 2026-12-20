package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`memory`) providing the `user_memory` tool, per-turn memory
 * `ContextContributor`, and `memory/{read,setEnabled,write,delete,clear,lessons}` extension routes.
 */
@ExperimentalAppServerApi
expect class MemoryPlugin(
    profileRoot: String,
    page: String? = null,
) : AppServerPlugin {
    override val pluginId: String
    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge)
    override suspend fun onShutdown()

    /** Clears stored memories cleanly across all KMP targets. */
    suspend fun clearAll(): Boolean

    companion object {
        val PLUGIN_ID: String
        val MEMORY_READ_METHOD: String
    }
}

internal const val MEMORY_PLUGIN_ID = "memory"
internal const val MEMORY_READ_ROUTE = "memory/read"
