@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.spi.ExecutionSandbox
import cc.noharry.agent.spi.SandboxMode
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.bothy.desktop.tools.fs.DesktopProjectVfsSource
import cc.noharry.bothy.desktop.tools.fs.ManagedFileMutation
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import cc.noharry.bothy.desktop.tools.process.DesktopProcessManager
import cc.noharry.bothy.desktop.tools.process.DesktopProcessPolicy
import cc.noharry.bothy.desktop.tools.process.DesktopProcessToolProvider
import cc.noharry.bothy.desktop.tools.process.ProcessSnapshot
import cc.noharry.bothy.desktop.tools.process.ProcessSummary
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/** Configuration for instantiating one isolated [WorkspaceResources] bundle. */
data class WorkspaceResourcesConfig(
    val workspaceId: String,
    val workspaceRoot: Path,
    val protectedRoots: Set<Path> = emptySet(),
    val agentsFallbackMd: String = "",
    val enablePatchTool: Boolean = true,
    val enableShellTools: Boolean = true,
    val allowedParentEnvKeys: Set<String> = emptySet(),
    val sandboxMode: SandboxMode = SandboxMode.AUTO,
    val sandbox: ExecutionSandbox = DesktopExecutionSandbox(),
    val checkpointManager: WorkspaceCheckpointManager? = null,
    val bothyHome: Path? = null,
    val processIdPrefix: String? = null,
    val trackWorkspaceMutationsWithoutCheckpoints: Boolean = false,
    val preserveDetachedDaemons: Boolean = false,
    val allowExternalReadOnly: Boolean = false,
    val onManagedMutations: (threadId: String, mutations: List<ManagedFileMutation>) -> Unit = { _, _ -> },
    val onIndeterminateMutation: (threadId: String) -> Unit = {},
)

/**
 * Isolated per-workspace host resources bundle holding one workspace root's [WorkspacePathGuard],
 * [DesktopProjectVfsSource], [DesktopWorkspaceToolProvider], [ApplyPatchToolProvider],
 * [DesktopProcessManager], and [DesktopProcessToolProvider].
 *
 * Reuses exact provider object identities within this workspace so [ApplyPatchToolProvider]'s
 * `serialized()` semaphore serializes mutations within one checkout while parallel worktrees
 * execute concurrently without sharing semaphores or process pools.
 */
class WorkspaceResources private constructor(
    val workspaceId: String,
    val workspaceRoot: Path,
    val pathGuard: WorkspacePathGuard,
    val vfsSource: DesktopProjectVfsSource,
    val workspaceToolProvider: DesktopWorkspaceToolProvider,
    val patchToolProvider: ApplyPatchToolProvider?,
    val processManager: DesktopProcessManager?,
    val processToolProvider: DesktopProcessToolProvider?,
    val subdirectoryInstructions: SubdirectoryInstructionsLoader,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val cachedProviders: List<ToolProvider> = listOfNotNull(
        workspaceToolProvider,
        patchToolProvider,
        processToolProvider,
    )

    /** Returns the stable list of workspace-bound [ToolProvider] instances (preserving exact object identity). */
    fun toolProviders(): List<ToolProvider> = cachedProviders

    /** True while any managed background process owned strictly by this workspace is still running. */
    fun hasRunningProcesses(): Boolean = processManager?.hasRunningProcesses() == true

    /** Lists managed processes owned strictly by this workspace (optionally filtered by conversation or active state). */
    fun listProcesses(ownerSessionId: String? = null, includeExited: Boolean = true): List<ProcessSummary> =
        processManager?.listAllSessions(ownerSessionId, includeExited).orEmpty()

    /** Terminates a managed process owned strictly by this workspace, returning its final snapshot if available. */
    suspend fun killProcess(processId: String, ownerSessionId: String? = null): ProcessSnapshot? =
        processManager?.killAny(processId, ownerSessionId)

    /** Re-opens process spawning for [ownerSessionId] strictly within this workspace. */
    fun openConversation(ownerSessionId: String) {
        processManager?.openConversation(ownerSessionId)
    }

    /** Terminates background processes owned by [ownerSessionId] strictly within this workspace. */
    fun killSessionsFor(ownerSessionId: String) {
        processManager?.killSessionsFor(ownerSessionId)
    }

    /** Clears per-session seen subdirectory instructions for [sessionId] (and its child sessions). */
    fun clearSubdirectoryInstructions(sessionId: String) {
        subdirectoryInstructions.clearSession(sessionId)
    }

    /** Clears all cached per-session subdirectory instructions across sessions. */
    fun clearAllSubdirectoryInstructions() {
        subdirectoryInstructions.clearAll()
    }

    /** Closes ONLY this workspace's process manager and providers without disturbing sibling workspaces. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closeError = runCatching { processToolProvider?.close() }.exceptionOrNull()
        val managerError = runCatching { processManager?.close() }.exceptionOrNull()
        if (closeError != null && managerError != null && closeError !== managerError) {
            closeError.addSuppressed(managerError)
        }
    }

    companion object {
        fun create(config: WorkspaceResourcesConfig): WorkspaceResources {
            val guard = WorkspacePathGuard(config.workspaceRoot, protectedRoots = config.protectedRoots)
            val canonicalRoot = guard.canonicalRoot
            val vfsSource = DesktopProjectVfsSource(guard)
            val subdirInstructions = SubdirectoryInstructionsLoader(guard)
            val extraProtected = buildSet {
                config.bothyHome?.let { home ->
                    val normHome = home.toAbsolutePath().normalize()
                    if (!canonicalRoot.startsWith(normHome)) add(normHome)
                }
            }
            val wsProvider = DesktopWorkspaceToolProvider(
                guard,
                config.agentsFallbackMd,
                subdirectoryInstructions = subdirInstructions,
                allowExternalReadOnly = config.allowExternalReadOnly,
                extraExternalProtectedRoots = extraProtected,
            )
            val patchProvider = if (config.enablePatchTool) {
                ApplyPatchToolProvider(
                    pathGuard = guard,
                    onManagedMutations = config.onManagedMutations,
                    onIndeterminateMutation = config.onIndeterminateMutation,
                    subdirectoryInstructions = subdirInstructions,
                )
            } else {
                null
            }
            val (procManager, procProvider) = createProcessPair(config, guard, canonicalRoot)
            return WorkspaceResources(
                workspaceId = config.workspaceId,
                workspaceRoot = canonicalRoot,
                pathGuard = guard,
                vfsSource = vfsSource,
                workspaceToolProvider = wsProvider,
                patchToolProvider = patchProvider,
                processManager = procManager,
                processToolProvider = procProvider,
                subdirectoryInstructions = subdirInstructions,
            )
        }

        private fun createProcessPair(
            config: WorkspaceResourcesConfig,
            guard: WorkspacePathGuard,
            canonicalRoot: Path,
        ): Pair<DesktopProcessManager?, DesktopProcessToolProvider?> {
            if (!config.enableShellTools) return null to null
            val policy = DesktopProcessPolicy(
                workspaceRoot = canonicalRoot,
                allowedParentEnvKeys = config.allowedParentEnvKeys,
                sandboxMode = config.sandboxMode,
                preserveDetachedDaemons = config.preserveDetachedDaemons,
                quickIndexExcludedRoots = config.protectedRoots,
                trackWorkspaceMutationsWithoutCheckpoints = config.trackWorkspaceMutationsWithoutCheckpoints,
            )
            val home = config.bothyHome ?: config.checkpointManager?.bothyHome ?: WorkspaceCheckpointManager.defaultBothyHome()
            val idPrefix = config.processIdPrefix?.takeIf { it.isNotBlank() }
                ?: if (config.workspaceId == PRIMARY_WORKSPACE_ID) "proc" else "proc-${sanitizePrefix(config.workspaceId)}"
            val manager = DesktopProcessManager(
                policy = policy,
                pathGuard = guard,
                idPrefix = idPrefix,
                sandbox = config.sandbox,
                checkpointManager = config.checkpointManager,
                bothyHome = home,
            )
            return manager to DesktopProcessToolProvider(manager)
        }

        const val PRIMARY_WORKSPACE_ID = "primary"

        private fun sanitizePrefix(raw: String): String =
            raw.replace(Regex("[^A-Za-z0-9_-]"), "_").take(16).ifBlank { "ws" }
    }
}
