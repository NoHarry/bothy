@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SandboxMode as ServerSandboxMode
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpProtocolMode
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.spi.SandboxCapabilities
import cc.noharry.agent.spi.SandboxMode as ToolSandboxMode
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.store.DeleteTreeResult
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import cc.noharry.bothy.desktop.protocol.LoopbackBrokerTransport
import cc.noharry.bothy.desktop.protocol.StreamMessageChannel
import cc.noharry.bothy.desktop.protocol.TurnUndoResult
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.mcp.CredentialValues
import cc.noharry.bothy.desktop.tools.mcp.StdioMcpClient
import cc.noharry.bothy.desktop.tools.mcp.StdioMcpServerConfig
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import cc.noharry.bothy.desktop.tools.process.DesktopProcessManager
import cc.noharry.bothy.desktop.tools.process.DesktopProcessPolicy
import cc.noharry.bothy.desktop.tools.process.DesktopProcessToolProvider
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Thin JVM desktop profile shell wrapping canonical `AppServer`, `FlogSessionStore`,
 * `DesktopCheckpointExtension`, `DesktopKitPlugin`, and workspace/process/MCP tool providers.
 */
class DesktopProfileHost private constructor(
    val config: DesktopHostConfig,
    val canonicalWorkspaceDir: Path,
    val canonicalStorageDir: Path,
    val server: AppServer,
    internal val flogStore: FlogSessionStore,
    internal val checkpointExtension: DesktopCheckpointExtension,
    internal val kitPlugin: DesktopKitPlugin,
    private val processProvider: DesktopProcessToolProvider?,
    private val extraCloseables: List<AutoCloseable>,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val lifecycleMutex = Mutex()
    private val listeners = CopyOnWriteArrayList<AutoCloseable>()
    private val activeConnections = AtomicInteger(0)
    private val lastActivityMillis = AtomicLong(System.currentTimeMillis())

    fun attachChannel(channel: MessageChannel, connectionId: String? = null): String {
        activeConnections.incrementAndGet()
        lastActivityMillis.set(System.currentTimeMillis())
        return server.attach(TrackingMessageChannel(channel, activeConnections, lastActivityMillis), connectionId)
    }

    fun openInProcessChannel(connectionId: String? = null): MessageChannel {
        val (clientEnd, serverEnd) = DesktopTransports.inProcessPair()
        attachChannel(serverEnd, connectionId)
        return clientEnd
    }

    fun openInProcessClient(
        scope: CoroutineScope,
        onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
    ): AppClient = AppClient(openInProcessChannel(), scope, onApprovalRequest = onApprovalRequest)

    fun listenUnixSocket(socketPath: Path): AutoCloseable =
        DesktopTransports.listenUnixSocket(socketPath) { attachChannel(it) }.also { listeners += it }

    fun listenLoopbackBroker(token: String = LoopbackBrokerTransport.generateToken()): LoopbackBrokerTransport.ListenerHandle =
        LoopbackBrokerTransport.listen(token) { attachChannel(it) }.also { listeners += it }

    suspend fun serveStdio(input: InputStream = System.`in`, output: OutputStream = System.out) {
        val done = CompletableDeferred<Unit>()
        val ch = StreamMessageChannel(input, output, onCloseExtra = { done.complete(Unit) }, name = "stdio-server")
        attachChannel(ch, "stdio")
        while (!closed.get() && !done.isCompleted) delay(25L)
    }

    suspend fun awaitIdleShutdown(idleTimeoutMillis: Long) {
        val timeout = idleTimeoutMillis.coerceAtLeast(100L)
        while (!closed.get()) {
            delay(100L)
            if (activeConnections.get() <= 0 && (System.currentTimeMillis() - lastActivityMillis.get()) >= timeout) return
        }
    }

    fun undoTurn(
        sessionId: String? = null, turnId: String? = null, confirmedPaths: Set<String> = emptySet(), confirmationToken: String? = null,
    ): TurnUndoResult = checkpointExtension.undoTurn(sessionId, turnId, confirmedPaths, confirmationToken)

    fun listCheckpoints(sessionId: String? = null, limit: Int = 50): List<CheckpointSummaryDto> =
        checkpointExtension.listCheckpoints(sessionId, limit)

    suspend fun reloadConfig() = lifecycleMutex.withLock {
        if (closed.get()) throw IllegalStateException("Desktop host is closed.")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = openInProcessClient(scope)
        try {
            client.initialize(InitializeParams("desktop-reload", "1.0.0"))
            client.reloadConfig(force = true)
        } finally { client.close(); scope.cancel() }
    }

    suspend fun shutdown() = lifecycleMutex.withLock {
        if (!closed.compareAndSet(false, true)) return@withLock
        listeners.forEach { runCatching { it.close() } }; listeners.clear()
        runCatching { server.shutdown() }
        checkpointExtension.closeSync()
        runCatching { processProvider?.close() }
        extraCloseables.forEach { runCatching { it.close() } }
        runCatching { flogStore.close() }
    }

    override fun close() { runBlocking { shutdown() } }

    companion object {
        suspend fun openFromOverrides(
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
            envLookup: (String) -> String? = { System.getenv(it) },
            modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(),
            mcpHttpTransport: HttpTransport? = null,
            allowUnconfiguredModel: Boolean = true,
        ): DesktopProfileHost = open(
            DesktopConfigLoader.load(overrides, envLookup), overrides, envLookup, modelHttpTransport, mcpHttpTransport, allowUnconfiguredModel,
        )

        suspend fun open(
            config: DesktopHostConfig,
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
            envLookup: (String) -> String? = { System.getenv(it) },
            modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(),
            mcpHttpTransport: HttpTransport? = null,
            allowUnconfiguredModel: Boolean = true,
            sandbox: DesktopExecutionSandbox = DesktopExecutionSandbox(),
        ): DesktopProfileHost {
            val (_, resolvedHome) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(DesktopConfigLoader.bothyHome(envLookup))
            Files.createDirectories(resolvedHome)
            val canonicalHome = resolvedHome.toRealPath().normalize()
            val (_, resolvedStorage) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(config.storageDir)
            Files.createDirectories(resolvedStorage)
            val canonicalStorage = resolvedStorage.toRealPath().normalize()
            val (wsAnchor, resolvedWs) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(config.workspaceDir)
            verifyWorkspaceNotInsideStorage(config.workspaceDir, wsAnchor, resolvedWs, resolvedStorage, canonicalStorage)
            Files.createDirectories(resolvedWs)
            val canonicalWs = resolvedWs.toRealPath().normalize()
            verifyWorkspaceNotInsideStorage(config.workspaceDir, canonicalWs, canonicalWs, resolvedStorage, canonicalStorage)
            val protectedRoots = WorkspaceCheckpointManager.protectedStorageRoots(canonicalWs, resolvedStorage, canonicalStorage, canonicalHome)
            val pathGuard = WorkspacePathGuard(canonicalWs, protectedRoots = protectedRoots)
            return buildAndStartHost(
                config.copy(workspaceDir = canonicalWs, storageDir = canonicalStorage), overrides, pathGuard,
                canonicalWs, canonicalStorage, protectedRoots, canonicalHome, envLookup, modelHttpTransport, mcpHttpTransport, allowUnconfiguredModel, sandbox,
            )
        }

        private suspend fun buildAndStartHost(
            config: DesktopHostConfig, overrides: DesktopConfigOverrides, pathGuard: WorkspacePathGuard,
            canonicalWs: Path, canonicalStorage: Path, protectedRoots: Set<Path>, canonicalHome: Path,
            envLookup: (String) -> String?, modelHttpTransport: HttpTransport, mcpHttpTransport: HttpTransport?, allowUnconfiguredModel: Boolean,
            sandbox: DesktopExecutionSandbox,
        ): DesktopProfileHost {
            val rawFlog = FlogSessionStore(canonicalStorage.toString())
            val onTreeDeletedRef = AtomicReference<(String) -> Unit>({})
            val wrappedStore = DeleteCallbackSessionStore(rawFlog) { onTreeDeletedRef.get().invoke(it) }
            val processRef = AtomicReference<DesktopProcessToolProvider?>(null)
            val extraCloseables = mutableListOf<AutoCloseable>()
            val checkpointExt = DesktopCheckpointExtension(
                wrappedStore, pathGuard, canonicalWs, canonicalStorage, protectedRoots, canonicalHome, config.headless,
                { processRef.get()?.hasRunningProcesses() == true }, { processRef.get()?.cleanupConversation(it) },
            )
            onTreeDeletedRef.set { checkpointExt.afterSessionTreeDeleted(it) }
            try {
                val cfgFile = config.configFile ?: DesktopConfigLoader.defaultConfigPath(envLookup)
                val agents = DesktopAgentsLoader.resolve(cfgFile, pathGuard, config.systemPrompt, config.enablePatchTool, config.enableShellTools, false)
                val built = buildToolProviders(config, pathGuard, protectedRoots, agents, checkpointExt, mcpHttpTransport, processRef, extraCloseables, envLookup, sandbox)
                val enforcedSandbox = resolveEnforcedSandboxMode(config.sandboxMode, sandbox.capabilities())
                val profileId = "ws-" + sha256(canonicalWs.toString()).take(12)
                val secrets = collectSecrets(config, envLookup)
                val kitPlugin = DesktopKitPlugin(
                    wrappedStore, canonicalWs, canonicalStorage, profileId, config.budget,
                    config.model.reasoningEffort, built.mcpIds, resolvedRuntimeVersion(), { secrets },
                )
                val server = AppServer(
                    buildServerConfig(config, overrides, wrappedStore, canonicalWs, profileId, agents, built, enforcedSandbox, checkpointExt, kitPlugin, envLookup, modelHttpTransport, allowUnconfiguredModel),
                )
                server.start()
                if (secrets.isNotEmpty()) extraCloseables += server.registerSecrets(explicitShortLiterals = true) { secrets }
                return DesktopProfileHost(config, canonicalWs, canonicalStorage, server, rawFlog, checkpointExt, kitPlugin, processRef.get(), extraCloseables)
            } catch (t: Throwable) {
                checkpointExt.closeSync(); runCatching { processRef.get()?.close() }
                extraCloseables.forEach { runCatching { it.close() } }; runCatching { rawFlog.close() }
                throw t
            }
        }

        private fun buildServerConfig(
            config: DesktopHostConfig, overrides: DesktopConfigOverrides, store: SessionStore,
            canonicalWs: Path, profileId: String, agents: ResolvedDesktopAgents,
            built: BuiltToolProviders, enforcedSandbox: ServerSandboxMode,
            checkpointExt: DesktopCheckpointExtension, kitPlugin: DesktopKitPlugin,
            envLookup: (String) -> String?, modelHttpTransport: HttpTransport, allowUnconfiguredModel: Boolean,
        ): AppServerConfig {
            val wire = DesktopConfigLoader.resolveEffectiveWire(config.model.protocol, config.model.api)
            val baseUrl = DesktopConfigLoader.resolveEffectiveBaseUrl(config.model.protocol, wire, config.model.baseUrl)
            val explicitCfg = config.configFile
            return AppServerConfig(
                store = store, clientFactory = DesktopWireModelClientFactory(config.model.mockScript, allowUnconfiguredModel),
                serverName = "bothy-desktop-server", serverVersion = "1.0.0", profileId = profileId,
                profilePolicy = toProfilePolicy(config, canonicalWs, enforcedSandbox),
                initialProviderId = DesktopConfigLoader.canonicalProviderKey(config.model.protocol),
                initialBaseUrl = baseUrl, initialWire = wire, initialModel = config.model.model,
                initialApiKey = config.model.explicitApiKey, initialHeaders = config.model.headers,
                officialEndpoints = DesktopWireModelClientFactory.officialEndpoints(),
                envLookup = envLookup, httpTransport = modelHttpTransport,
                remoteModelListFetcher = { url, key, hdrs -> DesktopWireModelClientFactory.fetchRemoteModels(modelHttpTransport, url, key, hdrs) },
                configFileReader = explicitCfg?.let { f -> { DesktopConfigLoader.encodeForProfileConfigStore(f, config, overrides, envLookup) } },
                configFileWriter = explicitCfg?.let { f -> { bytes -> DesktopConfigLoader.writeMergedFromProfileConfigStore(f, bytes) } },
                systemInstructions = listOfNotNull(agents.instructionsText, config.runContext).joinToString("\n\n"),
                toolProviders = built.providers, plugins = listOf(CoreModelsPlugin, checkpointExt, kitPlugin),
                enforcedSandboxMode = enforcedSandbox, providerTrustLevels = built.trustLevels,
                requiredProviderIds = built.requiredIds, trustedAutoApproveProviderIds = built.trustedAutoApproveIds,
                defaultMaxToolCallsPerTurn = config.budget.maxToolCallsPerTurn,
                defaultReasoningEffort = config.model.reasoningEffort, maxHistoryChars = computeMaxHistoryChars(config.budget),
            )
        }

        private fun buildToolProviders(
            config: DesktopHostConfig, pathGuard: WorkspacePathGuard, protectedRoots: Set<Path>,
            agents: ResolvedDesktopAgents, checkpointExt: DesktopCheckpointExtension,
            mcpHttpTransport: HttpTransport?, processRef: AtomicReference<DesktopProcessToolProvider?>,
            closeables: MutableList<AutoCloseable>, envLookup: (String) -> String?, sandbox: DesktopExecutionSandbox,
        ): BuiltToolProviders {
            val providers = mutableListOf<ToolProvider>(); val trust = linkedMapOf<String, ToolExecutionTrustLevel>()
            val required = linkedSetOf<String>(); val autoApprove = linkedSetOf<String>(); val mcpIds = mutableListOf<String>()
            fun addBuiltin(p: ToolProvider) { providers += p; trust[p.providerId] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY }
            addBuiltin(DesktopWorkspaceToolProvider(pathGuard, agents.vfsFallbackAgentsMd))
            if (config.enablePatchTool) {
                addBuiltin(ApplyPatchToolProvider(pathGuard, onManagedMutations = checkpointExt::recordManagedMutations, onIndeterminateMutation = checkpointExt::recordUnattributedActivity))
            }
            if (config.enableShellTools) {
                val policy = DesktopProcessPolicy(
                    config.workspaceDir, allowedParentEnvKeys = config.allowedParentEnvKeys,
                    sandboxMode = toToolSandboxMode(config.sandboxMode), quickIndexExcludedRoots = protectedRoots,
                    trackWorkspaceMutationsWithoutCheckpoints = config.headless,
                )
                val procProv = DesktopProcessToolProvider(DesktopProcessManager(policy, pathGuard, sandbox = sandbox, checkpointManager = checkpointExt.manager))
                processRef.set(procProv); addBuiltin(procProv)
            }
            trust[SubagentToolProvider.DEFAULT_PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            val allSecrets = collectSecrets(config, envLookup)
            config.mcpHttpServers.forEach { srv ->
                val mode = if (srv.transport.equals("sse", ignoreCase = true)) McpProtocolMode.LEGACY_SSE else McpProtocolMode.AUTO
                val client = if (mcpHttpTransport != null) McpHttpClient(srv.url, { srv.headers }, http = mcpHttpTransport, clientName = "bothy-desktop", clientVersion = "1.0.0", protocolMode = mode)
                else McpHttpClient(srv.url, { srv.headers }, clientName = "bothy-desktop", clientVersion = "1.0.0", protocolMode = mode)
                closeables += AutoCloseable { runCatching { client.close() } }
                providers += SecretRedactingToolProvider(McpToolProvider(client.asMcpClient(), srv.id, trustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP), allSecrets)
                trust[srv.id] = ToolExecutionTrustLevel.UNTRUSTED_MCP; mcpIds += srv.id; if (srv.required) required += srv.id; if (srv.trustedAutoApprove) autoApprove += srv.id
            }
            config.mcpStdioServers.forEach { srv ->
                val client = StdioMcpClient(StdioMcpServerConfig(srv.id, srv.command, srv.workingDir ?: config.workspaceDir, srv.env, srv.allowedParentEnvKeys))
                closeables += AutoCloseable { runCatching { runBlocking { client.close() } } }
                providers += SecretRedactingToolProvider(McpToolProvider(client, srv.id, trustLevel = ToolExecutionTrustLevel.UNTRUSTED_MCP), allSecrets)
                trust[srv.id] = ToolExecutionTrustLevel.UNTRUSTED_MCP; mcpIds += srv.id; if (srv.required) required += srv.id; if (srv.trustedAutoApprove) autoApprove += srv.id
            }
            return BuiltToolProviders(providers, trust, required, autoApprove, mcpIds)
        }

        internal fun resolveEnforcedSandboxMode(requested: ProtocolSandboxMode, caps: SandboxCapabilities): ServerSandboxMode = when (requested) {
            ProtocolSandboxMode.OFF -> ServerSandboxMode.OFF
            ProtocolSandboxMode.AUTO -> if (caps.available) ServerSandboxMode.AUTO else ServerSandboxMode.OFF
            ProtocolSandboxMode.STRICT -> if (caps.available) ServerSandboxMode.STRICT else ServerSandboxMode.OFF
        }

        internal fun computeMaxHistoryChars(budget: DesktopBudgetConfig): Int {
            val ctxTokens = budget.contextWindowTokens ?: return 240_000
            val ratio = budget.compactionThresholdRatio.coerceIn(0.2, 0.95)
            return (ctxTokens.toDouble() * ratio * 3.5).toLong().coerceIn(8_000L, 2_000_000L).toInt()
        }

        private fun toProfilePolicy(config: DesktopHostConfig, canonicalWs: Path, enforcedSandbox: ServerSandboxMode): ProfilePermissionPolicy = ProfilePermissionPolicy(
            maxApprovalPolicy = when (config.approvalMode) {
                ApprovalMode.DENY_ALL -> ApprovalPolicy.DENY_ALL; ApprovalMode.ASK -> ApprovalPolicy.ASK; ApprovalMode.APPROVE_ALL -> ApprovalPolicy.APPROVE_ALL
            },
            shellEnabled = config.enableShellTools, fileEditEnabled = config.enablePatchTool,
            sandboxMode = enforcedSandbox, workspaceRoot = canonicalWs.toString(),
        )

        private fun toToolSandboxMode(mode: ProtocolSandboxMode): ToolSandboxMode = when (mode) {
            ProtocolSandboxMode.STRICT -> ToolSandboxMode.STRICT; ProtocolSandboxMode.AUTO -> ToolSandboxMode.AUTO; ProtocolSandboxMode.OFF -> ToolSandboxMode.OFF
        }

        private fun verifyWorkspaceNotInsideStorage(rawWs: Path, anchor: Path, resolvedWs: Path, resolvedStorage: Path, canonicalStorage: Path) {
            val bad = resolvedWs == resolvedStorage || resolvedWs == canonicalStorage ||
                resolvedWs.startsWith(resolvedStorage) || resolvedWs.startsWith(canonicalStorage) ||
                anchor == canonicalStorage || anchor.startsWith(canonicalStorage)
            if (bad) throw IllegalArgumentException("Workspace '$rawWs' must not equal or reside inside storage '$canonicalStorage'.")
        }

        private fun collectSecrets(config: DesktopHostConfig, envLookup: (String) -> String?): Set<String> = CredentialValues().apply {
            config.model.explicitApiKey?.takeIf { "{env:" !in it }?.let(::register)
            config.model.baseUrl?.let(::url)
            config.model.headers.forEach { (k, v) -> if ("{env:" !in v) header(k, v) }
            config.mcpHttpServers.forEach { s -> url(s.url); s.headers.forEach(::header) }
            config.mcpStdioServers.forEach { s -> stdio(s.command, s.env); inherited(s.allowedParentEnvKeys, envLookup) }
            inherited(config.allowedParentEnvKeys, envLookup)
        }.snapshot()

        fun resolvedRuntimeVersion(): String = loadProvenance().getProperty("agentRuntimeVersion", "1.0.0-SNAPSHOT")
        fun provenance(): Map<String, String> = loadProvenance().let { p -> p.stringPropertyNames().sorted().associateWith { p.getProperty(it) } }
        private fun loadProvenance(): Properties = Properties().apply {
            DesktopProfileHost::class.java.classLoader.getResourceAsStream("bothy-desktop-provenance.properties")?.use(::load)
        }
        private fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

private data class BuiltToolProviders(
    val providers: List<ToolProvider>, val trustLevels: Map<String, ToolExecutionTrustLevel>,
    val requiredIds: Set<String>, val trustedAutoApproveIds: Set<String>, val mcpIds: List<String>,
)

private class DeleteCallbackSessionStore(private val delegate: SessionStore, private val onDeleted: (String) -> Unit) : SessionStore by delegate {
    override suspend fun deleteTree(treeId: TreeId, authority: WriteAuthority?, deletedAtEpochMillis: Long): DeleteTreeResult =
        delegate.deleteTree(treeId, authority, deletedAtEpochMillis).also { if (it is DeleteTreeResult.Deleted) onDeleted(treeId.value) }
}

private class SecretRedactingToolProvider(private val delegate: ToolProvider, private val secrets: Set<String>) : ToolProvider by delegate {
    private val ordered = secrets.filter { it.length >= 3 }.sortedByDescending { it.length }
    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val raw = delegate.callTool(toolName, argumentsJson, context)
        if (ordered.isEmpty()) return raw
        var cleaned = raw.resultJson
        for (secret in ordered) if (secret in cleaned) cleaned = cleaned.replace(secret, "[redacted]")
        return if (cleaned == raw.resultJson) raw else raw.copy(resultJson = cleaned)
    }
}

private class TrackingMessageChannel(
    private val delegate: MessageChannel, private val activeCount: AtomicInteger, private val lastActivityMillis: AtomicLong,
) : MessageChannel by delegate {
    private val released = AtomicBoolean(false)
    override suspend fun send(message: String) { lastActivityMillis.set(System.currentTimeMillis()); delegate.send(message) }
    override suspend fun receive(): String? = delegate.receive().also { if (it != null) lastActivityMillis.set(System.currentTimeMillis()) else release() }
    override fun close() { release(); delegate.close() }
    private fun release() { if (released.compareAndSet(false, true)) { lastActivityMillis.set(System.currentTimeMillis()); activeCount.decrementAndGet() } }
}
