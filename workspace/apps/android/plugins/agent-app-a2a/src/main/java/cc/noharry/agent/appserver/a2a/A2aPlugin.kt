package cc.noharry.agent.appserver.a2a

import android.content.Context
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider

/**
 * KMP 1.0 A2A plugin: manages user remote-agent profiles (`a2a/profile/...`), exposes bridge tools
 * for enabled profiles, follows asynchronous delegations, and optionally runs the local loopback
 * A2A endpoint (`127.0.0.1:8766/a2a`) and client mode (`a2aClient/...`).
 */
@ExperimentalAppServerApi
class A2aPlugin(
    context: Context,
    private val host: A2aHost = A2aHost.NONE,
    private val turnRunner: A2aOutsideTurnRunner = A2aOutsideTurnRunner.NOOP,
    private val reportSink: A2aDelegationDeliverySink = A2aDelegationDeliverySink.NOOP,
) : AppServerPlugin {
    private val appContext: Context = context.applicationContext ?: context

    override val pluginId: String = "a2a"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        A2aRuntime.start(host)
        A2aProfiles.start(appContext)
        if (host.localServer) {
            A2aServerManager.start(appContext, host, turnRunner)
        }
        A2aDelegations.start(appContext, reportSink)
        registrar.addFeatureFlag(FEATURE_A2A)
        registrar.addToolProvider(DynamicA2aToolProvider(appContext))
        registrar.addContextContributor(A2aContextContributor(appContext))
        buildA2aRoutes(appContext, pluginId, host.localServer).forEach(registrar::addExtensionRoute)
    }

    override suspend fun onShutdown() {
        InboundFocus.localRun()
        A2aClientConsole.stop()
        A2aDelegations.stop()
        A2aServerManager.stop()
        A2aProfiles.close()
        A2aRuntime.stop()
    }

    companion object {
        const val FEATURE_A2A: String = "a2a"
        const val A2A_READ_METHOD: String = "a2a/read"
    }
}

private class DynamicA2aToolProvider(private val context: Context) : ToolProvider {
    override val providerId: String = "a2a"
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.serialized()

    override suspend fun listTools(): List<ToolDescriptor> =
        A2aProfiles.bridgeProviders(context).flatMap { provider ->
            provider.listTools().map { desc ->
                desc.copy(name = "${provider.providerId}__${desc.name}")
            }
        }

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val providers = A2aProfiles.bridgeProviders(this.context)
        val matched = providers.firstOrNull { toolName.startsWith("${it.providerId}__") }
            ?: providers.singleOrNull()
            ?: return ToolCallResult(false, """{"ok":false,"code":"UNKNOWN_AGENT","message":"Unknown A2A agent tool '$toolName'."}""")
        val innerName = toolName.removePrefix("${matched.providerId}__")
        return matched.callTool(innerName, argumentsJson, context)
    }
}

private class A2aContextContributor(private val context: Context) : ContextContributor {
    override suspend fun contribute(request: ContextContributionRequest): ContextContribution {
        val notes = A2aProfiles.bridgeProviders(context).map { it.runNote() }.filter(String::isNotBlank)
        return ContextContribution(namespace = "a2a", systemBlocks = notes)
    }
}

internal object A2aRuntime {
    @Volatile
    var host: A2aHost = A2aHost.NONE
        private set

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var voice: () -> A2aVoiceBridge? = { null }

    fun start(host: A2aHost) {
        this.host = host
        running = true
    }

    fun useHost(host: A2aHost) {
        this.host = host
    }

    fun stop() {
        running = false
        host = A2aHost.NONE
    }
}
