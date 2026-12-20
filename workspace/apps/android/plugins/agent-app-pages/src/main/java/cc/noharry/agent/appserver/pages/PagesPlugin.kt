package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.SessionStore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android [PagesPlugin] actual preserving the existing `(Context, whenToDraw, hasCards)` disk-cached
 * constructor alongside the pure-KMP `(whenToDraw, hasCards, storeProvider)` constructor.
 */
@ExperimentalAppServerApi
actual class PagesPlugin : AppServerPlugin {
    private val appContext: Context?
    private val whenToDraw: List<String>
    private val hasCards: () -> Boolean
    private val storeProvider: () -> SessionStore?

    actual constructor(
        whenToDraw: List<String>,
        hasCards: () -> Boolean,
        storeProvider: () -> SessionStore?,
    ) {
        this.appContext = null
        this.whenToDraw = whenToDraw
        this.hasCards = hasCards
        this.storeProvider = storeProvider
    }

    constructor(
        context: Context,
        whenToDraw: List<String> = emptyList(),
        hasCards: () -> Boolean = { false },
        storeProvider: () -> SessionStore? = { null },
    ) {
        this.appContext = context.applicationContext ?: context
        this.whenToDraw = whenToDraw
        this.hasCards = hasCards
        this.storeProvider = storeProvider
    }

    actual override val pluginId: String = PLUGIN_ID

    private val appInFrontAtomic = AtomicBoolean(true)
    private val appInFrontFlag = PageFrontFlag(true)
    private val memoryCache = InMemoryPageCache()
    private var activeLog: PageLog? = null

    actual override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        val ctx = appContext
        if (ctx == null) {
            registerKmpPagesPlugin(
                pluginId = pluginId,
                cache = memoryCache,
                appInFront = appInFrontFlag,
                whenToDraw = whenToDraw,
                hasCards = hasCards,
                storeProvider = storeProvider,
                registrar = registrar,
                runtimeBridge = runtimeBridge,
                onLogCreated = { activeLog = it },
            )
            return
        }
        val log = PageLog(ctx, runtimeBridge, storeProvider)
        activeLog = log
        registrar.addFeatureFlag(PLUGIN_ID)
        registrar.addToolProvider(
            PageToolProvider(
                context = ctx,
                onScreen = { appInFrontAtomic.get() },
                cards = hasCards,
                onSaved = { sessionId, reference, title, html -> log.record(sessionId, reference, title, html) },
            ),
        )
        registrar.addContextContributor(
            ContextContributor {
                val blocks = if (appInFrontAtomic.get()) whenToDraw else listOf(awayRule())
                if (blocks.isEmpty()) null else ContextContribution(namespace = PLUGIN_ID, systemBlocks = blocks)
            },
        )
        registrar.addTurnLifecycleHook(
            object : HostTurnLifecycleHook {
                override suspend fun beforeSessionDelete(sessionId: SessionId) {
                    deleteDrawnPages(ctx, sessionId.value)
                    log.removeSession(sessionId.value)
                    memoryCache.delete(sessionId.value)
                }
            },
        )
        pageExtensionRoutes(ctx, log, appInFrontAtomic, pluginId).forEach(registrar::addExtensionRoute)
    }

    /** Clears cached drawn pages and in-memory fallbacks for [sessionId], or all sessions when null. */
    actual fun clearData(sessionId: String?): Boolean {
        activeLog?.removeSession(sessionId)
        val memoryCleared = memoryCache.delete(sessionId)
        val ctx = appContext
        return if (ctx != null) deleteDrawnPages(ctx, sessionId) && memoryCleared else memoryCleared
    }

    actual companion object {
        actual const val PLUGIN_ID: String = PAGES_PLUGIN_ID
    }
}
