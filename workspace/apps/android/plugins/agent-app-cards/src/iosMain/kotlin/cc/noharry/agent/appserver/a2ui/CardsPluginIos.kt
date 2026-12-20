package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.spi.ToolProvider

@ExperimentalAppServerApi
actual class CardsPlugin actual constructor(
    private val bindableProviders: () -> List<ToolProvider>,
    private val cardHooks: () -> CardHooks,
) : AppServerPlugin {
    actual override val pluginId: String = PLUGIN_ID

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registerCardsPlugin(pluginId, bindableProviders, cardHooks, registrar, runtimeBridge)
    }

    actual override suspend fun onShutdown() {
        shutdownCardsPlugin()
    }

    actual companion object {
        actual const val PLUGIN_ID: String = CARDS_PLUGIN_ID
        actual const val CARDS_READ_METHOD: String = CARDS_READ_ROUTE
    }
}
