@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.server

import android.app.Application
import android.content.Context
import android.util.Log
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.androiduse.appserver.AndroidUsePlugin
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.a2a.A2aPlugin
import cc.noharry.agent.appserver.a2ui.CardsPlugin
import cc.noharry.agent.appserver.android.DebugLocalSocketServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SandboxMode
import cc.noharry.agent.appserver.image.ImagesPlugin
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.plans.PlansPlugin
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.device.appserver.DeviceToolsPlugin
import cc.noharry.agent.kit.compaction.TieredCompactionStrategy
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.bothy.protocol.ON_DEVICE_PROFILE_ID
import cc.noharry.bothy.server.BuildConfig
import cc.noharry.bothy.server.a2a.BothyA2a
import cc.noharry.bothy.server.cards.BothyCards
import cc.noharry.bothy.server.model.BothyFixtureModel
import cc.noharry.bothy.server.model.BothyHttpSupport
import cc.noharry.bothy.server.model.BothyModels
import cc.noharry.bothy.server.model.ProviderConfig
import cc.noharry.bothy.server.model.buildConfigValues
import cc.noharry.bothy.server.mcp.BothyMcpPlugin
import cc.noharry.bothy.server.tools.PAGES_RULE
import cc.noharry.bothy.server.tools.BothyWorkspacePlugin
import cc.noharry.bothy.server.tools.bothyTools
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Bothy's KMP 1.0 server: wraps canonical [AndroidAppServerHost] (`.flog` storage + Protocol v3) with Bothy's
 * features (voice, on-device LLM, checks, Playground, onboarding, connectors) and all 7 first-party plugins.
 */
object BothyServer {
    private const val TAG = "BothyServer"
    private const val PROFILE_DIR = "bothy-agent-profile"
    private const val DEBUG_SOCKET_NAME = "bothy"

    private val lock = Any()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "server background task failed: ${error.javaClass.simpleName}")
        },
    )

    @Volatile
    private var host: AndroidAppServerHost? = null

    @Volatile
    private var debugSocket: DebugLocalSocketServer? = null

    fun install(app: Application) {
        StoredNames.migrate(app)
        ensureHost(app)
    }

    /** Opens a Protocol v3 [MessageChannel] multiplexed with Bothy domain broadcasts and overlay reverse RPCs. */
    fun connect(context: Context): MessageChannel {
        val active = ensureHost(context.applicationContext ?: context)
        val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = 256)
        active.attach(serverEnd)
        return BothyConnectionHub.wrap(serverEnd = serverEnd, clientEnd = clientEnd)
    }

    /** Starts the server without a front end (wake word listens, plans run). */
    fun wakeUp(context: Context) {
        ensureHost(context.applicationContext ?: context)
    }

    internal fun activeHostOrNull(): AndroidAppServerHost? = host

    internal fun installForTests(
        app: Application,
        ignoredPlugins: Set<String> = emptySet(),
        extraPlugins: List<AppServerPlugin> = emptyList(),
        modelClientFactory: WireModelClientFactory? = null,
    ): AndroidAppServerHost = synchronized(lock) {
        resetForTests()
        startHostLocked(
            context = app,
            ignoredOverride = ignoredPlugins,
            extraPlugins = extraPlugins,
            factoryOverride = modelClientFactory,
            enableDebugSocket = false,
        ).also { host = it }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            debugSocket?.close()
            debugSocket = null
            ServerLink.detachClient()
            BothyDomainHub.reset()
            BothyConnectionHub.reset()
            host?.let { active -> runBlocking { runCatching { active.shutdown() } } }
            host = null
        }
    }

    private fun ensureHost(context: Context): AndroidAppServerHost {
        host?.let { return it }
        return synchronized(lock) {
            host?.let { return it }
            startHostLocked(context).also { host = it }
        }
    }

    private fun startHostLocked(
        context: Context,
        ignoredOverride: Set<String>? = null,
        extraPlugins: List<AppServerPlugin> = emptyList(),
        factoryOverride: WireModelClientFactory? = null,
        enableDebugSocket: Boolean = BuildConfig.DEBUG,
    ): AndroidAppServerHost {
        val app = context.applicationContext ?: context
        AndroidUsePlugin.bindContext(app)
        DeviceToolsPlugin.bindContext(app)
        val ignored = ignoredOverride ?: defaultIgnoredPlugins()
        val plugins = buildPlugins(app, ignored, extraPlugins)
        val activeCfg = ProviderConfig.load(app)
        val installed = AndroidAppServerHost.install(
            context = app,
            clientFactory = factoryOverride ?: bothyClientFactory(app),
            profileName = PROFILE_DIR,
            serverName = "bothy",
            profilePolicy = buildProfilePolicy(),
            toolProviders = bothyTools(app),
            plugins = plugins,
            ignoredPlugins = ignored,
            discoverManifestPlugins = false,
            startOnBoot = true,
        ) { base -> buildServerConfig(base, app, activeCfg) }
        runBlocking {
            installed.server.registerSecrets { cc.noharry.bothy.server.voice.VoiceCredentials.secrets(app) }
            installed.start()
        }
        val internalChannel = connectTo(installed)
        ServerLink.attachClient(AppClient(internalChannel, scope))
        if (enableDebugSocket) startDebugSocket(installed)
        return installed
    }

    private fun buildProfilePolicy(): ProfilePermissionPolicy = ProfilePermissionPolicy(
        maxApprovalPolicy = ApprovalPolicy.APPROVE_ALL,
        shellEnabled = false,
        fileEditEnabled = true,
        sandboxMode = SandboxMode.OFF,
        trustedPluginPublishers = BuildConfig.TRUSTED_PLUGIN_PUBLISHERS.split(',').map(String::trim).filter(String::isNotEmpty).toSet(),
        allowUnsignedPackages = BuildConfig.DEBUG,
    )

    private fun buildServerConfig(
        base: AppServerConfig,
        app: Context,
        activeCfg: ProviderConfig,
    ): AppServerConfig = AppServerConfig(
        store = base.store,
        clientFactory = base.clientFactory,
        serverName = base.serverName,
        serverVersion = BuildConfig.VERSION_NAME,
        profileId = base.profileId,
        profilePolicy = base.profilePolicy,
        initialApprovalMode = ApprovalMode.APPROVE_ALL,
        initialProviderId = activeCfg.activeProfile.id,
        initialWire = activeCfg.activeProfile.wireProtocol,
        initialBaseUrl = activeCfg.activeProfile.baseUrl,
        initialModel = activeCfg.activeProfile.model,
        initialApiKey = activeCfg.activeProfile.apiKey,
        officialEndpoints = base.officialEndpoints,
        httpTransport = BothyHttpSupport.httpTransport(app),
        systemInstructions = BothyPersona.identity,
        toolProviders = base.toolProviders,
        compactionStrategy = base.compactionStrategy ?: TieredCompactionStrategy(),
        maxHistoryChars = base.maxHistoryChars,
        plugins = base.plugins,
    )

    private fun connectTo(installed: AndroidAppServerHost): MessageChannel {
        val (clientEnd, serverEnd) = BoundedMessageChannel.pair(capacity = 256)
        installed.attach(serverEnd)
        return BothyConnectionHub.wrap(serverEnd = serverEnd, clientEnd = clientEnd)
    }

    private fun startDebugSocket(installed: AndroidAppServerHost) {
        debugSocket = runCatching {
            DebugLocalSocketServer(
                server = installed.server,
                socketName = DEBUG_SOCKET_NAME,
            ).also { it.start() }
        }.onFailure { err ->
            Log.w(TAG, "debug local socket skipped: ${err.javaClass.simpleName}")
        }.getOrNull()
    }

    private fun buildPlugins(
        app: Context,
        ignored: Set<String>,
        extraPlugins: List<AppServerPlugin> = emptyList(),
    ): List<AppServerPlugin> {
        val overrides = extraPlugins.associateBy { it.pluginId }
        val activeIds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val list = mutableListOf<AppServerPlugin>(
            CoreModelsPlugin,
            BothyWorkspacePlugin(app),
            BothyMcpPlugin(app),
            AndroidUsePlugin,
            DeviceToolsPlugin,
            CardsPlugin(app, hooks = { BothyCards(it) }),
            A2aPlugin(app, host = BothyA2a),
            PagesPlugin(app, whenToDraw = listOf(PAGES_RULE), hasCards = { true }),
            PlansPlugin(app),
            MemoryPlugin(app, page = BOTHY_MEMORY_PAGE),
            ImagesPlugin(app, shownOn = BOTHY_PICTURES_SHOWN_ON, embeddedValues = ::buildConfigValues),
            BothyCoreFeature(app),
            PlaygroundFeature(app),
            OnDeviceFeature(app),
            ChecksFeature(app),
            BothySettingsFeature(app),
        )
        list.forEach { activeIds += it.pluginId }
        if ("voice" !in ignored) {
            val voice = overrides["voice"] ?: VoiceFeature(app)
            list += OptionalVoicePluginGuard(voice) { running ->
                if (running) activeIds += "voice" else activeIds.remove("voice")
            }
        }
        extraPlugins.filterNot { it.pluginId == "voice" }.forEach { p ->
            list += p
            activeIds += p.pluginId
        }
        list += BothyHostCatalogPlugin(app) { activeIds.toList() }
        return list
    }

    private class OptionalVoicePluginGuard(
        private val delegate: AppServerPlugin,
        private val onState: (Boolean) -> Unit,
    ) : AppServerPlugin {
        override val pluginId: String = delegate.pluginId

        override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
            try {
                delegate.register(registrar, runtimeBridge)
                onState(true)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "optional plugin '$pluginId' disabled after startup failure: ${error.javaClass.simpleName}")
                cc.noharry.bothy.server.voice.BothyVoice.stop()
                onState(false)
            }
        }

        override suspend fun onShutdown() {
            onState(false)
            runCatching { delegate.onShutdown() }
        }
    }

    private fun bothyClientFactory(app: Context): WireModelClientFactory {
        val base = CoreModelsPlugin.clientFactory()
        val transport = BothyHttpSupport.httpTransport(app)
        return WireModelClientFactory { cfg ->
            val onDeviceProfile = ProviderConfig.load(app).profiles.firstOrNull { it.id == ON_DEVICE_PROFILE_ID }
            when {
                BothyDomainHub.domain.value.simulated -> BothyFixtureModel()
                cfg.providerWireName == ON_DEVICE_PROFILE_ID ||
                    (onDeviceProfile != null && cfg.baseUrl == onDeviceProfile.baseUrl && cfg.baseUrl.isNotBlank()) ->
                    BothyModels.client(onDeviceProfile ?: error("On-device profile missing"), stream = cfg.stream)
                else -> base.create(cfg.copy(transport = cfg.transport ?: transport))
            }
        }
    }

    private fun defaultIgnoredPlugins(): Set<String> =
        if (java.lang.Boolean.getBoolean("bothy.disableVoice")) setOf("voice") else emptySet()
}

internal const val BOTHY_SCENE = "debug-console"
internal const val BOTHY_PICTURES_SHOWN_ON = "屏幕的悬浮窗上"
internal const val BOTHY_MEMORY_PAGE = "设置 → 记忆"

/** 小博 persona identity injected into the runtime system prompt. */
internal data class BothyPersonaSpec(val name: String, val identity: String, val language: String)

internal val BothyPersona = BothyPersonaSpec(
    name = "小博",
    identity = "You are 小博 (Xiaobo), the assistant of the Bothy sample app, running in its debug console. Answer in concise " +
        "Chinese. Help with the user's tasks through tools; do not present yourself as a generic cloud chatbot or model " +
        "provider. If asked why you are called 小博, say naturally you don't know (e.g. 这个我还真不清楚); do not invent a " +
        "reason or mention missing data. Do not expose API keys or secrets.",
    language = "zh-CN",
)
