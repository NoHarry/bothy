package cc.noharry.agent.appserver.image

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.SessionId

/**
 * Android [ImagesPlugin] actual preserving the existing `(Context, shownOn, embeddedValues)` constructor
 * alongside the pure-KMP `(ImagePluginBackend, shownOn)` constructor.
 */
@ExperimentalAppServerApi
actual class ImagesPlugin : AppServerPlugin {
    private val appContext: Context?
    private val backend: ImagePluginBackend?
    private val shownOn: String?
    private val embeddedValues: () -> Map<String, String>

    actual constructor(
        backend: ImagePluginBackend,
        shownOn: String?,
    ) {
        this.appContext = null
        this.backend = backend
        this.shownOn = shownOn
        this.embeddedValues = { emptyMap() }
    }

    constructor(
        context: Context,
        shownOn: String? = null,
        embeddedValues: () -> Map<String, String> = { emptyMap() },
    ) {
        this.appContext = context.applicationContext ?: context
        this.backend = null
        this.shownOn = shownOn
        this.embeddedValues = embeddedValues
    }

    actual override val pluginId: String = PLUGIN_ID

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        val ctx = appContext
        if (ctx == null) {
            running = true
            registerKmpImagesPlugin(
                pluginId = pluginId,
                backend = checkNotNull(backend),
                shownOn = shownOn,
                isRunning = { running },
                registrar = registrar,
                runtimeBridge = runtimeBridge,
            )
            return
        }
        seedEmbeddedImageModel(ctx, embeddedValues)
        running = true
        registrar.addFeatureFlag(PLUGIN_ID)
        registrar.addToolProvider(
            ImageToolProvider(
                context = ctx,
                shownOn = shownOn,
                board = { running },
                bridge = runtimeBridge,
            ),
        )
        registrar.addTurnLifecycleHook(
            object : HostTurnLifecycleHook {
                override suspend fun beforeSessionDelete(sessionId: SessionId) {
                    deleteSessionPictures(ctx, sessionId.value)
                }
            },
        )
        imageModelExtensionRoutes(ctx, pluginId).forEach(registrar::addExtensionRoute)
    }

    actual override suspend fun onShutdown() {
        running = false
        PictureBoard.clear()
    }

    actual companion object {
        actual const val PLUGIN_ID: String = IMAGES_PLUGIN_ID

        @Volatile
        internal var running: Boolean = false
            private set
    }
}
