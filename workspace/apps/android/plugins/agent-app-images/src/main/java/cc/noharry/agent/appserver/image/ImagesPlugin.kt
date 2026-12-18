package cc.noharry.agent.appserver.image

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.SessionId
import java.util.Locale

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`images`) registering `image_generate`, `imageModel/{read,save,models,try}`,
 * `pictures/read`, `.flog` durable extension records, and `HostTurnLifecycleHook.beforeSessionDelete` cleanup.
 */
@ExperimentalAppServerApi
class ImagesPlugin(
    private val context: Context,
    private val shownOn: String? = null,
    private val embeddedValues: () -> Map<String, String> = { emptyMap() },
) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    private val appContext: Context = context.applicationContext ?: context

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        seedEmbeddedImageModel(appContext, embeddedValues)
        running = true
        registrar.addFeatureFlag(PLUGIN_ID)
        registrar.addToolProvider(
            ImageToolProvider(
                context = appContext,
                shownOn = shownOn,
                board = { running },
                bridge = runtimeBridge,
            ),
        )
        registrar.addTurnLifecycleHook(
            object : HostTurnLifecycleHook {
                override suspend fun beforeSessionDelete(sessionId: SessionId) {
                    deleteSessionPictures(appContext, sessionId.value)
                }
            },
        )
        imageModelExtensionRoutes(appContext, pluginId).forEach(registrar::addExtensionRoute)
    }

    override suspend fun onShutdown() {
        running = false
        PictureBoard.clear()
    }

    companion object {
        const val PLUGIN_ID: String = "images"

        @Volatile
        internal var running: Boolean = false
            private set
    }
}

internal fun imageText(zh: String, en: String): String =
    if (Locale.getDefault().language.equals("zh", ignoreCase = true)) zh else en
