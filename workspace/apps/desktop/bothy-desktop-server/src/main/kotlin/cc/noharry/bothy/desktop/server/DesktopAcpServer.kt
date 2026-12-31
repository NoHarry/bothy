@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.acp.AcpAgent
import cc.noharry.agent.acp.AcpAgentConfig
import cc.noharry.agent.acp.AcpTransport
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.kit.compaction.TieredCompactionStrategy
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryContextContributor
import cc.noharry.agent.model.WireModelClientSpec
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.spi.SandboxMode as ToolSandboxMode
import cc.noharry.agent.spi.model.ModelRef
import cc.noharry.agent.store.file.engine.FlogSessionStore
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import cc.noharry.bothy.desktop.tools.workspace.WorkspaceResources
import cc.noharry.bothy.desktop.tools.workspace.WorkspaceResourcesConfig
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Standard Agent Client Protocol (ACP v1) server wrapping Bothy Desktop's `.flog` session store,
 * `~/.bothy/config.json` model routing, workspace tools, Markdown memory, and tiered compaction.
 */
class DesktopAcpServer private constructor(
    private val runtime: DefaultAgentRuntime,
    private val flogStore: FlogSessionStore,
    private val workspaceResources: WorkspaceResources,
    private val acpAgent: AcpAgent,
) : AutoCloseable {
    suspend fun serve(transport: AcpTransport) {
        acpAgent.serve(transport)
    }

    suspend fun serveStdio() {
        acpAgent.serveStdio()
    }

    suspend fun shutdown() {
        runCatching { runtime.shutdown() }
        runCatching { workspaceResources.close() }
        runCatching { flogStore.close() }
    }

    override fun close() {
        runBlocking(Dispatchers.IO) { shutdown() }
    }

    companion object {
        fun openFromOverrides(
            overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
            envLookup: (String) -> String? = { System.getenv(it) },
            modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(),
            allowUnconfiguredModel: Boolean = true,
            sandbox: DesktopExecutionSandbox = DesktopExecutionSandbox(),
        ): DesktopAcpServer = open(
            config = DesktopConfigLoader.load(overrides, envLookup),
            envLookup = envLookup,
            modelHttpTransport = modelHttpTransport,
            allowUnconfiguredModel = allowUnconfiguredModel,
            sandbox = sandbox,
        )

        fun open(
            config: DesktopHostConfig,
            envLookup: (String) -> String? = { System.getenv(it) },
            modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(),
            allowUnconfiguredModel: Boolean = true,
            sandbox: DesktopExecutionSandbox = DesktopExecutionSandbox(),
        ): DesktopAcpServer {
            val (_, resolvedHome) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(DesktopConfigLoader.bothyHome(envLookup))
            Files.createDirectories(resolvedHome)
            val canonicalHome = resolvedHome.toRealPath().normalize()
            val (_, resolvedStorage) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(config.storageDir)
            Files.createDirectories(resolvedStorage)
            val canonicalStorage = resolvedStorage.toRealPath().normalize()
            val (_, resolvedWs) = WorkspacePathGuard.resolvePathWithFilesystemSemantics(config.workspaceDir)
            Files.createDirectories(resolvedWs)
            val canonicalWs = resolvedWs.toRealPath().normalize()
            val protectedRoots = WorkspaceCheckpointManager.protectedStorageRoots(canonicalWs, resolvedStorage, canonicalStorage, canonicalHome)
            val pathGuard = WorkspacePathGuard(canonicalWs, protectedRoots = protectedRoots)
            return buildServer(config, pathGuard, canonicalWs, canonicalStorage, protectedRoots, canonicalHome, envLookup, modelHttpTransport, allowUnconfiguredModel, sandbox)
        }

        private fun buildServer(
            config: DesktopHostConfig,
            pathGuard: WorkspacePathGuard,
            canonicalWs: Path,
            canonicalStorage: Path,
            protectedRoots: Set<Path>,
            canonicalHome: Path,
            envLookup: (String) -> String?,
            modelHttpTransport: HttpTransport,
            allowUnconfiguredModel: Boolean,
            sandbox: DesktopExecutionSandbox,
        ): DesktopAcpServer {
            val cfgFile = config.configFile ?: DesktopConfigLoader.defaultConfigPath(envLookup)
            val agents = DesktopAgentsLoader.resolve(cfgFile, pathGuard, config.systemPrompt, config.enablePatchTool, config.enableShellTools, false)
            val rawFlog = FlogSessionStore(canonicalStorage.toString())
            val wsResources = createAcpWorkspaceResources(config, canonicalWs, protectedRoots, agents, canonicalHome, sandbox)
            val memoryStore = MarkdownMemoryStore(canonicalStorage.toString())
            val modelClient = buildAcpModelClient(config, envLookup, modelHttpTransport, allowUnconfiguredModel)
            val sysInstructions = listOfNotNull(agents.instructionsText, config.runContext).joinToString("\n\n")
            val runtime = DefaultAgentRuntime(
                store = rawFlog,
                config = RuntimeConfig(
                    modelClient = modelClient,
                    toolProviders = wsResources.toolProviders(),
                    systemInstructions = sysInstructions,
                    defaultApprovalPolicy = mapApprovalMode(config.approvalMode),
                    maxRounds = config.budget.maxModelRounds ?: Int.MAX_VALUE,
                    maxToolCalls = config.budget.maxToolCallsPerTurn ?: Int.MAX_VALUE,
                    wallClockTimeoutMillis = config.budget.maxWallClockMillis,
                    contextContributors = listOf(MemoryContextContributor(memoryStore)),
                    compactionStrategy = TieredCompactionStrategy().withModelClient(modelClient),
                    maxHistoryChars = DesktopProfileHost.computeMaxHistoryChars(config.budget),
                    holderHint = "bothy-desktop-acp",
                ),
            )
            val acpConfig = buildAcpAgentConfig(config, canonicalWs, sysInstructions)
            return DesktopAcpServer(runtime, rawFlog, wsResources, AcpAgent(runtime, acpConfig))
        }
    }
}

internal suspend fun serveDesktopAcp(overrides: DesktopConfigOverrides) {
    DesktopAcpServer.openFromOverrides(overrides, allowUnconfiguredModel = true).use { server ->
        server.serveStdio()
    }
}

private fun createAcpWorkspaceResources(
    config: DesktopHostConfig,
    canonicalWs: Path,
    protectedRoots: Set<Path>,
    agents: ResolvedDesktopAgents,
    canonicalHome: Path,
    sandbox: DesktopExecutionSandbox,
): WorkspaceResources = WorkspaceResources.create(
    WorkspaceResourcesConfig(
        workspaceId = "acp-primary",
        workspaceRoot = canonicalWs,
        protectedRoots = protectedRoots,
        agentsFallbackMd = agents.vfsFallbackAgentsMd,
        enablePatchTool = config.enablePatchTool,
        enableShellTools = config.enableShellTools,
        allowedParentEnvKeys = config.allowedParentEnvKeys,
        sandboxMode = mapAcpToolSandbox(config.sandboxMode),
        sandbox = sandbox,
        checkpointManager = null,
        bothyHome = canonicalHome,
        trackWorkspaceMutationsWithoutCheckpoints = false,
    ),
)

private fun buildAcpModelClient(
    config: DesktopHostConfig,
    envLookup: (String) -> String?,
    transport: HttpTransport,
    allowUnconfiguredModel: Boolean,
): cc.noharry.agent.spi.model.ModelClient {
    val wire = DesktopConfigLoader.resolveEffectiveWire(config.model.protocol, config.model.api)
    val baseUrl = DesktopConfigLoader.resolveEffectiveBaseUrl(config.model.protocol, wire, config.model.baseUrl)
    val factory = DesktopWireModelClientFactory(config.model.mockScript, allowUnconfiguredModel)
    val resolvedKey = resolveExplicitOrEnvKey(config.model.explicitApiKey, envLookup)
    return factory.create(
        WireModelClientSpec(
            providerWireName = DesktopConfigLoader.canonicalProviderKey(config.model.protocol),
            apiKeyProvider = { resolvedKey },
            model = config.model.model,
            baseUrl = baseUrl,
            stream = config.model.stream,
            endpointWireName = wire,
            transport = transport,
            maxOutputTokens = config.model.maxOutputTokens,
            headers = config.model.headers,
            reasoningEffort = config.model.reasoningEffort,
        ),
    )
}

private fun buildAcpAgentConfig(
    config: DesktopHostConfig,
    canonicalWs: Path,
    sysInstructions: String,
): AcpAgentConfig {
    val providerId = DesktopConfigLoader.canonicalProviderKey(config.model.protocol)
    val policy = mapApprovalMode(config.approvalMode)
    return AcpAgentConfig(
        name = "bothy",
        title = "Bothy Desktop",
        version = DesktopProfileHost.resolvedRuntimeVersion(),
        sessionOptions = { cwd ->
            SessionOptions(
                model = ModelRef(providerId = providerId, modelId = config.model.model),
                workspaceId = cwd.trim().ifEmpty { canonicalWs.toString() },
                instructions = sysInstructions.takeIf { it.isNotBlank() },
                approvalPolicy = policy,
            )
        },
    )
}

private val ACP_ENV_PLACEHOLDER = Regex("""^\{env:([A-Za-z_][A-Za-z0-9_]*)\}$""")

private fun resolveExplicitOrEnvKey(raw: String?, envLookup: (String) -> String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    val envName = ACP_ENV_PLACEHOLDER.matchEntire(trimmed)?.groupValues?.get(1) ?: return trimmed
    return envLookup(envName)?.trim().orEmpty()
}

private fun mapApprovalMode(mode: ApprovalMode): ApprovalPolicy = when (mode) {
    ApprovalMode.APPROVE_ALL -> ApprovalPolicy.APPROVE_ALL
    ApprovalMode.DENY_ALL -> ApprovalPolicy.DENY_ALL
    ApprovalMode.ASK -> ApprovalPolicy.ASK
}

private fun mapAcpToolSandbox(mode: cc.noharry.agent.appserver.protocol.SandboxMode): ToolSandboxMode = when (mode) {
    cc.noharry.agent.appserver.protocol.SandboxMode.STRICT -> ToolSandboxMode.STRICT
    cc.noharry.agent.appserver.protocol.SandboxMode.OFF -> ToolSandboxMode.OFF
    cc.noharry.agent.appserver.protocol.SandboxMode.AUTO -> ToolSandboxMode.AUTO
}
