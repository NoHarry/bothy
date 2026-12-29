@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.plugin.*
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.kit.board.BoardService
import cc.noharry.agent.kit.board.ExtensionContributionSubmitter
import cc.noharry.agent.kit.coding.CodingVerificationHook
import cc.noharry.agent.kit.coding.ShellProcessTracker
import cc.noharry.agent.kit.compaction.TieredCompactionStrategy
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryContextContributor
import cc.noharry.agent.kit.skills.SkillRegistry
import cc.noharry.agent.kit.subagent.AgentHostProfileCeiling
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.kit.swarm.SwarmToolProvider
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.*
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.*

/**
 * Composes canonical Ring-2 `:agent-kit` capabilities (tiered compaction, Markdown memory,
 * progressive `SkillRegistry`, SSRF-guarded `web_fetch`/`web_search`, interactive `ask_user`,
 * Plan Mode instructions, shared board service, worktree-isolated subagents, Markdown-profiled
 * swarm tools with stall monitoring, durable `update_todo`, `workspace/status`, and optional
 * coding verification hook) into `AppServer`.
 */
internal class DesktopKitPlugin(
    private val store: SessionStore, private val workspaceRoot: Path, private val storageDir: Path,
    private val bothyHome: Path, private val pathGuard: WorkspacePathGuard,
    private val hostCeiling: AgentHostProfileCeiling, private val profileId: String,
    private val budget: DesktopBudgetConfig, private val reasoningEffortSupplier: () -> String?,
    private val mcpServerIds: List<String>, private val runtimeVersion: String,
    private val secretsSupplier: () -> Collection<String>,
    private val swarmToolProviderSupplier: () -> ToolProvider? = { null },
    private val headless: Boolean = false,
    private val strictVerification: Boolean? = null,
    private val worktreeManager: DesktopWorktreeManager? = null,
    private val contextWindowSupplier: () -> Long? = { budget.contextWindowTokens },
    private val planModeSupplier: () -> Boolean = { false },
    private val onSwarmActivityStarted: suspend (TreeId) -> Unit = {},
    private val webToolProvider: DesktopWebToolProvider? = DesktopWebToolProvider.create(),
    private val userHome: Path = DesktopConfigLoader.userHome(),
    private val agentsManager: DesktopAgentsManager? = null,
    private val enableAskUserTool: Boolean = true,
    private val enableSubagentTools: Boolean = true,
    private val enableSwarmTools: Boolean = true,
) : AppServerPlugin {
    override val pluginId: String = "desktop-kit"

    internal val codingVerificationEnabled: Boolean get() = strictVerification ?: headless
    internal val memoryStore = MarkdownMemoryStore(storageDir.toAbsolutePath().toString(), registeredSecretsProvider = secretsSupplier)
    internal val skillManager: DesktopSkillManager = DesktopSkillManager(bothyHome, pathGuard, userHome)
    internal val skillRegistry: SkillRegistry get() = skillManager.currentRegistry()
    internal val todoToolProvider: DesktopTodoToolProvider = DesktopTodoToolProvider(storageDir)
    internal val shellProcessTracker = ShellProcessTracker()
    internal var boardService: BoardService? = null
        private set

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        if (codingVerificationEnabled) {
            registrar.addCompletionHookFactory {
                CodingVerificationHook.forTurn(
                    totalBudgetMillis = budget.maxWallClockMillis,
                    maxRounds = budget.maxModelRounds,
                )
            }
            registrar.addFeatureFlag("coding-verification")
        }
        registerContextAndCompaction(registrar)
        boardService = createBoardService(runtimeBridge)
        registerDelegationTools(registrar, runtimeBridge)
        registrar.addToolProvider(todoToolProvider)
        webToolProvider?.let(registrar::addToolProvider)
        registrar.addToolProvider(DesktopSkillToolProvider(skillManager))
        if (enableAskUserTool) {
            registrar.addToolProvider(DesktopAskUserToolProvider(runtimeBridge::askQuestion))
            registrar.addFeatureFlag("ask-user")
        }
        registrar.addExtensionRoute(buildStatusRoute())
        CORE_FEATURE_FLAGS.forEach(registrar::addFeatureFlag)
    }

    internal fun clearSessionTree(treeId: String) {
        todoToolProvider.deleteSession(treeId)
        skillManager.clearSessionTree(treeId)
        agentsManager?.clearSessionTree(treeId)
    }

    internal fun clearAllSessionCaches() {
        todoToolProvider.clearAll()
        skillManager.clearAll()
        agentsManager?.clearAll()
    }

    private fun registerContextAndCompaction(registrar: PluginRegistrar) {
        agentsManager?.let { registrar.addContextContributor(it.asContextContributor()) }
        registrar.addContextContributor(MemoryContextContributor(memoryStore, registeredSecretsProvider = secretsSupplier))
        registrar.addContextContributor(skillManager.asContextContributor())
        registrar.addContextContributor(todoToolProvider.asContextContributor())
        registrar.addContextContributor(buildPlanModeContributor())
        // TurnEnvironmentFactory binds each turn's own isolated CodingVerificationHook snapshot automatically.
        registrar.setCompactionStrategy(TieredCompactionStrategy())
    }

    private fun buildPlanModeContributor(): ContextContributor = ContextContributor { request ->
        if (!planModeSupplier()) return@ContextContributor null
        val text = DesktopPlanMode.instructions().take(request.maxChars)
        if (text.isBlank()) null else ContextContribution(namespace = "desktop-plan-mode", systemBlocks = listOf(text))
    }

    private fun createBoardService(runtimeBridge: PluginRuntimeBridge): BoardService = BoardService(
        store = store,
        submitter = ExtensionContributionSubmitter { treeId, contrib, expectedHead ->
            val adjusted = if (expectedHead != null && contrib.expectedHeadSeq == null) contrib.copy(expectedHeadSeq = expectedHead) else contrib
            runtimeBridge.contributeExtension(SessionId(treeId.value), adjusted)
        },
        clock = { System.currentTimeMillis() },
    )

    private fun registerDelegationTools(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        if (enableSubagentTools) {
            runtimeBridge.subagentHost?.let { host ->
                registrar.addToolProvider(SubagentToolProvider(
                    host = host, childBindingFactory = runtimeBridge::subagentChildBinding, hostCeiling = hostCeiling,
                    presetBindingFactory = { p, pt, c, ct, policy ->
                        val resolved = DesktopAgentsLoader.resolveAgentProfile(bothyHome, pathGuard, policy.basePreset, hostCeiling)
                        worktreeManager?.provisionForSubagent(p, c, resolved)
                        runtimeBridge.subagentChildBindingForPreset(p, pt, c, ct, resolved)
                    },
                ))
                registrar.addFeatureFlag("subagents")
            }
        }
        if (enableSwarmTools) {
            swarmToolProviderSupplier()?.let { rawSwarm ->
                registrar.addToolProvider(ProfileInjectingSwarmToolProvider(rawSwarm, bothyHome, pathGuard, store, onSwarmActivityStarted))
                registrar.addFeatureFlag("swarm")
            }
        }
    }

    private fun buildStatusRoute(): ExtensionRoute = ExtensionRoute(
        DesktopExtensionMethods.WORKSPACE_STATUS.name, pluginId, requiresInteractive = false,
        handler = ExtensionRpcHandler { _, _ ->
            ProtocolJson.encodeToJsonElement(
                WorkspaceStatusResult.serializer(),
                WorkspaceStatusResult(
                    workspaceRoot = workspaceRoot.toAbsolutePath().toString(),
                    profileId = profileId,
                    storageDir = storageDir.toAbsolutePath().toString(),
                    runtimeVersion = runtimeVersion,
                    mcpServerIds = mcpServerIds,
                    reasoningEffort = reasoningEffortSupplier(),
                    contextWindowTokens = contextWindowSupplier(),
                    planMode = planModeSupplier(),
                ),
            )
        },
    )

    private class ProfileInjectingSwarmToolProvider(
        private val delegate: ToolProvider,
        private val bothyHome: Path,
        private val pathGuard: WorkspacePathGuard,
        private val store: SessionStore,
        private val onSwarmActivityStarted: suspend (TreeId) -> Unit,
    ) : ToolProvider by delegate {
        private val monitoredTrees = ConcurrentHashMap.newKeySet<String>()

        override val providerConcurrency: ProviderConcurrencyDeclaration get() = delegate.providerConcurrency
        override suspend fun listTools(): List<ToolDescriptor> = delegate.listTools()

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val effectiveArgs = if (toolName == SwarmToolProvider.TOOL_SWARM_ADD) {
                injectMarkdownProfiles(argumentsJson)
            } else {
                argumentsJson
            }
            val result = delegate.callTool(toolName, effectiveArgs, context)
            if (result.success && toolName in STALL_TRIGGER_TOOLS) {
                ensureStallMonitorStarted(context.sessionId)
            }
            return result
        }

        private fun injectMarkdownProfiles(argumentsJson: String): String {
            val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: return argumentsJson
            val presetKey = (args["preset"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.ifEmpty { null } ?: "worker"
            val nameKey = (args["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.ifEmpty { null }
            val named = nameKey?.let { DesktopAgentsLoader.loadMarkdownProfilePair(bothyHome, pathGuard, it) } ?: (null to null)
            val base = DesktopAgentsLoader.loadMarkdownProfilePair(bothyHome, pathGuard, presetKey)
            val u = named.first ?: base.first; val p = named.second ?: base.second
            return buildJsonObject {
                args.forEach { (k, v) -> if (k != "user_profile" && k != "project_profile") put(k, v) }
                if (u != null) put("user_profile", u)
                if (p != null) put("project_profile", p)
            }.toString()
        }

        private suspend fun ensureStallMonitorStarted(sessionId: String) {
            val treeId = runCatching { store.getSummary(SessionId(sessionId), includeDeleted = false)?.treeId }.getOrNull()
                ?: TreeId(sessionId.substringBefore(':'))
            if (monitoredTrees.add(treeId.value)) {
                runCatching { onSwarmActivityStarted(treeId) }
            }
        }
    }

    companion object {
        private val CORE_FEATURE_FLAGS = listOf(
            "desktop-kit", "coding", "memory", "compaction", "board", "todo", "skills", "web", "plan-mode",
        )
        private val STALL_TRIGGER_TOOLS = setOf(
            SwarmToolProvider.TOOL_SWARM_ADD,
            SwarmToolProvider.TOOL_POST_MESSAGE,
            SwarmToolProvider.TOOL_SWARM_WAIT,
        )
    }
}
