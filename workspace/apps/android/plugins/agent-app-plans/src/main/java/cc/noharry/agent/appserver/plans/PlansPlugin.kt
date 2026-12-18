package cc.noharry.agent.appserver.plans

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.ServerFeatures

/**
 * Timed and watched plans plugin on KMP 1.0 [AppServerPlugin]: provides the `plan_manage` tool,
 * date/active-plans context contributor, `plans/{read,create,setEnabled,delete}` extension routes,
 * exact/inexact alarm scheduling via [PlanAlarmReceiver], and condition polling via [PlanWatcher].
 */
@ExperimentalAppServerApi
class PlansPlugin(
    context: Context,
    private val mcpBridge: PlanMcpBridge = PlanMcpBridge.EMPTY,
    private val deliverySink: PlanDeliverySink = PlanDeliverySink.NOOP,
    private val approvalModeProvider: () -> ConfirmationMode = { ConfirmationMode.ASK_EVERY_TIME },
) : AppServerPlugin {
    private val appContext: Context = context.applicationContext ?: context

    override val pluginId: String = "plans"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        PlanWatcher.mcpBridge = mcpBridge
        PlanRunner.start(appContext, mcpBridge, deliverySink, approvalModeProvider)
        registrar.addFeatureFlag(ServerFeatures.PLANS)
        registrar.addToolProvider(PlanToolProvider(PlanHost(appContext, mcpBridge) { PlanRunner.running }))
        registrar.addContextContributor(PlanContextContributor())
        buildPlanRoutes(appContext, pluginId).forEach(registrar::addExtensionRoute)
    }

    override suspend fun onShutdown() {
        PlanRunner.stop(appContext)
    }

    companion object {
        const val PLANS_READ_METHOD: String = "plans/read"

        fun startOnBoot(context: Context) {
            PlanRunner.init(context.applicationContext ?: context)
        }
    }
}
