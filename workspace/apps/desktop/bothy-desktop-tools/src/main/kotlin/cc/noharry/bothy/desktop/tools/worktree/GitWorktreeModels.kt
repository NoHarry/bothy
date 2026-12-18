package cc.noharry.bothy.desktop.tools.worktree

import java.nio.file.Path
import kotlinx.serialization.Serializable

/** Role determining whether a swarm worktree owns a writer branch or a detached verifier checkout. */
@Serializable
enum class WorktreeRole {
    WRITER,
    VERIFIER,
}

/** Lifecycle state persisted in `worktree-meta.json`. */
@Serializable
enum class WorktreeState {
    ACTIVE,
    MERGED,
    CONFLICTED,
    DISCARDED,
}

/** Stable machine-readable error codes emitted by [GitWorktreeBackend]. */
object WorktreeErrorCodes {
    const val NOT_A_GIT_REPO = "NOT_A_GIT_REPO"
    const val INVALID_WORKTREE_ROOT = "INVALID_WORKTREE_ROOT"
    const val INVALID_IDENTIFIER = "INVALID_IDENTIFIER"
    const val WORKTREE_ALREADY_EXISTS = "WORKTREE_ALREADY_EXISTS"
    const val WORKTREE_NOT_FOUND = "WORKTREE_NOT_FOUND"
    const val VERIFIER_NOT_INTEGRATABLE = "VERIFIER_NOT_INTEGRATABLE"
    const val PRIMARY_DIRTY = "PRIMARY_DIRTY"
    const val CHECKOUT_DIRTY = "CHECKOUT_DIRTY"
    const val ALREADY_DISCARDED = "ALREADY_DISCARDED"
    const val GIT_COMMAND_FAILED = "GIT_COMMAND_FAILED"
}

/** Typed exception raised for unrecoverable worktree precondition or git failures. */
class WorktreeException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Durable metadata persisted at `<memberDir>/worktree-meta.json` beside `<memberDir>/checkout/`. */
@Serializable
data class WorktreeMetadata(
    val workspaceId: String,
    val swarmId: String,
    val memberId: String,
    val role: WorktreeRole,
    val baseSha: String,
    val branch: String? = null,
    val checkoutPath: String,
    val state: WorktreeState = WorktreeState.ACTIVE,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
    val conflictFiles: List<String> = emptyList(),
    val conflictSummary: String? = null,
    val mergedSha: String? = null,
)

/** One `.worktreeinclude` rule or candidate file rejected by safety rules. */
data class SkippedIncludeEntry(
    val pattern: String,
    val reason: String,
)

/** Summary of files copied or rejected from `.worktreeinclude` during provisioning. */
data class WorktreeIncludeReport(
    val copied: List<String> = emptyList(),
    val skipped: List<SkippedIncludeEntry> = emptyList(),
)

/** Result of provisioning one isolated swarm git worktree. */
data class ProvisionedWorktree(
    val metadata: WorktreeMetadata,
    val checkoutDir: Path,
    val includeReport: WorktreeIncludeReport,
)

/** Live status combining persisted [WorktreeMetadata] with current git working-tree inspection. */
data class WorktreeStatus(
    val metadata: WorktreeMetadata,
    val checkoutExists: Boolean,
    val dirty: Boolean,
    val changedFiles: List<String>,
)

/** Unified diff and changed-file summary of a worktree relative to its pinned [baseSha]. */
data class WorktreeDiff(
    val workspaceId: String,
    val branch: String?,
    val baseSha: String,
    val changedFiles: List<String>,
    val stat: String,
    val diff: String,
    val truncated: Boolean,
)

/** Outcome of integrating a writer worktree back into the primary checkout. */
sealed class WorktreeIntegrateOutcome {
    data class Merged(
        val metadata: WorktreeMetadata,
        val mergedSha: String,
        val message: String,
    ) : WorktreeIntegrateOutcome()

    data class Conflicted(
        val metadata: WorktreeMetadata,
        val conflicts: List<String>,
        val message: String,
    ) : WorktreeIntegrateOutcome()

    data class Rejected(
        val workspaceId: String,
        val code: String,
        val message: String,
    ) : WorktreeIntegrateOutcome()
}

/** Outcome of discarding a swarm worktree and its temporary branch. */
sealed class WorktreeDiscardOutcome {
    data class Discarded(
        val metadata: WorktreeMetadata,
        val message: String,
    ) : WorktreeDiscardOutcome()

    data class RequiresForce(
        val metadata: WorktreeMetadata,
        val dirty: Boolean,
        val unmerged: Boolean,
        val changedFiles: List<String>,
        val message: String,
    ) : WorktreeDiscardOutcome()

    data class NotFound(
        val workspaceId: String,
        val message: String,
    ) : WorktreeDiscardOutcome()
}
