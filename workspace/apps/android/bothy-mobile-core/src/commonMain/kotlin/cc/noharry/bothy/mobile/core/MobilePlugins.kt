package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.a2ui.CardsPlugin
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.SessionStore

/** Canonical KMP plugin ids shipped by `:bothy-mobile-core` across Android, JVM, and iOS. */
val MOBILE_CORE_PLUGIN_IDS: List<String> = listOf(
    "models",
    "mobile-core",
    MobileFrontierPlugin.PLUGIN_ID,
    CardsPlugin.PLUGIN_ID,
    PagesPlugin.PLUGIN_ID,
    MemoryPlugin.PLUGIN_ID,
)

/**
 * Shared pure-KMP first-party plugin bundle wired identically into iOS (`BothyIosMobileBridge`),
 * JVM (`BothyJvmMobileHost`), and any pure-KMP host.
 */
class MobilePluginBundle(
    val catalogPlugin: MobileCatalogPlugin,
    val frontierPlugin: MobileFrontierPlugin,
    val cardsPlugin: CardsPlugin,
    val pagesPlugin: PagesPlugin,
    val memoryPlugin: MemoryPlugin,
    planModeSupplier: () -> Boolean = { false },
) {
    val plugins: List<AppServerPlugin> = listOf(
        CoreModelsPlugin,
        catalogPlugin,
        frontierPlugin,
        cardsPlugin,
        pagesPlugin,
        MobilePlanModePlugin(memoryPlugin, planModeSupplier),
    )

    suspend fun clearPluginData(also: List<String>): Boolean {
        val todosCleared = frontierPlugin.clearData()
        val memoryCleared = if (MemoryPlugin.PLUGIN_ID in also) memoryPlugin.clearAll() else true
        val pagesCleared = pagesPlugin.clearData(null)
        return todosCleared && memoryCleared && pagesCleared
    }
}

/** Creates the unified pure-KMP plugin stack (`models`, `mobile-core`, `mobile-frontier`, `cards`, `pages`, `memory`). */
fun createMobilePluginBundle(
    profileRoot: String,
    extraPluginIds: List<String> = emptyList(),
    bindableProviders: () -> List<ToolProvider> = { emptyList() },
    sessionStoreProvider: () -> SessionStore? = { null },
    onClearSessions: suspend () -> Unit = { error("Session clearing is not configured on this host.") },
    onUsageRead: suspend () -> UsageData = { UsageData() },
    planModeSupplier: () -> Boolean = { false },
    webFetchTransport: MobileWebFetchTransport? = null,
    workspaceAdapterProvider: (() -> VirtualWorkspaceAdapter)? = null,
): MobilePluginBundle {
    val frontierPlugin = MobileFrontierPlugin(
        planModeSupplier = planModeSupplier,
        webFetchTransport = webFetchTransport ?: createDefaultMobileWebFetchTransport(),
        workspaceAdapterProvider = workspaceAdapterProvider,
    )
    val cardsPlugin = CardsPlugin(bindableProviders = bindableProviders)
    val pagesPlugin = PagesPlugin(
        whenToDraw = listOf(MOBILE_PAGES_RULE),
        hasCards = { true },
        storeProvider = sessionStoreProvider,
    )
    val memoryPlugin = MemoryPlugin(profileRoot = profileRoot, page = MOBILE_MEMORY_PAGE)
    val catalogPlugin = MobileCatalogPlugin(
        pluginIdsSupplier = { (MOBILE_CORE_PLUGIN_IDS + extraPluginIds).distinct() },
        registerAppInFront = false,
        onClearData = { also ->
            onClearSessions()
            val todosCleared = frontierPlugin.clearData()
            val memoryCleared = if (MemoryPlugin.PLUGIN_ID in also) memoryPlugin.clearAll() else true
            val pagesCleared = pagesPlugin.clearData(null)
            todosCleared && memoryCleared && pagesCleared
        },
        onUsageRead = onUsageRead,
    )
    return MobilePluginBundle(
        catalogPlugin = catalogPlugin,
        frontierPlugin = frontierPlugin,
        cardsPlugin = cardsPlugin,
        pagesPlugin = pagesPlugin,
        memoryPlugin = memoryPlugin,
        planModeSupplier = planModeSupplier,
    )
}
