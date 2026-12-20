package cc.noharry.agent.appserver.pages

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.store.SessionStore

@ExperimentalAppServerApi
actual class PagesPlugin actual constructor(
    private val whenToDraw: List<String>,
    private val hasCards: () -> Boolean,
    private val storeProvider: () -> SessionStore?,
) : AppServerPlugin {
    actual override val pluginId: String = PLUGIN_ID

    private val cache = InMemoryPageCache()
    private val appInFront = PageFrontFlag(true)
    private var log: PageLog? = null

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registerKmpPagesPlugin(
            pluginId = pluginId,
            cache = cache,
            appInFront = appInFront,
            whenToDraw = whenToDraw,
            hasCards = hasCards,
            storeProvider = storeProvider,
            registrar = registrar,
            runtimeBridge = runtimeBridge,
            onLogCreated = { log = it },
        )
    }

    actual fun clearData(sessionId: String?): Boolean {
        log?.removeSession(sessionId)
        return cache.delete(sessionId)
    }

    actual companion object {
        actual const val PLUGIN_ID: String = PAGES_PLUGIN_ID
    }
}
