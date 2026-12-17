@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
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
import cc.noharry.agent.kit.subagent.SubagentToolProvider
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.SessionStore
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.nio.file.Path

/**
 * Composes canonical Ring-2 `:agent-kit` capabilities (coding verification hook, tiered compaction,
 * Markdown memory context contributor, shared board service, shell process tracker, and
 * `workspace/status` extension route) into `AppServer`.
 */
internal class DesktopKitPlugin(
    private val store: SessionStore,
    private val workspaceRoot: Path,
    private val storageDir: Path,
    private val profileId: String,
    private val budget: DesktopBudgetConfig,
    private val reasoningEffort: String?,
    private val mcpServerIds: List<String>,
    private val runtimeVersion: String,
    private val secretsSupplier: () -> Collection<String>,
) : AppServerPlugin {
    override val pluginId: String = "desktop-kit"

    internal val memoryStore = MarkdownMemoryStore(
        profileRoot = storageDir.toAbsolutePath().toString(),
        registeredSecretsProvider = secretsSupplier,
    )
    internal val shellProcessTracker = ShellProcessTracker()
    internal var boardService: BoardService? = null
        private set

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addCompletionHookFactory { CodingVerificationHook.forTurn(totalBudgetMillis = budget.maxWallClockMillis, maxRounds = budget.maxModelRounds) }
        registrar.addContextContributor(MemoryContextContributor(memory = memoryStore, registeredSecretsProvider = secretsSupplier))
        registrar.setCompactionStrategy(TieredCompactionStrategy())
        boardService = BoardService(
            store = store,
            submitter = ExtensionContributionSubmitter { treeId, contribution, expectedHead ->
                val adjusted = if (expectedHead != null && contribution.expectedHeadSeq == null) contribution.copy(expectedHeadSeq = expectedHead) else contribution
                runtimeBridge.contributeExtension(SessionId(treeId.value), adjusted)
            },
            clock = { System.currentTimeMillis() },
        )
        runtimeBridge.subagentHost?.let { host ->
            registrar.addToolProvider(SubagentToolProvider(host = host, childBindingFactory = runtimeBridge::subagentChildBinding))
            registrar.addFeatureFlag("subagents")
        }
        registrar.addExtensionRoute(buildStatusRoute())
        listOf("desktop-kit", "coding", "memory", "compaction", "board").forEach(registrar::addFeatureFlag)
    }

    private fun buildStatusRoute(): ExtensionRoute = ExtensionRoute(
        method = DesktopExtensionMethods.WORKSPACE_STATUS.name,
        ownerId = pluginId,
        requiresInteractive = false,
        handler = ExtensionRpcHandler { _, _ ->
            val status = WorkspaceStatusResult(
                workspaceRoot = workspaceRoot.toAbsolutePath().toString(), profileId = profileId,
                storageDir = storageDir.toAbsolutePath().toString(), runtimeVersion = runtimeVersion,
                mcpServerIds = mcpServerIds, reasoningEffort = reasoningEffort,
            )
            ProtocolJson.encodeToJsonElement(WorkspaceStatusResult.serializer(), status)
        },
    )
}
