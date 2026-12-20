package cc.noharry.agent.appserver.pages

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageReadResult
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.SessionStore
import kotlinx.coroutines.withContext

/**
 * Canonical KMP 1.0 [AppServerPlugin] (`pages`) registering `show_html`, per-turn visibility guidance,
 * `.flog` durable extension records with cold-restart read-through via [SessionStore],
 * `HostTurnLifecycleHook.beforeSessionDelete` cache cleanup, and `pages/read` + `app/inFront` routes.
 */
@ExperimentalAppServerApi
expect class PagesPlugin(
    whenToDraw: List<String> = emptyList(),
    hasCards: () -> Boolean = { false },
    storeProvider: () -> SessionStore? = { null },
) : AppServerPlugin {
    override val pluginId: String
    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge)
    fun clearData(sessionId: String? = null): Boolean

    companion object {
        val PLUGIN_ID: String
    }
}

internal fun kmpPageExtensionRoutes(
    cache: PageCacheBackend,
    log: PageLog?,
    appInFront: PageFrontFlag,
    ownerId: String = PAGES_PLUGIN_ID,
): List<ExtensionRoute> = listOf(
    ExtensionRoute(PageRequests.READ.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(PageReadParams.serializer(), requireNotNull(raw))
        val html = withContext(pagesIoDispatcher) {
            cache.read(params.reference) ?: log?.readDurable(params.reference)?.also { restored ->
                cache.put(params.reference, restored)
            }
        }
        ProtocolJson.encodeToJsonElement(PageReadResult.serializer(), PageReadResult(html))
    },
    ExtensionRoute(FeatureRequests.APP_IN_FRONT.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), requireNotNull(raw))
        appInFront.set(params.on)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
)

internal suspend fun registerKmpPagesPlugin(
    pluginId: String,
    cache: PageCacheBackend,
    appInFront: PageFrontFlag,
    whenToDraw: List<String>,
    hasCards: () -> Boolean,
    storeProvider: () -> SessionStore?,
    registrar: PluginRegistrar,
    runtimeBridge: PluginRuntimeBridge,
    onLogCreated: (PageLog) -> Unit = {},
) {
    val log = PageLog(bridge = runtimeBridge, storeProvider = storeProvider)
    onLogCreated(log)
    registrar.addFeatureFlag(pluginId)
    registrar.addToolProvider(
        PageToolProvider(
            onScreen = { appInFront.get() },
            cards = hasCards,
            save = { sessionId, html -> cache.save(sessionId, html) },
            onSaved = { sessionId, reference, title, html -> log.record(sessionId, reference, title, html) },
            onRollback = { reference -> cache.remove(reference) },
        ),
    )
    registrar.addContextContributor(
        ContextContributor {
            val blocks = if (appInFront.get()) whenToDraw else listOf(awayRule())
            if (blocks.isEmpty()) null else ContextContribution(namespace = pluginId, systemBlocks = blocks)
        },
    )
    registrar.addTurnLifecycleHook(
        object : HostTurnLifecycleHook {
            override suspend fun beforeSessionDelete(sessionId: SessionId) {
                cache.delete(sessionId.value)
                log.removeSession(sessionId.value)
            }
        },
    )
    kmpPageExtensionRoutes(cache, log, appInFront, pluginId).forEach(registrar::addExtensionRoute)
}

internal fun awayRule(): String = pageText(
    "用户现在没在看对话页（App 不在前台）：这次不画界面，用文字回答。",
    "The user is not looking at the conversation now (the app is not in front): draw no page this time; answer in words.",
)

internal const val PAGES_PLUGIN_ID = "pages"
