package cc.noharry.agent.appserver.image

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import kotlin.concurrent.Volatile

@ExperimentalAppServerApi
actual class ImagesPlugin actual constructor(
    private val backend: ImagePluginBackend,
    private val shownOn: String?,
) : AppServerPlugin {
    actual override val pluginId: String = PLUGIN_ID

    @Volatile
    private var running: Boolean = false

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        running = true
        registerKmpImagesPlugin(
            pluginId = pluginId,
            backend = backend,
            shownOn = shownOn,
            isRunning = { running },
            registrar = registrar,
            runtimeBridge = runtimeBridge,
        )
    }

    actual override suspend fun onShutdown() {
        running = false
        PictureBoard.clear()
    }

    actual companion object {
        actual const val PLUGIN_ID: String = IMAGES_PLUGIN_ID
    }
}
