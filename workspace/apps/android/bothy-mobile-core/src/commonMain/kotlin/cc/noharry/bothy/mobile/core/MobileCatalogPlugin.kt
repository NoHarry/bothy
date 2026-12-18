package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.DataClearResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.PluginListResult
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceEndpointView
import cc.noharry.agent.appserver.protocol.ServiceListResult
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.models.ModelApi
import cc.noharry.agent.models.ModelProviderCatalog
import cc.noharry.agent.models.ModelProviderSpec
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Pure-KMP mobile core plugin registered on both Android and iOS hosts.
 *
 * Publishes mobile feature flags, injects mobile web/transaction context rules, and exposes
 * canonical extension routes (`services/list`, `app/inFront`, `app/languageChanged`, `usage/read`,
 * `plugins/list`, `data/clear`) backed directly by `:agent-models` and host callbacks.
 */
class MobileCatalogPlugin(
    private val pluginIdsSupplier: () -> List<String> = { listOf("models", "mobile-core") },
    private val registerAppInFront: Boolean = true,
    private val onClearData: suspend (List<String>) -> Boolean = { true },
    private val onUsageRead: suspend () -> UsageData = { UsageData() },
) : AppServerPlugin {
    override val pluginId: String = "mobile-core"

    private val _appInFront = MutableStateFlow(true)
    val appInFront: StateFlow<Boolean> = _appInFront.asStateFlow()

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addFeatureFlag(MOBILE_FEATURE_FLAG)
        registrar.addFeatureFlag(ServerFeatures.FILE_WRITING)
        registrar.addFeatureFlag(ServerFeatures.WEB)
        registrar.addContextContributor(MobileContextContributor)
        buildRoutes().forEach(registrar::addExtensionRoute)
    }

    private fun buildRoutes(): List<ExtensionRoute> = buildList {
        add(route(ServiceRequests.LIST.name) { _ ->
            val services = ModelProviderCatalog.builtIn.map(::toServiceView)
            ProtocolJson.encodeToJsonElement(ServiceListResult.serializer(), ServiceListResult(services))
        })
        if (registerAppInFront) {
            add(route(FeatureRequests.APP_IN_FRONT.name) { raw ->
                val p = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), raw ?: JsonObject(emptyMap()))
                _appInFront.value = p.on
                ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
            })
        }
        add(route(FeatureRequests.LANGUAGE_CHANGED.name) { _ ->
            ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
        })
        add(route(UsageRequests.READ.name) { _ ->
            ProtocolJson.encodeToJsonElement(UsageData.serializer(), onUsageRead())
        })
        add(route(PluginRequests.LIST.name) { _ ->
            val list = pluginIdsSupplier().distinct().map { id ->
                PluginView(id = id, enabled = true, running = true, required = id in REQUIRED_PLUGINS)
            }
            ProtocolJson.encodeToJsonElement(PluginListResult.serializer(), PluginListResult(list))
        })
        add(route(SettingsRequests.DATA_CLEAR.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(DataClearParams.serializer(), raw ?: JsonObject(emptyMap()))
            val cleared = onClearData(params.also)
            ProtocolJson.encodeToJsonElement(DataClearResult.serializer(), DataClearResult(cleared))
        })
    }

    private fun route(
        method: String,
        block: suspend (JsonElement?) -> JsonElement,
    ): ExtensionRoute = ExtensionRoute(
        method = method,
        ownerId = pluginId,
        requiresInteractive = false,
        handler = ExtensionRpcHandler { raw, _ -> block(raw) },
    )

    private companion object {
        val REQUIRED_PLUGINS = setOf("models", "mobile-core")
    }
}

private object MobileContextContributor : ContextContributor {
    override suspend fun contribute(request: ContextContributionRequest): ContextContribution =
        ContextContribution(
            namespace = "mobile_core",
            systemBlocks = listOf(MOBILE_WEB_SEARCH_RULE, MOBILE_TRANSACTION_HINT),
        )
}

internal fun toServiceView(spec: ModelProviderSpec): ServiceView = ServiceView(
    id = spec.id,
    label = spec.displayName,
    endpoints = spec.endpoints.map { ep ->
        ServiceEndpointView(
            endpoint = mapWireToProviderEndpoint(ep.api),
            baseUrl = ep.baseUrl,
            region = ep.region,
        )
    },
    keyHint = spec.envVars.firstOrNull().orEmpty(),
    listsModels = true,
)

private fun mapWireToProviderEndpoint(api: String): ProviderEndpoint = when (ModelApi.normalize(api)) {
    ModelApi.ANTHROPIC_MESSAGES -> ProviderEndpoint.MESSAGES
    ModelApi.OPENAI_RESPONSES, ModelApi.OPENAI_CODEX_RESPONSES -> ProviderEndpoint.RESPONSES
    else -> ProviderEndpoint.CHAT_COMPLETIONS
}
