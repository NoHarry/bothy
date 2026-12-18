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
