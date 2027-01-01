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
import cc.noharry.agent.kit.coding.CodingVerificationHook
import cc.noharry.agent.kit.coding.ShellProcessTracker
import cc.noharry.agent.kit.compaction.TieredCompactionStrategy
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryContextContributor
import cc.noharry.agent.kit.skills.SkillRegistry
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path

/**
 * Composes canonical Ring-2 `:agent-kit` capabilities (tiered compaction, Markdown memory,
 * progressive `SkillRegistry`, SSRF-guarded `web_fetch`/`web_search`, interactive `ask_user`,
 * Plan Mode instructions, durable `update_todo`, `workspace/status`, and optional coding
 * verification hook) into `AppServer`. Multi-agent delegation is owned cleanly by first-party
 * `MultiAgentPlugin`.
 */
internal class DesktopKitPlugin(
    private val workspaceRoot: Path,
    private val storageDir: Path,
    private val bothyHome: Path,
    private val pathGuard: WorkspacePathGuard,
    private val profileId: String,
    private val budget: DesktopBudgetConfig,
    private val reasoningEffortSupplier: () -> String?,
    private val mcpServerIds: List<String>,
    private val runtimeVersion: String,
    private val secretsSupplier: () -> Collection<String>,
    private val headless: Boolean = false,
    private val strictVerification: Boolean? = null,
    private val contextWindowSupplier: () -> Long? = { budget.contextWindowTokens },
    private val planModeSupplier: () -> Boolean = { false },
    private val webToolProvider: DesktopWebToolProvider? = DesktopWebToolProvider.create(),
    private val userHome: Path = DesktopConfigLoader.userHome(),
    private val agentsManager: DesktopAgentsManager? = null,
    private val enableAskUserTool: Boolean = true,
) : AppServerPlugin {
    override val pluginId: String = "desktop-kit"
    override val requestedCapabilities: Set<PluginCapability> = setOf(PluginCapability.CONVERSATION_HOOKS)

    internal val codingVerificationEnabled: Boolean get() = strictVerification ?: headless
    internal val memoryStore = MarkdownMemoryStore(storageDir.toAbsolutePath().toString(), registeredSecretsProvider = secretsSupplier)
    internal val skillManager: DesktopSkillManager = DesktopSkillManager(bothyHome, pathGuard, userHome)
    internal val skillRegistry: SkillRegistry get() = skillManager.currentRegistry()
    internal val todoToolProvider: DesktopTodoToolProvider = DesktopTodoToolProvider(storageDir)
    internal val shellProcessTracker = ShellProcessTracker()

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

    companion object {
        private val CORE_FEATURE_FLAGS = listOf(
            "desktop-kit", "coding", "memory", "compaction", "board", "todo", "skills", "web", "plan-mode",
        )
    }
}
