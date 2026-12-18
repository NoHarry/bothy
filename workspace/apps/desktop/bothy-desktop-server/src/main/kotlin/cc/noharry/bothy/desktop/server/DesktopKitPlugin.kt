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
import cc.noharry.agent.kit.subagent.AgentHostProfileCeiling
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.kit.swarm.SwarmToolProvider
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.*
import cc.noharry.agent.store.SessionStore
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path
import kotlinx.serialization.json.*

/**
 * Composes canonical Ring-2 `:agent-kit` capabilities (coding verification hook, tiered compaction,
 * Markdown memory contributor, shared board service, preset subagents, Markdown-profiled swarm tools,
 * and `workspace/status` route) into `AppServer`.
 */
internal class DesktopKitPlugin(
    private val store: SessionStore, private val workspaceRoot: Path, private val storageDir: Path,
    private val bothyHome: Path, private val pathGuard: WorkspacePathGuard,
    private val hostCeiling: AgentHostProfileCeiling, private val profileId: String,
    private val budget: DesktopBudgetConfig, private val reasoningEffortSupplier: () -> String?,
    private val mcpServerIds: List<String>, private val runtimeVersion: String,
    private val secretsSupplier: () -> Collection<String>,
    private val swarmToolProviderSupplier: () -> ToolProvider? = { null },
) : AppServerPlugin {
    override val pluginId: String = "desktop-kit"

    internal val memoryStore = MarkdownMemoryStore(storageDir.toAbsolutePath().toString(), registeredSecretsProvider = secretsSupplier)
    internal val shellProcessTracker = ShellProcessTracker()
    internal var boardService: BoardService? = null
        private set

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addCompletionHookFactory { CodingVerificationHook.forTurn(totalBudgetMillis = budget.maxWallClockMillis, maxRounds = budget.maxModelRounds) }
        registrar.addContextContributor(MemoryContextContributor(memoryStore, registeredSecretsProvider = secretsSupplier))
        registrar.setCompactionStrategy(TieredCompactionStrategy())
        boardService = BoardService(
            store = store,
            submitter = ExtensionContributionSubmitter { treeId, contrib, expectedHead ->
                val adjusted = if (expectedHead != null && contrib.expectedHeadSeq == null) contrib.copy(expectedHeadSeq = expectedHead) else contrib
                runtimeBridge.contributeExtension(SessionId(treeId.value), adjusted)
            },
            clock = { System.currentTimeMillis() },
        )
        runtimeBridge.subagentHost?.let { host ->
            registrar.addToolProvider(SubagentToolProvider(
                host = host, childBindingFactory = runtimeBridge::subagentChildBinding, hostCeiling = hostCeiling,
                presetBindingFactory = { p, pt, c, ct, policy ->
                    runtimeBridge.subagentChildBindingForPreset(p, pt, c, ct, DesktopAgentsLoader.resolveAgentProfile(bothyHome, pathGuard, policy.basePreset, hostCeiling))
                },
            ))
            registrar.addFeatureFlag("subagents")
        }
        swarmToolProviderSupplier()?.let { rawSwarm ->
            registrar.addToolProvider(ProfileInjectingSwarmToolProvider(rawSwarm, bothyHome, pathGuard))
            registrar.addFeatureFlag("swarm")
        }
        registrar.addExtensionRoute(buildStatusRoute())
        listOf("desktop-kit", "coding", "memory", "compaction", "board").forEach(registrar::addFeatureFlag)
    }

    private fun buildStatusRoute(): ExtensionRoute = ExtensionRoute(
        DesktopExtensionMethods.WORKSPACE_STATUS.name, pluginId, requiresInteractive = false,
        handler = ExtensionRpcHandler { _, _ ->
            ProtocolJson.encodeToJsonElement(
                WorkspaceStatusResult.serializer(),
                WorkspaceStatusResult(workspaceRoot.toAbsolutePath().toString(), profileId, storageDir.toAbsolutePath().toString(), runtimeVersion, mcpServerIds, reasoningEffortSupplier()),
            )
        },
    )

    private class ProfileInjectingSwarmToolProvider(
        private val delegate: ToolProvider, private val bothyHome: Path, private val pathGuard: WorkspacePathGuard,
    ) : ToolProvider by delegate {
        override val providerConcurrency: ProviderConcurrencyDeclaration get() = delegate.providerConcurrency
        override suspend fun listTools(): List<ToolDescriptor> = delegate.listTools()
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            if (toolName != SwarmToolProvider.TOOL_SWARM_ADD) return delegate.callTool(toolName, argumentsJson, context)
            val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: return delegate.callTool(toolName, argumentsJson, context)
            val presetKey = (args["preset"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.ifEmpty { null } ?: "worker"
            val nameKey = (args["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.ifEmpty { null }
            val named = nameKey?.let { DesktopAgentsLoader.loadMarkdownProfilePair(bothyHome, pathGuard, it) } ?: (null to null)
            val base = DesktopAgentsLoader.loadMarkdownProfilePair(bothyHome, pathGuard, presetKey)
            val u = named.first ?: base.first; val p = named.second ?: base.second
            val sanitized = buildJsonObject {
                args.forEach { (k, v) -> if (k != "user_profile" && k != "project_profile") put(k, v) }
                if (u != null) put("user_profile", u)
                if (p != null) put("project_profile", p)
            }
            return delegate.callTool(toolName, sanitized.toString(), context)
        }
    }
}
