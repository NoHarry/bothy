@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.*
import cc.noharry.agent.appserver.core.SandboxMode as ServerSandboxMode
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.appserver.multiagent.MultiAgentPlugin
import cc.noharry.agent.appserver.multiagent.MultiAgentPluginConfig
import cc.noharry.agent.appserver.plugin.PluginCapability
import cc.noharry.agent.appserver.plugin.PluginGrant
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.kit.board.BoardMemberState
import cc.noharry.agent.kit.subagent.AgentHostProfileCeiling
import cc.noharry.agent.kit.subagent.AgentPreset
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.kit.swarm.SwarmToolProvider
import cc.noharry.agent.mcp.*
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionLifecycle
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.SandboxMode as ToolSandboxMode
import cc.noharry.agent.store.*
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.*
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.mcp.*
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import cc.noharry.bothy.desktop.tools.workspace.*
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.*
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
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
    internal val worktreeManager: DesktopWorktreeManager,
    internal val multiAgentPlugin: MultiAgentPlugin,
    private val primaryResources: WorkspaceResources,
    private val extraCloseables: List<AutoCloseable>,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val lifecycleMutex = Mutex()
    private val listeners = CopyOnWriteArrayList<AutoCloseable>()
    private val activeConnections = AtomicInteger(0)
    private val lastActivityMillis = AtomicLong(System.currentTimeMillis())
    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun attachChannel(channel: MessageChannel, connectionId: String? = null, onDisconnected: () -> Unit = {}): String {
        activeConnections.incrementAndGet()
        lastActivityMillis.set(System.currentTimeMillis())
        return server.attach(TrackingMessageChannel(channel, activeConnections, lastActivityMillis, connectionScope, onDisconnected), connectionId)
    }

    fun openInProcessChannel(connectionId: String? = null): MessageChannel =
        DesktopTransports.inProcessPair().let { (c, s) -> attachChannel(s, connectionId); c }

    fun openInProcessClient(
        scope: CoroutineScope, onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
    ): AppClient = AppClient(openInProcessChannel(), scope, onApprovalRequest = onApprovalRequest)

    fun listenUnixSocket(socketPath: Path): AutoCloseable = DesktopTransports.listenUnixSocket(socketPath) { attachChannel(it) }.also { listeners += it }
    fun listenLoopbackBroker(token: String = LoopbackBrokerTransport.generateToken()): LoopbackBrokerTransport.ListenerHandle =
        LoopbackBrokerTransport.listen(token) { attachChannel(it) }.also { listeners += it }

    suspend fun serveStdio(input: InputStream = System.`in`, output: OutputStream = System.out) {
        val done = CompletableDeferred<Unit>()
        val ch = StreamMessageChannel(input, output, onCloseExtra = { done.complete(Unit) }, name = "stdio-server")
        attachChannel(ch, "stdio") { done.complete(Unit) }
        while (!closed.get() && !done.isCompleted) delay(25L)
    }

    suspend fun awaitIdleShutdown(idleTimeoutMillis: Long) {
        val timeout = idleTimeoutMillis.coerceAtLeast(100L)
        while (!closed.get()) {
            delay(100L)
            if (activeConnections.get() <= 0 && (System.currentTimeMillis() - lastActivityMillis.get()) >= timeout) return
        }
    }

    fun undoTurn(sessionId: String? = null, turnId: String? = null, confirmedPaths: Set<String> = emptySet(), confirmationToken: String? = null): TurnUndoResult =
        checkpointExtension.undoTurn(sessionId, turnId, confirmedPaths, confirmationToken)

    fun listCheckpoints(sessionId: String? = null, limit: Int = 50): List<CheckpointSummaryDto> = checkpointExtension.listCheckpoints(sessionId, limit)

    suspend fun reloadConfig() = lifecycleMutex.withLock {
        if (closed.get()) throw IllegalStateException("Desktop host is closed.")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val client = openInProcessClient(scope)
        try { client.initialize(InitializeParams("desktop-reload", "1.0.0")); client.reloadConfig(force = true) } finally { client.close(); scope.cancel() }
    }

    suspend fun shutdown() = lifecycleMutex.withLock {
        if (!closed.compareAndSet(false, true)) return@withLock
        listeners.forEach { runCatching { it.close() } }; listeners.clear()
        connectionScope.cancel()
        runCatching { server.shutdown() }
        checkpointExtension.closeSync()
        runCatching { worktreeManager.close() }
        runCatching { primaryResources.close() }
        extraCloseables.forEach { runCatching { it.close() } }
        runCatching { flogStore.close() }
    }

    override fun close() { runBlocking(Dispatchers.IO) { shutdown() } }

    companion object {
        suspend fun openFromOverrides(
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(), envLookup: (String) -> String? = { System.getenv(it) },
            modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(), mcpHttpTransport: HttpTransport? = null, allowUnconfiguredModel: Boolean = true,
        ): DesktopProfileHost = open(DesktopConfigLoader.load(overrides, envLookup), overrides, envLookup, modelHttpTransport, mcpHttpTransport, allowUnconfiguredModel)

        suspend fun open(
            config: DesktopHostConfig, overrides: DesktopConfigOverrides = DesktopConfigOverrides(), envLookup: (String) -> String? = { System.getenv(it) },
            modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(), mcpHttpTransport: HttpTransport? = null,
            allowUnconfiguredModel: Boolean = true, sandbox: DesktopExecutionSandbox = DesktopExecutionSandbox(),
        ): DesktopProfileHost {
            val (_, resolvedHome) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(DesktopConfigLoader.bothyHome(envLookup))
            Files.createDirectories(resolvedHome); val canonicalHome = resolvedHome.toRealPath().normalize()
            val effectiveUserHome = resolveEffectiveUserHome(canonicalHome, envLookup)
            val (_, resolvedStorage) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(config.storageDir)
            Files.createDirectories(resolvedStorage); val canonicalStorage = resolvedStorage.toRealPath().normalize()
            val (wsAnchor, resolvedWs) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(config.workspaceDir)
            verifyWorkspaceNotInsideStorage(config.workspaceDir, wsAnchor, resolvedWs, resolvedStorage, canonicalStorage)
            Files.createDirectories(resolvedWs); val canonicalWs = resolvedWs.toRealPath().normalize()
            verifyWorkspaceNotInsideStorage(config.workspaceDir, canonicalWs, canonicalWs, resolvedStorage, canonicalStorage)
            val protectedRoots = WorkspaceCheckpointManager.protectedStorageRoots(canonicalWs, resolvedStorage, canonicalStorage, canonicalHome)
            val pathGuard = WorkspacePathGuard(canonicalWs, protectedRoots = protectedRoots)
            return buildAndStartHost(
                config.copy(workspaceDir = canonicalWs, storageDir = canonicalStorage), overrides, pathGuard, canonicalWs, canonicalStorage,
                protectedRoots, canonicalHome, effectiveUserHome, envLookup, modelHttpTransport, mcpHttpTransport, allowUnconfiguredModel, sandbox,
            )
        }

        private fun resolveEffectiveUserHome(canonicalHome: Path, envLookup: (String) -> String?): Path =
            if (envLookup("HOME").isNullOrBlank() && !envLookup("BOTHY_HOME").isNullOrBlank()) {
                canonicalHome.parent ?: canonicalHome
            } else {
                DesktopConfigLoader.userHome(envLookup)
            }

        private suspend fun buildAndStartHost(
            config: DesktopHostConfig, overrides: DesktopConfigOverrides, pathGuard: WorkspacePathGuard,
            canonicalWs: Path, canonicalStorage: Path, protectedRoots: Set<Path>, canonicalHome: Path, effectiveUserHome: Path,
            envLookup: (String) -> String?, modelHttpTransport: HttpTransport, mcpHttpTransport: HttpTransport?, allowUnconfiguredModel: Boolean,
            sandbox: DesktopExecutionSandbox,
        ): DesktopProfileHost {
            val rawFlog = FlogSessionStore(canonicalStorage.toString())
            val onTreeDeletedRef = AtomicReference<(String) -> Unit>({})
            val wrappedStore = DeleteCallbackSessionStore(rawFlog) { onTreeDeletedRef.get().invoke(it) }
            val primaryRef = AtomicReference<WorkspaceResources?>(); val worktreeRef = AtomicReference<DesktopWorktreeManager?>()
            val serverRef = AtomicReference<AppServer?>()
            val kitRef = AtomicReference<DesktopKitPlugin?>()
            val extraCloseables = mutableListOf<AutoCloseable>()
            val checkpointExt = DesktopCheckpointExtension(
                wrappedStore, pathGuard, canonicalWs, canonicalStorage, protectedRoots, canonicalHome, config.headless,
                { primaryRef.get()?.hasRunningProcesses() == true }, { primaryRef.get()?.killSessionsFor(it) },
                { sid -> worktreeRef.get()?.isIsolatedWorktreeSession(sid) == true },
            )
            onTreeDeletedRef.set { treeId -> clearSessionTreeCaches(treeId, checkpointExt, kitRef.get(), primaryRef.get(), worktreeRef.get()) }
            try {
                val cfgFile = config.configFile ?: DesktopConfigLoader.defaultConfigPath(envLookup)
                val webProvider = if (config.enableWebTools) DesktopWebToolProvider.create(envLookup = envLookup, httpTransport = modelHttpTransport) else null
                val agents = DesktopAgentsLoader.resolve(
                    cfgFile, pathGuard, config.systemPrompt, config.enablePatchTool, config.enableShellTools,
                    nativeWebFetchEnabled = config.enableWebTools, webSearchEnabled = webProvider?.webSearchEnabled == true,
                    enableAskUser = config.enableAskUserTool, enableSubagents = config.enableSubagentTools, enableSwarm = config.enableSwarmTools,
                    headless = config.headless,
                )
                val agentsMgr = DesktopAgentsManager(cfgFile, pathGuard, config.systemPrompt, config.enablePatchTool, config.enableShellTools)
                val primaryResources = createPrimaryResources(config, canonicalWs, protectedRoots, agents, checkpointExt, canonicalHome, sandbox).also(primaryRef::set)
                val worktreeMgr = DesktopWorktreeManager(wrappedStore, primaryResources, canonicalHome, canonicalStorage, protectedRoots, agents.vfsFallbackAgentsMd, config, sandbox).also(worktreeRef::set)
                val planModeSupplier: () -> Boolean = { serverRef.get()?.currentConfig()?.planMode ?: config.planMode }
                val built = buildToolProviders(config, worktreeMgr, mcpHttpTransport, extraCloseables, envLookup, planModeSupplier)
                val enforcedSandbox = resolveEnforcedSandboxMode(config.sandboxMode, sandbox.capabilities())
                val profileId = "ws-" + sha256(canonicalWs.toString()).take(12); val secrets = collectSecrets(config, envLookup)
                val kitPlugin = createKitPlugin(canonicalWs, canonicalStorage, canonicalHome, effectiveUserHome, pathGuard, config, profileId, built.mcpIds, secrets, serverRef, planModeSupplier, webProvider, agentsMgr).also(kitRef::set)
                val multiAgentPlugin = createMultiAgentPlugin(config, canonicalHome, pathGuard, worktreeMgr)
                val acpPlugin = DesktopAcpPlugin(cfgFile, canonicalWs).also { extraCloseables += it }
                val consolePlugin = createConsoleSupportPlugin(wrappedStore, cfgFile, envLookup, built.mcpIds, kitPlugin, checkpointExt, worktreeMgr, acpPlugin, multiAgentPlugin, primaryResources, serverRef)
                val server = AppServer(buildServerConfig(config, overrides, wrappedStore, canonicalWs, profileId, agents, built, enforcedSandbox, multiAgentPlugin, checkpointExt, kitPlugin, worktreeMgr, consolePlugin, acpPlugin, envLookup, modelHttpTransport, allowUnconfiguredModel)).also(serverRef::set)
                bindWorktreeExecution(multiAgentPlugin, worktreeMgr)
                server.start()
                if (secrets.isNotEmpty()) extraCloseables += server.registerSecrets(explicitShortLiterals = true) { secrets }
                return DesktopProfileHost(config, canonicalWs, canonicalStorage, server, rawFlog, checkpointExt, kitPlugin, worktreeMgr, multiAgentPlugin, primaryResources, extraCloseables)
            } catch (t: Throwable) {
                checkpointExt.closeSync(); runCatching { worktreeRef.get()?.close() }; runCatching { primaryRef.get()?.close() }
                extraCloseables.forEach { runCatching { it.close() } }; runCatching { rawFlog.close() }
                throw t
            }
        }

        private fun clearSessionTreeCaches(
            treeId: String,
            checkpointExt: DesktopCheckpointExtension,
            kitPlugin: DesktopKitPlugin?,
            primaryResources: WorkspaceResources?,
            worktreeMgr: DesktopWorktreeManager?,
        ) {
            checkpointExt.afterSessionTreeDeleted(treeId)
            kitPlugin?.clearSessionTree(treeId)
            primaryResources?.clearSubdirectoryInstructions(treeId)
            worktreeMgr?.allActiveResources()?.forEach { it.clearSubdirectoryInstructions(treeId) }
        }

        private fun bindWorktreeExecution(plugin: MultiAgentPlugin, manager: DesktopWorktreeManager) {
            manager.bindSwarmMemberLookup { treeId, sid ->
                plugin.boardService.snapshot(treeId).members.values.singleOrNull {
                    it.sessionId == sid && it.state != BoardMemberState.CLOSED
                }
            }
            manager.bindExecutionCanceller { treeId, _, _, workspaceId, reason ->
                stopWorktreeExecution(plugin, manager, treeId, workspaceId, reason)
            }
        }

        private suspend fun stopWorktreeExecution(
            plugin: MultiAgentPlugin,
            manager: DesktopWorktreeManager,
            treeId: TreeId,
            workspaceId: String,
            reason: String,
        ): Boolean {
            val targets = manager.boundSessionIdsForWorkspace(workspaceId).toMutableSet()
            // Board names and assignment handles have separate namespaces. Only durable IDs join them.
            fun matches(workspace: String?, session: String) = workspace == workspaceId || session in targets
            val members = plugin.boardService.snapshot(treeId).members.values.filter {
                matches(it.workspaceId, it.sessionId)
            }
            for (member in members) {
                targets += member.sessionId
                if (member.state != BoardMemberState.CLOSED &&
                    !plugin.swarmCoordinator.closeMember(treeId, member.memberId, reason)
                ) return false
            }
            val assignments = plugin.executionService.snapshot(treeId).assignments.values.filter {
                matches(it.workspaceId, it.childSessionId)
            }
            for (assignment in assignments) {
                targets += assignment.childSessionId
                if (assignment.isActive &&
                    !plugin.executionService.cancelAssignment(treeId, assignment.assignmentId, reason)
                ) return false
            }
            if (!targets.all { stopBoundSession(manager, SessionId(it), reason) }) return false
            return plugin.boardService.snapshot(treeId).members.values.none {
                it.state != BoardMemberState.CLOSED && matches(it.workspaceId, it.sessionId)
            } && plugin.executionService.snapshot(treeId).assignments.values.none {
                it.isActive && matches(it.workspaceId, it.childSessionId)
            }
        }

        private suspend fun stopBoundSession(manager: DesktopWorktreeManager, sid: SessionId, reason: String): Boolean {
            val runtime = manager.scopedRuntime() ?: return false
            return try {
                runtime.sessionTree.closeSubtree(sid, reason)
                runtime.executionSupervisor.cancelSubtree(sid, reason)
                runtime.sessionTree.inspect(sid).lifecycle != SessionLifecycle.ACTIVE &&
                    !runtime.executionSupervisor.interrupt(sid, reason).wasRunning
            } catch (_: NoSuchElementException) {
                true // An already removed session has no remaining turn.
            }
        }

        private fun createMultiAgentPlugin(
            config: DesktopHostConfig,
            canonicalHome: Path,
            pathGuard: WorkspacePathGuard,
            worktreeMgr: DesktopWorktreeManager,
        ): MultiAgentPlugin {
            val ceiling = AgentHostProfileCeiling(config.enablePatchTool, config.enableShellTools, allowSpawn = true, maxSpawnDepth = 2)
            val pluginRef = AtomicReference<MultiAgentPlugin?>()
            val plugin = MultiAgentPlugin(
                MultiAgentPluginConfig(
                    enableSubagentTools = config.enableSubagentTools,
                    enableSwarmTools = config.enableSwarmTools,
                    maxActiveMembers = 6,
                    maxDepth = 2,
                    maxConcurrentChildren = 6,
                    hostProfileCeiling = ceiling,
                    workspaceProvisioner = worktreeMgr,
                    subagentPolicyInterceptor = { _, preset, _ ->
                        DesktopAgentsLoader.resolveAgentProfile(canonicalHome, pathGuard, preset, ceiling)
                    },
                    swarmProfileLoader = { name, preset ->
                        loadSwarmMarkdownProfilePair(canonicalHome, pathGuard, name, preset)
                    },
                    onSubagentChildCreated = { parentSid, childSid, policy ->
                        worktreeMgr.provisionForSubagent(parentSid, childSid, policy)
                    },
                    onSwarmActivityStarted = { treeId ->
                        pluginRef.get()?.swarmCoordinator?.let { coord ->
                            coord.startStallMonitor(treeId, coord.config.stallTimeoutMillis.coerceIn(5_000L, 60_000L))
                        }
                    },
                ),
            )
            pluginRef.set(plugin)
            return plugin
        }

        private fun loadSwarmMarkdownProfilePair(
            bothyHome: Path,
            pathGuard: WorkspacePathGuard,
            name: String?,
            preset: AgentPreset,
        ): Pair<String?, String?> {
            val named = name?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?.let { DesktopAgentsLoader.loadMarkdownProfilePair(bothyHome, pathGuard, it) }
                ?: (null to null)
            val base = DesktopAgentsLoader.loadMarkdownProfilePair(bothyHome, pathGuard, preset.name.lowercase())
            return (named.first ?: base.first) to (named.second ?: base.second)
        }

        private fun createKitPlugin(
            canonicalWs: Path, canonicalStorage: Path, canonicalHome: Path, userHome: Path,
            pathGuard: WorkspacePathGuard, config: DesktopHostConfig, profileId: String,
            mcpIds: List<String>, secrets: Set<String>,
            serverRef: AtomicReference<AppServer?>,
            planModeSupplier: () -> Boolean, webProvider: DesktopWebToolProvider?, agentsManager: DesktopAgentsManager,
        ): DesktopKitPlugin = DesktopKitPlugin(
            workspaceRoot = canonicalWs, storageDir = canonicalStorage, bothyHome = canonicalHome,
            pathGuard = pathGuard, profileId = profileId, budget = config.budget,
            reasoningEffortSupplier = { serverRef.get()?.currentConfig()?.reasoningEffort ?: config.model.reasoningEffort },
            mcpServerIds = mcpIds, runtimeVersion = resolvedRuntimeVersion(), secretsSupplier = { secrets },
            headless = config.headless, strictVerification = config.strictVerification,
            contextWindowSupplier = { resolveLiveContextWindow(config, serverRef.get()?.currentConfig()) },
            planModeSupplier = planModeSupplier,
            webToolProvider = webProvider,
            userHome = userHome,
            agentsManager = agentsManager,
            enableAskUserTool = config.enableAskUserTool,
        )

        private fun resolveLiveContextWindow(config: DesktopHostConfig, live: ConfigSnapshotDto?): Long? {
            config.budget.explicitContextWindowTokens?.takeIf { it > 0L }?.let { return it }
            val providerId = live?.providerId?.takeIf { it.isNotBlank() } ?: config.model.protocol
            val modelId = live?.model?.takeIf { it.isNotBlank() } ?: config.model.model
            val sameAsInitial = DesktopConfigLoader.canonicalProviderKey(providerId) == DesktopConfigLoader.canonicalProviderKey(config.model.protocol) &&
                modelId == config.model.model
            if (sameAsInitial && config.budget.contextWindowTokens != null) return config.budget.contextWindowTokens
            val configuredLimit = config.providers[DesktopConfigLoader.canonicalProviderKey(providerId)]?.models?.get(modelId)?.contextLimit
            return DesktopContextWindowCatalog.resolve(providerId, modelId, configuredModelLimit = configuredLimit)
                ?: config.budget.contextWindowTokens
        }

        private fun createPrimaryResources(
            config: DesktopHostConfig, canonicalWs: Path, protectedRoots: Set<Path>, agents: ResolvedDesktopAgents,
            checkpointExt: DesktopCheckpointExtension, canonicalHome: Path, sandbox: DesktopExecutionSandbox,
        ): WorkspaceResources {
            val enforcedSandbox = resolveEnforcedSandboxMode(config.sandboxMode, sandbox.capabilities())
            return WorkspaceResources.create(
                WorkspaceResourcesConfig(
                    "primary", canonicalWs, protectedRoots, agents.vfsFallbackAgentsMd, config.enablePatchTool, config.enableShellTools,
                    config.allowedParentEnvKeys, toToolSandboxMode(config.sandboxMode), sandbox, checkpointExt.manager, canonicalHome,
                    trackWorkspaceMutationsWithoutCheckpoints = false,
                    preserveDetachedDaemons = config.headless && enforcedSandbox != ServerSandboxMode.STRICT,
                    allowExternalReadOnly = enforcedSandbox == ServerSandboxMode.OFF,
                    onManagedMutations = checkpointExt::recordManagedMutations,
                    onIndeterminateMutation = checkpointExt::recordUnattributedActivity,
                ),
            )
        }

        private fun buildServerConfig(
            config: DesktopHostConfig, overrides: DesktopConfigOverrides, store: SessionStore,
            canonicalWs: Path, profileId: String, agents: ResolvedDesktopAgents,
            built: BuiltToolProviders, enforcedSandbox: ServerSandboxMode,
            multiAgentPlugin: MultiAgentPlugin,
            checkpointExt: DesktopCheckpointExtension, kitPlugin: DesktopKitPlugin, worktreeMgr: DesktopWorktreeManager,
            consolePlugin: DesktopConsoleSupportPlugin, acpPlugin: DesktopAcpPlugin,
            envLookup: (String) -> String?, modelHttpTransport: HttpTransport, allowUnconfiguredModel: Boolean,
        ): AppServerConfig {
            val wire = DesktopConfigLoader.resolveEffectiveWire(config.model.protocol, config.model.api)
            val baseUrl = DesktopConfigLoader.resolveEffectiveBaseUrl(config.model.protocol, wire, config.model.baseUrl)
            val configGuard = config.configFile?.let { DesktopConfigWriteGuard(it, config, overrides, envLookup) }
            val stableSystemPrefix = config.systemPrompt?.takeIf { it.isNotBlank() } ?: agents.groundingText
            val hostPluginGrants = mapOf(
                checkpointExt.pluginId to PluginGrant.hostToolPlugin(setOf(PluginCapability.SESSION_TREE)),
                kitPlugin.pluginId to PluginGrant.hostToolPlugin(setOf(PluginCapability.CONVERSATION_HOOKS)),
                worktreeMgr.pluginId to PluginGrant.hostToolPlugin(setOf(PluginCapability.SESSION_TREE, PluginCapability.SUPERVISOR)),
                consolePlugin.pluginId to PluginGrant.hostToolPlugin(),
                acpPlugin.pluginId to PluginGrant.hostToolPlugin(),
            )
            return AppServerConfig(
                store = store, clientFactory = DesktopWireModelClientFactory(config.model.mockScript, allowUnconfiguredModel),
                serverName = "bothy-desktop-server", serverVersion = "1.0.0", profileId = profileId,
                profilePolicy = toProfilePolicy(config, canonicalWs, enforcedSandbox),
                initialApprovalMode = config.approvalMode,
                initialProviderId = DesktopConfigLoader.canonicalProviderKey(config.model.protocol),
                initialBaseUrl = baseUrl, initialWire = wire, initialModel = config.model.model,
                initialApiKey = config.model.explicitApiKey, initialHeaders = config.model.headers,
                officialEndpoints = DesktopWireModelClientFactory.officialEndpoints(),
                envLookup = envLookup, httpTransport = modelHttpTransport,
                remoteModelListFetcher = { url, key, hdrs -> DesktopWireModelClientFactory.fetchRemoteModels(modelHttpTransport, url, key, hdrs) },
                configFileReader = configGuard?.let { g -> { g.readForProfileConfigStore() } },
                configFileWriter = configGuard?.let { g -> { bytes -> g.writeFromProfileConfigStore(bytes) } },
                systemInstructions = listOfNotNull(stableSystemPrefix, config.runContext).joinToString("\n\n"),
                toolProviders = built.providers,
                plugins = listOf(CoreModelsPlugin, multiAgentPlugin, checkpointExt, kitPlugin, worktreeMgr, consolePlugin, acpPlugin),
                pluginGrants = hostPluginGrants,
                enforcedSandboxMode = enforcedSandbox, providerTrustLevels = built.trustLevels,
                requiredProviderIds = built.requiredIds, trustedAutoApproveProviderIds = built.trustedAutoApproveIds,
                defaultMaxRounds = config.budget.maxModelRounds,
                defaultMaxToolCallsPerTurn = config.budget.maxToolCallsPerTurn,
                defaultReasoningEffort = config.model.reasoningEffort, maxHistoryChars = computeMaxHistoryChars(config.budget),
                maxSubagentDepth = 2, maxConcurrentSubagents = 6,
                initialPlanMode = config.planMode,
            )
        }

        private fun createConsoleSupportPlugin(
            store: SessionStore,
            configFile: Path,
            envLookup: (String) -> String?,
            mcpIds: List<String>,
            kitPlugin: DesktopKitPlugin,
            checkpointExt: DesktopCheckpointExtension,
            worktreeMgr: DesktopWorktreeManager,
            acpPlugin: DesktopAcpPlugin,
            multiAgentPlugin: MultiAgentPlugin,
            primaryResources: WorkspaceResources,
            serverRef: AtomicReference<AppServer?>,
        ): DesktopConsoleSupportPlugin = DesktopConsoleSupportPlugin(
            store = store,
            configFile = configFile,
            envLookup = envLookup,
            mcpServerIds = mcpIds,
            memoryStore = kitPlugin.memoryStore,
            pluginIdsSupplier = { listOf("models", multiAgentPlugin.pluginId, checkpointExt.pluginId, kitPlugin.pluginId, worktreeMgr.pluginId, "desktop-console-support", acpPlugin.pluginId) },
            currentConfigSupplier = { serverRef.get()?.currentConfig() },
            reloadServerConfig = { serverRef.get()?.let { srv -> reloadServerInProcess(srv) } },
            listProcesses = { params -> listDesktopProcesses(primaryResources, worktreeMgr, params) },
            killProcess = { params -> killDesktopProcess(primaryResources, worktreeMgr, params) },
            onClearTodos = {
                kitPlugin.clearAllSessionCaches()
                primaryResources.clearAllSubdirectoryInstructions()
                worktreeMgr.allActiveResources().forEach { it.clearAllSubdirectoryInstructions() }
            },
            listSkills = { refresh -> DesktopSkillsListResult(kitPlugin.skillManager.listSkills(refresh)) },
        )

        private fun listDesktopProcesses(
            primary: WorkspaceResources,
            worktreeMgr: DesktopWorktreeManager,
            params: DesktopProcessesListParams,
        ): DesktopProcessesListResult {
            val allResources = listOf(primary) + worktreeMgr.allActiveResources()
            val items = allResources.flatMap { res ->
                res.processManager?.listAllSessions(params.sessionId, params.includeExited).orEmpty()
            }.map { s ->
                DesktopProcessItemDto(
                    processId = s.sessionId,
                    ownerSessionId = s.ownerSessionId,
                    command = s.command,
                    cwd = s.cwd,
                    status = s.status,
                    exitCode = s.exitCode,
                    elapsedMs = s.elapsedMs,
                )
            }
            return DesktopProcessesListResult(items)
        }

        private suspend fun killDesktopProcess(
            primary: WorkspaceResources,
            worktreeMgr: DesktopWorktreeManager,
            params: DesktopProcessKillParams,
        ): DesktopProcessKillResult {
            val allResources = listOf(primary) + worktreeMgr.allActiveResources()
            for (res in allResources) {
                val mgr = res.processManager ?: continue
                val exists = mgr.listAllSessions(params.sessionId, includeExited = true).any { it.sessionId == params.processId }
                if (!exists) continue
                return try {
                    val snap = mgr.killAny(params.processId, params.sessionId)
                    DesktopProcessKillResult(
                        ok = true,
                        processId = snap.sessionId,
                        status = snap.status,
                        exitCode = snap.exitCode,
                        terminationVerified = snap.terminationVerified,
                        message = "Process '${snap.sessionId}' is ${snap.status}.",
                    )
                } catch (e: Exception) {
                    DesktopProcessKillResult(ok = false, processId = params.processId, message = e.message ?: "Kill failed.")
                }
            }
            return DesktopProcessKillResult(ok = false, processId = params.processId, message = "Unknown process '${params.processId}'.")
        }

        private suspend fun reloadServerInProcess(server: AppServer) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val (clientCh, serverCh) = DesktopTransports.inProcessPair()
            server.attach(serverCh, "internal-reload")
            val client = AppClient(clientCh, scope)
            try {
                client.initialize(InitializeParams("desktop-reload", "1.0.0"))
                client.reloadConfig(force = true)
            } finally {
                client.close()
                scope.cancel()
            }
        }

        private fun buildToolProviders(
            config: DesktopHostConfig, worktreeMgr: DesktopWorktreeManager,
            mcpHttpTransport: HttpTransport?, closeables: MutableList<AutoCloseable>, envLookup: (String) -> String?,
            planModeSupplier: () -> Boolean,
        ): BuiltToolProviders {
            val providers = mutableListOf<ToolProvider>(); val trust = linkedMapOf<String, ToolExecutionTrustLevel>()
            val required = linkedSetOf<String>(); val autoApprove = linkedSetOf<String>(); val mcpIds = mutableListOf<String>()
            worktreeMgr.routingToolProviders().forEach { p ->
                providers += PlanModeEnforcingToolProvider(p, planModeSupplier)
                trust[p.providerId] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            }
            trust[SubagentToolProvider.DEFAULT_PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            trust[SwarmToolProvider.DEFAULT_PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            trust[DesktopTodoToolProvider.PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            trust[DesktopWebToolProvider.PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            trust[DesktopSkillToolProvider.PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
            trust[DesktopAskUserToolProvider.PROVIDER_ID] = ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY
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
            val effectiveTokens = listOfNotNull(
                budget.contextWindowTokens?.takeIf { it > 0L },
                budget.codingSoftBudgetTokens?.takeIf { it > 0L },
            ).minOrNull() ?: return 240_000
            val ratio = budget.compactionThresholdRatio.coerceIn(0.2, 0.95)
            return (effectiveTokens.toDouble() * ratio * 3.5).toLong().coerceIn(8_000L, 2_000_000L).toInt()
        }

        private fun toProfilePolicy(config: DesktopHostConfig, canonicalWs: Path, enforcedSandbox: ServerSandboxMode): ProfilePermissionPolicy = ProfilePermissionPolicy(
            maxApprovalPolicy = if (config.headless) {
                when (config.approvalMode) {
                    ApprovalMode.DENY_ALL -> ApprovalPolicy.DENY_ALL; ApprovalMode.ASK -> ApprovalPolicy.ASK; ApprovalMode.APPROVE_ALL -> ApprovalPolicy.APPROVE_ALL
                }
            } else {
                ApprovalPolicy.APPROVE_ALL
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
            inherited(config.allowedParentEnvKeys + setOf("TAVILY_API_KEY", "BRAVE_API_KEY"), envLookup)
        }.snapshot()

        fun resolvedRuntimeVersion(): String = loadProvenance().getProperty("agentRuntimeVersion", "1.0.0")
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
        var cleanedJson = raw.resultJson
        var cleanedModel = raw.modelContent
        for (secret in ordered) {
            if (secret in cleanedJson) cleanedJson = cleanedJson.replace(secret, "[redacted]")
            if (cleanedModel != null && secret in cleanedModel) cleanedModel = cleanedModel.replace(secret, "[redacted]")
        }
        return if (cleanedJson == raw.resultJson && cleanedModel == raw.modelContent) {
            raw
        } else {
            raw.copy(resultJson = cleanedJson, modelContent = cleanedModel)
        }
    }
}

private class TrackingMessageChannel(
    private val delegate: MessageChannel, private val activeCount: AtomicInteger,
    private val lastActivityMillis: AtomicLong, scope: CoroutineScope, private val onDisconnected: () -> Unit,
) : MessageChannel {
    private val released = AtomicBoolean(false)
    private val forwarded = Channel<JsonRpcMessage>(Channel.BUFFERED)
    override val incoming: ReceiveChannel<JsonRpcMessage> = forwarded
    init {
        scope.launch {
            try { for (msg in delegate.incoming) { lastActivityMillis.set(System.currentTimeMillis()); forwarded.send(msg) } }
            finally { forwarded.close(); release() }
        }
    }
    override suspend fun send(message: JsonRpcMessage) { lastActivityMillis.set(System.currentTimeMillis()); delegate.send(message) }
    override fun close() { release(); forwarded.close(); delegate.close() }
    private fun release() { if (released.compareAndSet(false, true)) { lastActivityMillis.set(System.currentTimeMillis()); activeCount.decrementAndGet(); onDisconnected() } }
}
