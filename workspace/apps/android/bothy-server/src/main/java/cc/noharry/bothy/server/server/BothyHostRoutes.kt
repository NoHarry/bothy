package cc.noharry.bothy.server.server

import android.content.Context
import android.net.Uri
import cc.noharry.agent.androiduse.appserver.AndroidUsePlugin
import cc.noharry.agent.androiduse.appserver.loadAndroidUseEnabled
import cc.noharry.agent.appserver.a2a.loadA2aProfiles
import cc.noharry.agent.appserver.android.SafWorkspaceBridge
import cc.noharry.agent.appserver.memory.UserMemoryStore
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.A2aModuleState
import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.AndroidUseView
import cc.noharry.agent.appserver.protocol.CapabilityRequests
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.DataClearResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.McpRequests
import cc.noharry.agent.appserver.protocol.McpStatusView
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.ModelListResult
import cc.noharry.agent.appserver.protocol.PluginListResult
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.ProviderCreateResult
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.protocol.ServiceBalanceResult
import cc.noharry.agent.appserver.protocol.ServiceCheckView
import cc.noharry.agent.appserver.protocol.ServiceListResult
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TextResult
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.androiduse.AndroidUseAccessibility
import cc.noharry.bothy.protocol.BothyStateRequests
import cc.noharry.bothy.protocol.toApprovalMode
import cc.noharry.bothy.server.mcp.McpSecrets
import cc.noharry.bothy.server.mcp.deleteMcpServer
import cc.noharry.bothy.server.mcp.loadMcpProviders
import cc.noharry.bothy.server.mcp.loadMcpServers
import cc.noharry.bothy.server.mcp.previewMcpServerTools
import cc.noharry.bothy.server.mcp.saveMcpServer
import cc.noharry.bothy.server.mcp.setMcpServerEnabled
import cc.noharry.bothy.server.model.DeepSeekProbes
import cc.noharry.bothy.server.model.ProviderConfig
import cc.noharry.bothy.server.model.bothyServiceCatalog
import cc.noharry.bothy.server.model.fetchDeepSeekBalance
import cc.noharry.bothy.server.tools.bothySkills
import cc.noharry.bothy.server.tools.loadBothyBasicTools
import cc.noharry.bothy.server.tools.loadSubagentKinds
import cc.noharry.bothy.server.tools.loadSubagentSettings
import cc.noharry.bothy.server.tools.saveSubagentKind
import cc.noharry.bothy.server.tools.saveSubagentSettings
import cc.noharry.bothy.server.tools.setBothyBasicTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * KMP 1.0 [AppServerPlugin] registering Bothy's host catalog, settings, MCP, service, plugin, and `bothy/state`
 * routes, keeping `BothyDomainHub` and `AppServer`'s Protocol v3 `config/...` store synchronized.
 */
internal class BothyHostCatalogPlugin(
    private val context: Context,
    private val activePluginIds: () -> List<String>,
) : AppServerPlugin {
    override val pluginId: String = "bothy-host-catalog"

    private val app: Context = context.applicationContext ?: context

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        BothyHostRoutes(app, activePluginIds).toExtensionRoutes(pluginId).forEach(registrar::addExtensionRoute)
        BothyDomainHub.follow(UserMemoryStore.memories) { items ->
            BothyDomainHub.updateDomain { it.copy(memory = it.memory.copy(memories = items)) }
        }
        BothyDomainHub.follow(UserMemoryStore.enabled) { on ->
            BothyDomainHub.updateDomain { it.copy(memory = it.memory.copy(enabled = on)) }
        }
        refreshDomainSnapshot(app)
    }
}

internal fun refreshDomainSnapshot(app: Context) {
    val cfg = ProviderConfig.load(app)
    val a2a = A2aModuleState(profiles = loadA2aProfiles(app))
    val mem = MemoryView(
        memories = UserMemoryStore.memories.value,
        enabled = UserMemoryStore.enabled.value,
    )
    val auState = when {
        !loadAndroidUseEnabled(app) -> AndroidUseState.OFF
        AndroidUseAccessibility.isConnected() -> AndroidUseState.CONNECTED
        AndroidUseAccessibility.isEnabled(app) -> AndroidUseState.WAITING
        else -> AndroidUseState.FAILED
    }
    BothyDomainHub.updateDomain { current ->
        current.copy(
            providerLabel = cfg.activeProfile.displayLabel,
            configEditor = cfg.editState(),
            stream = cfg.streamEnabled,
            androidUse = AndroidUseView(loadAndroidUseEnabled(app), auState),
            basicTools = loadBothyBasicTools(app),
            workspaceSelection = SafWorkspaceBridge.selectionState(app),
            skills = bothySkills(app).map { it.toView() },
            subagentSettings = loadSubagentSettings(app).toView(),
            subagentKinds = loadSubagentKinds(app).map { it.toView(app) },
            mcpProviders = loadMcpProviders(app),
            a2aClients = a2a,
            memory = mem,
        )
    }
}

internal class BothyHostRoutes(
    private val app: Context,
    private val activePluginIds: () -> List<String>,
) : BothyRouteModule {
    override fun BothyRouteTable.install() {
        installCoreDomainRoutes()
        installProviderRoutes()
        installMcpAndCapabilityRoutes()
        installServiceAndPluginRoutes()
    }

    private fun BothyRouteTable.installCoreDomainRoutes() {
        on(BothyStateRequests.READ) {
            refreshDomainSnapshot(app)
            BothyDomainHub.domain.value
        }
        on(FeatureRequests.LANGUAGE_CHANGED) {
            refreshDomainSnapshot(app)
            Empty
        }
        on(FeatureRequests.MCP_TOOLS_CHANGED) {
            refreshDomainSnapshot(app)
            Empty
        }
        on(UsageRequests.READ) { UsageData() }
        on(SettingsRequests.DATA_CLEAR) { params ->
            val ok = BothyDomainHub.runClearData(params)
            ServerLink.clearAllSessions()
            refreshDomainSnapshot(app)
            DataClearResult(cleared = ok)
        }
    }

    private fun BothyRouteTable.installProviderRoutes() {
        on(SettingsRequests.MODEL_SELECT) { params ->
            ProviderConfig.selectProfile(app, params.profileId, params.model)
            syncActiveProviderToAppServer(app, params.variant)
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.RUN_SET) { params ->
            params.confirmationMode?.let { mode ->
                BothyDomainHub.updateDomain { it.copy(confirmationMode = mode) }
                ServerLink.setApprovalMode(mode.toApprovalMode())
            }
            params.simulatedBackend?.let { sim ->
                BothyDomainHub.updateDomain { it.copy(simulated = sim) }
            }
            if (params.toggleStream) {
                val next = !ProviderConfig.load(app).streamEnabled
                ProviderConfig.setStream(app, next)
            }
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.PROVIDER_SAVE) { params ->
            ProviderConfig.saveActive(app, params.provider, params.endpoint, params.baseUrl, params.model, params.apiKey)
            syncActiveProviderToAppServer(app, null)
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.PROVIDER_CREATE) { params ->
            val id = ProviderConfig.createProfile(app, params.label, params.provider, params.endpoint, params.baseUrl, params.model, params.apiKey)
            syncActiveProviderToAppServer(app, null)
            refreshDomainSnapshot(app)
            ProviderCreateResult(id)
        }
        on(SettingsRequests.PROVIDER_DELETE) { params ->
            ProviderConfig.deleteProfile(app, params.id)
            syncActiveProviderToAppServer(app, null)
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.PROVIDER_FETCH_MODELS) { params ->
            val fetched = runCatching { ServerLink.fetchModels(params.profileId, params.baseUrl) }.getOrDefault(emptyList())
            ModelListResult(fetched)
        }
        on(SettingsRequests.PROVIDER_SAVE_MODELS) { params ->
            ProviderConfig.saveModels(app, params.editor.profileId, params.models)
            refreshDomainSnapshot(app)
            Empty
        }
    }

    private fun BothyRouteTable.installMcpAndCapabilityRoutes() {
        installMcpRoutes()
        installCapabilityRoutes()
        on(CapabilityRequests.SKILL_TEXT) { params ->
            val skill = bothySkills(app).firstOrNull { it.id == params.id }
            val body = skill?.let { runCatching { app.assets.open(it.assetPath).bufferedReader().use { r -> r.readText() } }.getOrNull() }.orEmpty()
            TextResult(body)
        }
    }

    private fun BothyRouteTable.installMcpRoutes() {
        on(SettingsRequests.MCP_SAVE) { draft ->
            val err = saveMcpServer(app, draft)
            refreshDomainSnapshot(app)
            SaveResult(err?.let(::text))
        }
        on(SettingsRequests.MCP_SET_ENABLED) { params ->
            setMcpServerEnabled(app, params.id, params.enabled)
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.MCP_DELETE) { params ->
            deleteMcpServer(app, params.id)
            refreshDomainSnapshot(app)
            Empty
        }
        on(McpRequests.STATUS) {
            val servers = loadMcpServers(app)
            McpStatusView(
                titles = servers.associate { it.id to it.label },
                secrets = servers.associate { it.id to McpSecrets.view(app, it.id) },
            )
        }
        on(McpRequests.TOOLS) { params -> previewMcpServerTools(app, params.id) }
    }

    private fun BothyRouteTable.installCapabilityRoutes() {
        on(CapabilityRequests.SET_BASIC_TOOL) { params ->
            setBothyBasicTool(app, params.name, params.enabled)
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.WORKSPACE_SELECT) { params ->
            runCatching { Uri.parse(params.uri) }.getOrNull()?.let { SafWorkspaceBridge.saveWorkspace(app, it) }
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.WORKSPACE_CLEAR) {
            SafWorkspaceBridge.clearWorkspace(app)
            refreshDomainSnapshot(app)
            Empty
        }
        on(SettingsRequests.WORKSPACE_UNAVAILABLE) { Empty }
        on(CapabilityRequests.SET_SUBAGENTS) { params ->
            saveSubagentSettings(app, cc.noharry.bothy.server.tools.SubagentSettings(params.allowDeviceControl, params.model, params.enabled, params.searchApi))
            refreshDomainSnapshot(app)
            Empty
        }
        on(CapabilityRequests.SET_SUBAGENT_KIND) { params ->
            saveSubagentKind(app, params.id, enabled = params.enabled)
            refreshDomainSnapshot(app)
            Empty
        }
        on(CapabilityRequests.SET_SUBAGENT_TOOLS) { params ->
            saveSubagentKind(app, params.id, tools = params.tools, maxLookups = params.maxLookups)
            refreshDomainSnapshot(app)
            Empty
        }
    }

    private fun BothyRouteTable.installServiceAndPluginRoutes() {
        on(ServiceRequests.LIST) { ServiceListResult(bothyServiceCatalog()) }
        on(ServiceRequests.BALANCE) { params ->
            val key = params.apiKey.ifBlank { withContext(Dispatchers.IO) { ProviderConfig.load(app).activeProfile.apiKey } }
            fetchDeepSeekBalance(key, app).fold(
                onSuccess = { ServiceBalanceResult(balance = it) },
                onFailure = { ServiceBalanceResult(failure = it.finding()) },
            )
        }
        on(ServiceRequests.CHECKED) { ServiceCheckView(checked = false) }
        on(ServiceRequests.CHECK) {
            val profile = withContext(Dispatchers.IO) { ProviderConfig.load(app).activeProfile }
            DeepSeekProbes.check(app, profile, profile.apiKey).view()
        }
        on(PluginRequests.LIST) {
            val ids = activePluginIds() + listOfNotNull(AndroidUsePlugin.pluginId.takeIf { loadAndroidUseEnabled(app) })
            PluginListResult(ids.distinct().map { id -> PluginView(id = id, enabled = true, running = true, required = id != "voice") })
        }
    }
}

internal suspend fun syncActiveProviderToAppServer(app: Context, variant: String?) {
    val active = withContext(Dispatchers.IO) { ProviderConfig.load(app).activeProfile }
    if (active.baseUrl.isNotBlank()) {
        runCatching {
            ServerLink.connectModel(
                ConfigConnectParams(
                    providerId = active.id,
                    baseUrl = active.baseUrl,
                    wire = active.wireProtocol,
                    model = active.model.takeIf { it.isNotBlank() },
                    apiKey = active.apiKey.takeIf { it.isNotBlank() },
                    setActive = true,
                ),
            )
        }
    } else if (active.model.isNotBlank()) {
        runCatching { ServerLink.setModel(ConfigSetModelParams(providerId = active.id, model = active.model, setActive = true)) }
    }
    if (variant != null) {
        val effort = variant.takeIf { it.isNotBlank() && it != "default" }
        runCatching {
            ServerLink.setConfigOption(ConfigSetOptionParams("reasoningEffort", JsonPrimitive(effort)))
        }
    }
}
