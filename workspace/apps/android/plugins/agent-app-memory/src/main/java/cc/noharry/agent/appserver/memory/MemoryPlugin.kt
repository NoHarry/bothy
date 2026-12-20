package cc.noharry.agent.appserver.memory

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ServerFeatures

/**
 * Android [MemoryPlugin] actual preserving the existing `(Context, page)` constructor and `clearData()`
 * alongside the pure-KMP `(profileRoot, page)` constructor backed by `MarkdownMemoryStore`.
 */
@ExperimentalAppServerApi
actual class MemoryPlugin : AppServerPlugin {
    private val appContext: Context?
    private val backend: KmpMemoryBackend?
    private val page: String?

    actual constructor(
        profileRoot: String,
        page: String?,
    ) {
        this.appContext = null
        this.backend = KmpMemoryBackend(profileRoot, page)
        this.page = page
    }

    constructor(
        context: Context,
        page: String? = null,
    ) {
        this.appContext = context.applicationContext ?: context
        this.backend = null
        this.page = page
    }

    actual override val pluginId: String = PLUGIN_ID

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        val ctx = appContext
        if (ctx == null) {
            registerKmpMemoryPlugin(pluginId, checkNotNull(backend), page, registrar)
            return
        }
        UserMemoryStore.start(ctx, page)
        registrar.addFeatureFlag(ServerFeatures.MEMORY)
        registrar.addToolProvider(UserMemoryToolProvider(ctx, page))
        registrar.addContextContributor(UserMemoryContextContributor(ctx))
        memoryExtensionRoutes(ctx, pluginId).forEach(registrar::addExtensionRoute)
    }

    actual override suspend fun onShutdown() {
        if (appContext != null) {
            UserMemoryStore.stop()
        } else {
            backend?.resetInMemory()
        }
    }

    /** Clears stored memories whether the plugin is running or stopped. */
    fun clearData(): Boolean = appContext?.let { UserMemoryStore.deleteBook(it) } ?: false

    actual suspend fun clearAll(): Boolean =
        appContext?.let { UserMemoryStore.deleteBook(it) } ?: backend?.clearAll() ?: false

    actual companion object {
        actual const val PLUGIN_ID: String = MEMORY_PLUGIN_ID
        actual const val MEMORY_READ_METHOD: String = MEMORY_READ_ROUTE
    }
}
