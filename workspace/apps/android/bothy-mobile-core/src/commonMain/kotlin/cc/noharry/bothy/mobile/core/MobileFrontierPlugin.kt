package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge

/**
 * Pure-KMP Frontier Agent plugin shared identically across Android (`BothyMobileServer`),
 * iOS (`BothyIosMobileBridge`), and JVM (`BothyJvmMobileHost`).
 *
 * Registers trusted read-only `ask_user`, `update_todo`, and SSRF-guarded `web_fetch` tools,
 * plus live checklist and Plan Mode context contributors.
 */
class MobileFrontierPlugin(
    private val planModeSupplier: () -> Boolean = { false },
    webFetchTransport: MobileWebFetchTransport = createDefaultMobileWebFetchTransport(),
) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    val todoProvider: MobileTodoToolProvider = MobileTodoToolProvider()
    val webProvider: MobileWebToolProvider = MobileWebToolProvider(transport = webFetchTransport)

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(MobileAskUserToolProvider(runtimeBridge::askQuestion))
        registrar.addToolProvider(todoProvider)
        registrar.addToolProvider(webProvider)
        registrar.addContextContributor(todoProvider.asContextContributor())
        registrar.addContextContributor(MobilePlanMode.asContextContributor(planModeSupplier))
        registrar.addTurnLifecycleHook(todoProvider.asTurnLifecycleHook())
    }

    suspend fun clearData(): Boolean {
        todoProvider.clearAll()
        return true
    }

    companion object {
        const val PLUGIN_ID: String = "mobile-frontier"
    }
}
