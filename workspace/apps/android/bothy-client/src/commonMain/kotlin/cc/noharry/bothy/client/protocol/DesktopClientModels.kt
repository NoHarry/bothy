package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.serialization.Serializable

/** Protocol v3 feature flag advertised by hosts supporting structured `swarm/launch`. */
const val FEATURE_SWARM_LAUNCH_V1: String = "swarm.launch.v1"

/** Optional Desktop extension RPC methods exposed by `bothy-desktop-server`. */
object DesktopClientMethods {
    val SWARM_LAUNCH: RequestMethod<DesktopSwarmLaunchParams, DesktopSwarmLaunchResult> =
        RequestMethod("swarm/launch", DesktopSwarmLaunchParams.serializer(), DesktopSwarmLaunchResult.serializer())
    val TURN_UNDO: RequestMethod<TurnUndoParams, TurnUndoResult> =
        RequestMethod("turn/undo", TurnUndoParams.serializer(), TurnUndoResult.serializer())
    val CHECKPOINT_LIST: RequestMethod<CheckpointListParams, CheckpointListResult> =
        RequestMethod("checkpoint/list", CheckpointListParams.serializer(), CheckpointListResult.serializer())
    val WORKSPACE_STATUS: RequestMethod<Empty, WorkspaceStatusDto> =
        RequestMethod("workspace/status", Empty.serializer(), WorkspaceStatusDto.serializer())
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
}

@Serializable
data class TurnUndoParams(
    val sessionId: String,
    val turnId: String? = null,
    val confirmationToken: String? = null,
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
data class CheckpointListParams(
    val sessionId: String? = null,
    val limit: Int = 50,
)

@Serializable
data class CheckpointSummaryDto(
    val turnId: String,
    val sessionId: String,
    val createdAtEpochMillis: Long,
    val files: List<String> = emptyList(),
    val undone: Boolean = false,
)

@Serializable
data class CheckpointListResult(
    val checkpoints: List<CheckpointSummaryDto> = emptyList(),
)

@Serializable
data class WorkspaceStatusDto(
    val workspaceRoot: String = "",
    val profileId: String = "",
    val storageDir: String = "",
    val runtimeVersion: String = "",
    val mcpServerIds: List<String> = emptyList(),
    val reasoningEffort: String? = null,
    val contextWindowTokens: Long? = null,
    val planMode: Boolean = false,
)

@Serializable
data class WorktreeListParams(
    val swarmId: String? = null,
)

@Serializable
data class WorktreeSummaryDto(
    val workspaceId: String,
    val swarmId: String,
    val memberId: String,
    val role: String,
    val baseSha: String,
    val branch: String? = null,
    val checkoutPath: String,
    val state: String,
    val dirty: Boolean = false,
    val changedFiles: List<String> = emptyList(),
)

@Serializable
data class WorktreeListResult(
    val worktrees: List<WorktreeSummaryDto> = emptyList(),
)

@Serializable
data class WorktreeDiffParams(
    val workspaceId: String,
    val maxBytes: Int = 65_536,
)

@Serializable
data class WorktreeDiffResult(
    val ok: Boolean,
    val workspaceId: String,
    val branch: String? = null,
    val baseSha: String = "",
    val changedFiles: List<String> = emptyList(),
    val diff: String = "",
    val truncated: Boolean = false,
    val message: String = "",
)

@Serializable
data class WorktreeIntegrateParams(
    val workspaceId: String,
    val confirm: Boolean = false,
)

@Serializable
data class WorktreeIntegrateResult(
    val ok: Boolean,
    val workspaceId: String,
    val mergedSha: String? = null,
    val conflicts: List<String> = emptyList(),
    val requiresConfirmation: Boolean = false,
    val preserved: Boolean = false,
    val message: String = "",
)

@Serializable
data class WorktreeDiscardParams(
    val workspaceId: String,
    val confirm: Boolean = false,
)

@Serializable
data class WorktreeDiscardResult(
    val ok: Boolean,
    val workspaceId: String,
    val discarded: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val message: String = "",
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
data class DesktopProviderDeleteParams(
    val providerId: String,
)

@Serializable
data class DesktopProviderDeleteResult(
    val deleted: Boolean,
    val activeProviderId: String? = null,
)

@Serializable
data class DesktopSwarmLaunchMemberSpecDto(
    val name: String,
    val preset: String = "WORKER",
    val brief: String,
    val displayName: String? = null,
    val workspaceId: String? = null,
    val modelAlias: String? = null,
)

@Serializable
data class DesktopSwarmLaunchParams(
    val sessionId: String,
    val task: String,
    val members: List<DesktopSwarmLaunchMemberSpecDto> = emptyList(),
    val requestId: String? = null,
    val approvalMode: ApprovalMode? = null,
    val maxRounds: Int? = null,
    val deadlineMillis: Long? = null,
    val interactive: Boolean? = null,
    val maxToolCallsPerTurn: Int? = null,
    val reasoningEffort: String? = null,
)

@Serializable
data class DesktopSwarmLaunchResult(
    val sessionId: String,
    val treeId: String,
    val turnId: String,
    val configRevision: Long = 0L,
    val launchedMemberIds: List<String> = emptyList(),
)
