@file:OptIn(cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class)

package cc.noharry.bothy.desktop.protocol

import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import java.nio.file.Path
import kotlinx.serialization.Serializable

/** Bothy Desktop extension RPC methods registered on canonical `AppServer`'s `ExtensionRpcRouter`. */
object DesktopExtensionMethods {
    val TURN_UNDO: RequestMethod<TurnUndoParams, TurnUndoResult> =
        RequestMethod("turn/undo", TurnUndoParams.serializer(), TurnUndoResult.serializer())
    val CHECKPOINT_LIST: RequestMethod<CheckpointListParams, CheckpointListResult> =
        RequestMethod("checkpoint/list", CheckpointListParams.serializer(), CheckpointListResult.serializer())
    val WORKSPACE_STATUS: RequestMethod<Empty, WorkspaceStatusResult> =
        RequestMethod("workspace/status", Empty.serializer(), WorkspaceStatusResult.serializer())
    val WORKTREE_LIST: RequestMethod<WorktreeListParams, WorktreeListResult> =
        RequestMethod("worktree/list", WorktreeListParams.serializer(), WorktreeListResult.serializer())
    val WORKTREE_DIFF: RequestMethod<WorktreeDiffParams, WorktreeDiffResult> =
        RequestMethod("worktree/diff", WorktreeDiffParams.serializer(), WorktreeDiffResult.serializer())
    val WORKTREE_INTEGRATE: RequestMethod<WorktreeIntegrateParams, WorktreeIntegrateResult> =
        RequestMethod("worktree/integrate", WorktreeIntegrateParams.serializer(), WorktreeIntegrateResult.serializer())
    val WORKTREE_DISCARD: RequestMethod<WorktreeDiscardParams, WorktreeDiscardResult> =
        RequestMethod("worktree/discard", WorktreeDiscardParams.serializer(), WorktreeDiscardResult.serializer())
    val PROVIDERS_LIST: RequestMethod<Empty, DesktopProvidersListResult> =
        RequestMethod("desktop/providers/list", Empty.serializer(), DesktopProvidersListResult.serializer())
    val PROVIDER_DELETE: RequestMethod<DesktopProviderDeleteParams, DesktopProviderDeleteResult> =
        RequestMethod("desktop/providers/delete", DesktopProviderDeleteParams.serializer(), DesktopProviderDeleteResult.serializer())
    val PROCESSES_LIST: RequestMethod<DesktopProcessesListParams, DesktopProcessesListResult> =
        RequestMethod("desktop/processes/list", DesktopProcessesListParams.serializer(), DesktopProcessesListResult.serializer())
    val PROCESS_KILL: RequestMethod<DesktopProcessKillParams, DesktopProcessKillResult> =
        RequestMethod("desktop/processes/kill", DesktopProcessKillParams.serializer(), DesktopProcessKillResult.serializer())
    val SESSION_COMPACT: RequestMethod<DesktopSessionCompactParams, DesktopSessionCompactResult> =
        RequestMethod("desktop/session/compact", DesktopSessionCompactParams.serializer(), DesktopSessionCompactResult.serializer())
    val SKILLS_LIST: RequestMethod<DesktopSkillsListParams, DesktopSkillsListResult> =
        RequestMethod("desktop/skills/list", DesktopSkillsListParams.serializer(), DesktopSkillsListResult.serializer())
}

@Serializable
data class TurnUndoParams(
    val sessionId: String, val turnId: String? = null, val confirmationToken: String? = null,
    val confirmedPaths: List<String> = emptyList(),
)

@Serializable
data class TurnUndoResult(
    val ok: Boolean,
    val turnId: String? = null,
    val restoredFiles: List<String> = emptyList(),
    val deletedFiles: List<String> = emptyList(),
    val conflicts: List<String> = emptyList(),
    val unattributedPaths: List<String> = emptyList(),
    val confirmationToken: String? = null,
    val message: String = "",
)

@Serializable
data class CheckpointListParams(val sessionId: String? = null, val limit: Int = 50)

@Serializable
data class CheckpointSummaryDto(
    val turnId: String,
    val sessionId: String,
    val createdAtEpochMillis: Long,
    val files: List<String>,
    val undone: Boolean = false,
)

@Serializable
data class CheckpointListResult(val checkpoints: List<CheckpointSummaryDto>)

@Serializable
data class WorkspaceStatusResult(
    val workspaceRoot: String,
    val profileId: String,
    val storageDir: String,
    val runtimeVersion: String,
    val mcpServerIds: List<String> = emptyList(),
    val reasoningEffort: String? = null,
    val contextWindowTokens: Long? = null,
    val planMode: Boolean = false,
)

@Serializable
data class WorktreeListParams(val swarmId: String? = null)

@Serializable
data class WorktreeSummaryDto(
    val workspaceId: String, val swarmId: String, val memberId: String, val role: String,
    val baseSha: String, val branch: String? = null, val checkoutPath: String, val state: String,
    val dirty: Boolean = false, val changedFiles: List<String> = emptyList(),
)

@Serializable
data class WorktreeListResult(val worktrees: List<WorktreeSummaryDto> = emptyList())

@Serializable
data class WorktreeDiffParams(val workspaceId: String, val maxBytes: Int = 65_536)

@Serializable
data class WorktreeDiffResult(
    val ok: Boolean, val workspaceId: String, val branch: String? = null, val baseSha: String = "",
    val changedFiles: List<String> = emptyList(), val diff: String = "", val truncated: Boolean = false, val message: String = "",
)

@Serializable
data class WorktreeIntegrateParams(val workspaceId: String, val confirm: Boolean = false)

@Serializable
data class WorktreeIntegrateResult(
    val ok: Boolean, val workspaceId: String, val mergedSha: String? = null, val conflicts: List<String> = emptyList(),
    val requiresConfirmation: Boolean = false, val preserved: Boolean = false, val message: String = "",
)

@Serializable
data class WorktreeDiscardParams(val workspaceId: String, val confirm: Boolean = false)

@Serializable
data class WorktreeDiscardResult(
    val ok: Boolean, val workspaceId: String, val discarded: Boolean = false,
    val requiresConfirmation: Boolean = false, val message: String = "",
)

@Serializable
data class DesktopProviderItemDto(
    val id: String,
    val label: String = "",
    val wire: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val models: List<String> = emptyList(),
    val hasApiKey: Boolean = false,
    val active: Boolean = false,
)

@Serializable
data class DesktopProvidersListResult(
    val activeProviderId: String = "",
    val providers: List<DesktopProviderItemDto> = emptyList(),
)

@Serializable
data class DesktopProviderDeleteParams(val providerId: String)

@Serializable
data class DesktopProviderDeleteResult(
    val deleted: Boolean,
    val activeProviderId: String? = null,
)

@Serializable
data class DesktopProcessesListParams(
    val sessionId: String? = null,
    val includeExited: Boolean = true,
)

@Serializable
data class DesktopProcessItemDto(
    val processId: String,
    val ownerSessionId: String = "",
    val command: String,
    val cwd: String = "",
    val status: String,
    val exitCode: Int? = null,
    val elapsedMs: Long = 0L,
)

@Serializable
data class DesktopProcessesListResult(
    val processes: List<DesktopProcessItemDto> = emptyList(),
)

@Serializable
data class DesktopProcessKillParams(
    val processId: String,
    val sessionId: String? = null,
)

@Serializable
data class DesktopProcessKillResult(
    val ok: Boolean,
    val processId: String,
    val status: String = "",
    val exitCode: Int? = null,
    val terminationVerified: Boolean = false,
    val message: String = "",
)

@Serializable
data class DesktopSessionCompactParams(
    val sessionId: String,
    val instructions: String? = null,
)

@Serializable
data class DesktopSessionCompactResult(
    val ok: Boolean,
    val sessionId: String,
    val compacted: Boolean = false,
    val message: String = "",
)

@Serializable
data class DesktopSkillsListParams(
    val refresh: Boolean = false,
)

@Serializable
data class DesktopSkillItemDto(
    val name: String,
    val description: String,
    val scope: String,
    val path: String,
)

@Serializable
data class DesktopSkillsListResult(
    val skills: List<DesktopSkillItemDto> = emptyList(),
)

data class DesktopMcpHttpConfig(
    val id: String, val url: String, val headers: Map<String, String> = emptyMap(),
    val transport: String? = null, val required: Boolean = false, val trustedAutoApprove: Boolean = false,
) { override fun toString(): String = "DesktopMcpHttpConfig([REDACTED])" }

data class DesktopMcpStdioConfig(
    val id: String, val command: List<String>, val workingDir: Path? = null,
    val env: Map<String, String> = emptyMap(), val allowedParentEnvKeys: Set<String> = emptySet(),
    val required: Boolean = false, val trustedAutoApprove: Boolean = false,
) { override fun toString(): String = "DesktopMcpStdioConfig([REDACTED])" }

data class DesktopConfigOverrides(
    val workspaceDir: Path? = null, val storageDir: Path? = null, val protocol: String? = null,
    val model: String? = null, val baseUrl: String? = null, val apiKeyEnv: String? = null,
    val approvalPolicy: String? = null, val maxModelRounds: Int? = null, val maxToolCallsPerTurn: Int? = null,
    val maxWallClockMillis: Long? = null, val contextWindowTokens: Long? = null,
    val enableShellTools: Boolean? = null, val enablePatchTool: Boolean? = null,
    val mcpHttpServers: List<DesktopMcpHttpConfig> = emptyList(),
    val mcpStdioServers: List<DesktopMcpStdioConfig> = emptyList(),
    val configFile: Path? = null, val reasoningEffort: String? = null,
    val headless: Boolean = false, val sandboxMode: String? = null,
    val planMode: Boolean? = null,
) {
    override fun toString(): String = "DesktopConfigOverrides([REDACTED])"
}

suspend fun AppClient.undoTurn(
    sessionId: String, turnId: String? = null, confirmationToken: String? = null, confirmedPaths: List<String> = emptyList(),
): TurnUndoResult = request(DesktopExtensionMethods.TURN_UNDO, TurnUndoParams(sessionId, turnId, confirmationToken, confirmedPaths))

suspend fun AppClient.listCheckpoints(sessionId: String? = null, limit: Int = 50): CheckpointListResult =
    request(DesktopExtensionMethods.CHECKPOINT_LIST, CheckpointListParams(sessionId, limit))

suspend fun AppClient.workspaceStatus(): WorkspaceStatusResult =
    request(DesktopExtensionMethods.WORKSPACE_STATUS, Empty)

suspend fun AppClient.listWorktrees(swarmId: String? = null): WorktreeListResult =
    request(DesktopExtensionMethods.WORKTREE_LIST, WorktreeListParams(swarmId))

suspend fun AppClient.diffWorktree(workspaceId: String, maxBytes: Int = 65_536): WorktreeDiffResult =
    request(DesktopExtensionMethods.WORKTREE_DIFF, WorktreeDiffParams(workspaceId, maxBytes))

suspend fun AppClient.integrateWorktree(workspaceId: String, confirm: Boolean = false): WorktreeIntegrateResult =
    request(DesktopExtensionMethods.WORKTREE_INTEGRATE, WorktreeIntegrateParams(workspaceId, confirm))

suspend fun AppClient.discardWorktree(workspaceId: String, confirm: Boolean = false): WorktreeDiscardResult =
    request(DesktopExtensionMethods.WORKTREE_DISCARD, WorktreeDiscardParams(workspaceId, confirm))

suspend fun AppClient.listDesktopProviders(): DesktopProvidersListResult =
    request(DesktopExtensionMethods.PROVIDERS_LIST, Empty)

suspend fun AppClient.deleteDesktopProvider(providerId: String): DesktopProviderDeleteResult =
    request(DesktopExtensionMethods.PROVIDER_DELETE, DesktopProviderDeleteParams(providerId))

suspend fun AppClient.listDesktopProcesses(
    sessionId: String? = null,
    includeExited: Boolean = true,
): DesktopProcessesListResult =
    request(DesktopExtensionMethods.PROCESSES_LIST, DesktopProcessesListParams(sessionId, includeExited))

suspend fun AppClient.killDesktopProcess(
    processId: String,
    sessionId: String? = null,
): DesktopProcessKillResult =
    request(DesktopExtensionMethods.PROCESS_KILL, DesktopProcessKillParams(processId, sessionId))

suspend fun AppClient.compactDesktopSession(
    sessionId: String,
    instructions: String? = null,
): DesktopSessionCompactResult =
    request(DesktopExtensionMethods.SESSION_COMPACT, DesktopSessionCompactParams(sessionId, instructions))

suspend fun AppClient.listDesktopSkills(
    refresh: Boolean = false,
): DesktopSkillsListResult =
    request(DesktopExtensionMethods.SKILLS_LIST, DesktopSkillsListParams(refresh))
