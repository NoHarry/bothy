package cc.noharry.bothy.desktop.tools.worktree

import java.nio.file.Files
import java.nio.file.Path

/**
 * Isolated Git worktree backend for multi-agent swarm execution.
 *
 * Places every worktree strictly outside both the primary checkout and session storage under:
 * `$bothyHome/worktrees/<repo-id>/<swarm-id>/<member-id>/` with durable `worktree-meta.json`
 * beside the `checkout/` directory so worktrees survive process restarts without dirtying git.
 */
class GitWorktreeBackend(
    primaryWorkspaceRoot: Path,
    bothyHome: Path,
    storageDir: Path? = null,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    val primaryRoot: Path = GitWorktreeSupport.canonicalPath(primaryWorkspaceRoot)
    val bothyHomeRoot: Path = GitWorktreeSupport.canonicalPath(bothyHome)
    private val storageRoot: Path? = storageDir?.let(GitWorktreeSupport::canonicalPath)
    val repoId: String = GitWorktreeSupport.buildRepoId(primaryRoot)
    val worktreesRepoRoot: Path = bothyHomeRoot.resolve("worktrees").resolve(repoId).normalize()

    private val repoLock = Any()

    init {
        validateRootPlacement()
    }

    /** True when [primaryRoot] is itself the top-level Git work tree with a valid `HEAD` commit. */
    fun isGitRepository(): Boolean {
        val top = GitWorktreeProcess.run(primaryRoot, "rev-parse", "--show-toplevel")
        if (top.exitCode != 0 || top.stdout.trim().isBlank()) return false
        val topPath = GitWorktreeSupport.canonicalPath(Path.of(top.stdout.trim()))
        if (topPath != primaryRoot) return false
        val head = GitWorktreeProcess.run(primaryRoot, "rev-parse", "--verify", "HEAD")
        return head.exitCode == 0 && head.stdout.trim().isNotBlank()
    }

    /** Provisions one isolated worktree pinned to primary `HEAD` and persists `worktree-meta.json`. */
    fun provision(swarmId: String, memberId: String, role: WorktreeRole): ProvisionedWorktree = synchronized(repoLock) {
        validateRootPlacement()
        GitWorktreeSupport.validateIdentifier("swarmId", swarmId)
        GitWorktreeSupport.validateIdentifier("memberId", memberId)
        val baseSha = requireGitHeadSha()
        val memberDir = worktreesRepoRoot.resolve(swarmId).resolve(memberId).normalize()
        val checkoutDir = memberDir.resolve(CHECKOUT_DIR_NAME)
        val metaFile = memberDir.resolve(META_FILE_NAME)
        prepareMemberDir(memberDir, checkoutDir, metaFile)
        val branch = if (role == WorktreeRole.WRITER) "bothy-swarm/$swarmId/$memberId" else null
        createGitWorktree(checkoutDir, branch, baseSha)
        val includeReport = WorktreeIncludeCopier.copyAllowed(primaryRoot, checkoutDir)
        val now = nowMillis()
        val canonicalCheckout = GitWorktreeSupport.canonicalPath(checkoutDir)
        val metadata = WorktreeMetadata(
            workspaceId = workspaceIdFor(swarmId, memberId),
            swarmId = swarmId,
            memberId = memberId,
            role = role,
            baseSha = baseSha,
            branch = branch,
            checkoutPath = canonicalCheckout.toString(),
            state = WorktreeState.ACTIVE,
            createdAtEpochMillis = now,
            updatedAtEpochMillis = now,
        )
        GitWorktreeSupport.writeMetadataAtomically(metaFile, metadata)
        ProvisionedWorktree(metadata = metadata, checkoutDir = canonicalCheckout, includeReport = includeReport)
    }

    /** Lists all persisted worktrees for this repository (optionally scoped to [swarmId]). */
    fun listPersisted(swarmId: String? = null): List<WorktreeStatus> {
        if (swarmId != null) GitWorktreeSupport.validateIdentifier("swarmId", swarmId)
        val scanRoot = if (swarmId != null) worktreesRepoRoot.resolve(swarmId) else worktreesRepoRoot
        if (!Files.isDirectory(scanRoot)) return emptyList()
        val depth = if (swarmId != null) 2 else 3
        return GitWorktreeSupport.findMetadataFiles(scanRoot, META_FILE_NAME, depth, CHECKOUT_DIR_NAME)
            .map { file -> inspectStatusFailClosed(GitWorktreeSupport.readMetadata(file)) }
            .sortedWith(compareBy<WorktreeStatus> { it.metadata.swarmId }.thenBy { it.metadata.memberId })
    }

    /** Loads one persisted worktree status by [workspaceId], surviving process restarts. */
    fun findByWorkspaceId(workspaceId: String): WorktreeStatus? =
        findMetaEntry(workspaceId)?.let { (_, meta) -> inspectStatusFailClosed(meta) }

    /** Computes changed files, diff stat, and bounded unified diff relative to pinned `baseSha`. */
    fun diff(workspaceId: String, maxBytes: Int = DEFAULT_DIFF_MAX_BYTES): WorktreeDiff {
        val (_, meta) = findMetaEntry(workspaceId) ?: throw WorktreeException(
            code = WorktreeErrorCodes.WORKTREE_NOT_FOUND,
            message = "Unknown worktree workspaceId: $workspaceId",
        )
        val checkoutDir = Path.of(meta.checkoutPath)
        GitWorktreeSupport.inspectCheckoutStrict(checkoutDir)
        val changedFiles = GitWorktreeSupport.collectChangedFilesStrict(checkoutDir, meta.baseSha)
        val stat = GitWorktreeProcess.runRequired(checkoutDir, "diff", "--stat", meta.baseSha).trimEnd()
        val rawDiff = GitWorktreeSupport.buildCombinedDiffStrict(checkoutDir, meta.baseSha)
        val (bounded, truncated) = GitWorktreeSupport.truncateUtf8(rawDiff, maxBytes.coerceAtLeast(0))
        return WorktreeDiff(
            workspaceId = meta.workspaceId,
            branch = meta.branch,
            baseSha = meta.baseSha,
            changedFiles = changedFiles,
            stat = stat,
            diff = bounded,
            truncated = truncated,
        )
    }

    /** Integrates the verified checkout commit SHA into primary, failing closed on any git error. */
    fun integrate(workspaceId: String, commitMessage: String? = null): WorktreeIntegrateOutcome = synchronized(repoLock) {
        val entry = findMetaEntry(workspaceId) ?: return@synchronized WorktreeIntegrateOutcome.Rejected(
            workspaceId = workspaceId,
            code = WorktreeErrorCodes.WORKTREE_NOT_FOUND,
            message = "Unknown worktree workspaceId: $workspaceId",
        )
        val (metaFile, meta) = entry
        try {
            val preflightRejection = validateIntegratePreconditions(meta)
            if (preflightRejection != null) return@synchronized preflightRejection
            val checkoutDir = Path.of(meta.checkoutPath)
            val verifiedSha = prepareAndVerifyCheckoutCommit(checkoutDir, meta, commitMessage)
            mergeVerifiedCommit(metaFile, meta, verifiedSha, commitMessage)
        } catch (ex: WorktreeException) {
            WorktreeIntegrateOutcome.Rejected(meta.workspaceId, ex.code, ex.message ?: "Git inspection failed.")
        }
    }

    /** Discards a worktree and branch, failing closed if missing, dirty, unmerged, locked, or uninspectable. */
    fun discard(workspaceId: String, forceDirty: Boolean = false): WorktreeDiscardOutcome = synchronized(repoLock) {
        val entry = findMetaEntry(workspaceId) ?: return@synchronized WorktreeDiscardOutcome.NotFound(
            workspaceId = workspaceId,
            message = "Unknown worktree workspaceId: $workspaceId",
        )
        val (metaFile, meta) = entry
        if (meta.state == WorktreeState.DISCARDED) {
            return@synchronized WorktreeDiscardOutcome.Discarded(meta, "Worktree ${meta.workspaceId} already discarded.")
        }
        if (!forceDirty) {
            val guard = evaluateDiscardSafety(meta)
            if (guard != null) return@synchronized guard
        }
        cleanupWorktreeAndBranch(meta, forceDirty)
        val updated = meta.copy(state = WorktreeState.DISCARDED, updatedAtEpochMillis = nowMillis())
        GitWorktreeSupport.writeMetadataAtomically(metaFile, updated)
        WorktreeDiscardOutcome.Discarded(updated, "Discarded worktree ${meta.workspaceId}.")
    }

    private fun validateIntegratePreconditions(meta: WorktreeMetadata): WorktreeIntegrateOutcome.Rejected? {
        if (meta.state == WorktreeState.DISCARDED) {
            return WorktreeIntegrateOutcome.Rejected(meta.workspaceId, WorktreeErrorCodes.ALREADY_DISCARDED, "Worktree already discarded.")
        }
        if (meta.role == WorktreeRole.VERIFIER || meta.branch == null) {
            return WorktreeIntegrateOutcome.Rejected(
                meta.workspaceId,
                WorktreeErrorCodes.VERIFIER_NOT_INTEGRATABLE,
                "Verifier worktrees use detached HEAD and cannot be integrated.",
            )
        }
        if (!Files.isDirectory(Path.of(meta.checkoutPath))) {
            return WorktreeIntegrateOutcome.Rejected(meta.workspaceId, WorktreeErrorCodes.WORKTREE_NOT_FOUND, "Worktree checkout missing.")
        }
        requireGitHeadSha()
        if (GitWorktreeSupport.listPorcelainPathsStrict(primaryRoot).isNotEmpty()) {
            return WorktreeIntegrateOutcome.Rejected(
                meta.workspaceId,
                WorktreeErrorCodes.PRIMARY_DIRTY,
                "Primary checkout has uncommitted changes; commit or stash before integrating.",
            )
        }
        return null
    }

    private fun prepareAndVerifyCheckoutCommit(checkoutDir: Path, meta: WorktreeMetadata, commitMessage: String?): String {
        val before = GitWorktreeSupport.inspectCheckoutStrict(checkoutDir)
        if (before.dirtyPaths.isNotEmpty()) {
            GitWorktreeProcess.runRequired(checkoutDir, "add", "-A")
            val msg = commitMessage?.takeIf { it.isNotBlank() } ?: "bothy-swarm(${meta.swarmId}/${meta.memberId}): worktree changes"
            GitWorktreeProcess.runRequired(
                checkoutDir,
                "-c", "user.name=Bothy",
                "-c", "user.email=bothy@local",
                "commit", "-m", msg,
            )
        }
        val verified = GitWorktreeSupport.inspectCheckoutStrict(checkoutDir)
        if (verified.dirtyPaths.isNotEmpty()) {
            throw WorktreeException(
                WorktreeErrorCodes.CHECKOUT_DIRTY,
                "Worktree checkout still has uncommitted changes: ${verified.dirtyPaths.joinToString(", ")}",
            )
        }
        return verified.headSha
    }

    private fun mergeVerifiedCommit(
        metaFile: Path,
        meta: WorktreeMetadata,
        verifiedSha: String,
        commitMessage: String?,
    ): WorktreeIntegrateOutcome {
        val primaryHead = requireGitHeadSha()
        if (GitWorktreeSupport.isAncestorStrict(primaryRoot, verifiedSha, primaryHead)) {
            val updated = meta.copy(state = WorktreeState.MERGED, mergedSha = primaryHead, conflictFiles = emptyList(), conflictSummary = null, updatedAtEpochMillis = nowMillis())
            GitWorktreeSupport.writeMetadataAtomically(metaFile, updated)
            return WorktreeIntegrateOutcome.Merged(updated, primaryHead, "Commit $verifiedSha is already reachable from primary HEAD $primaryHead.")
        }
        val mergeMsg = commitMessage?.takeIf { it.isNotBlank() } ?: "Merge swarm worktree ${meta.swarmId}/${meta.memberId}"
        val mergeResult = GitWorktreeProcess.run(
            primaryRoot,
            "-c", "user.name=Bothy",
            "-c", "user.email=bothy@local",
            "merge", "--no-ff", "--no-edit", "-m", mergeMsg, verifiedSha,
        )
        if (mergeResult.exitCode == 0) {
            val mergedSha = requireGitHeadSha()
            if (!GitWorktreeSupport.isAncestorStrict(primaryRoot, verifiedSha, mergedSha)) {
                throw WorktreeException(
                    WorktreeErrorCodes.GIT_COMMAND_FAILED,
                    "Post-merge reachability verification failed: $verifiedSha is not an ancestor of $mergedSha.",
                )
            }
            val updated = meta.copy(state = WorktreeState.MERGED, mergedSha = mergedSha, conflictFiles = emptyList(), conflictSummary = null, updatedAtEpochMillis = nowMillis())
            GitWorktreeSupport.writeMetadataAtomically(metaFile, updated)
            return WorktreeIntegrateOutcome.Merged(updated, mergedSha, "Merged verified commit $verifiedSha into primary workspace at $mergedSha.")
        }
        return handleMergeConflict(metaFile, meta, verifiedSha, mergeResult)
    }

    private fun handleMergeConflict(
        metaFile: Path,
        meta: WorktreeMetadata,
        verifiedSha: String,
        mergeResult: GitCommandResult,
    ): WorktreeIntegrateOutcome.Conflicted {
        val conflicts = GitWorktreeProcess.run(primaryRoot, "diff", "--name-only", "--diff-filter=U")
            .stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().toList()
        GitWorktreeProcess.run(primaryRoot, "merge", "--abort")
        val detail = mergeResult.stderr.trim().ifBlank { mergeResult.stdout.trim() }.ifBlank { "Merge conflict on $verifiedSha" }
        val summary = "Merge conflict integrating $verifiedSha (${conflicts.joinToString(", ").ifBlank { "see git output" }}): $detail"
        val updated = meta.copy(state = WorktreeState.CONFLICTED, conflictFiles = conflicts, conflictSummary = summary, updatedAtEpochMillis = nowMillis())
        GitWorktreeSupport.writeMetadataAtomically(metaFile, updated)
        return WorktreeIntegrateOutcome.Conflicted(updated, conflicts, summary)
    }

    private fun evaluateDiscardSafety(meta: WorktreeMetadata): WorktreeDiscardOutcome.RequiresForce? {
        val checkoutDir = Path.of(meta.checkoutPath)
        if (!Files.isDirectory(checkoutDir)) {
            return WorktreeDiscardOutcome.RequiresForce(
                metadata = meta,
                dirty = false,
                unmerged = true,
                changedFiles = emptyList(),
                message = "Checkout directory is missing; unmerged reachability cannot be verified without force.",
            )
        }
        return try {
            val primaryHead = requireGitHeadSha()
            val inspection = GitWorktreeSupport.inspectCheckoutStrict(checkoutDir)
            val dirty = inspection.dirtyPaths.isNotEmpty()
            val checkoutUnmerged = !GitWorktreeSupport.isAncestorStrict(primaryRoot, inspection.headSha, primaryHead)
            val changedFiles = GitWorktreeSupport.collectChangedFilesStrict(checkoutDir, meta.baseSha)
            val branchUnmerged = isBranchRefUnmergedStrict(meta, primaryHead)
            val unmerged = checkoutUnmerged || branchUnmerged || meta.state == WorktreeState.CONFLICTED
            if (dirty || unmerged) {
                WorktreeDiscardOutcome.RequiresForce(
                    metadata = meta,
                    dirty = dirty,
                    unmerged = unmerged,
                    changedFiles = changedFiles,
                    message = "Worktree ${meta.workspaceId} has uncommitted or unmerged changes; confirm with forceDirty=true to discard.",
                )
            } else {
                null
            }
        } catch (ex: WorktreeException) {
            WorktreeDiscardOutcome.RequiresForce(
                metadata = meta,
                dirty = true,
                unmerged = true,
                changedFiles = emptyList(),
                message = "Git inspection failed for ${meta.workspaceId} (${ex.message}); confirm with forceDirty=true to discard.",
            )
        }
    }

    private fun isBranchRefUnmergedStrict(meta: WorktreeMetadata, primaryHead: String): Boolean {
        val branch = meta.branch ?: return false
        val refCheck = GitWorktreeProcess.run(primaryRoot, "show-ref", "--verify", "--quiet", "refs/heads/$branch")
        if (refCheck.exitCode == 1) return false
        if (refCheck.exitCode != 0) {
            throw WorktreeException(WorktreeErrorCodes.GIT_COMMAND_FAILED, "git show-ref failed for $branch: ${refCheck.stderr.trim()}")
        }
        val branchSha = GitWorktreeProcess.runRequired(primaryRoot, "rev-parse", "--verify", "refs/heads/$branch").trim()
        return !GitWorktreeSupport.isAncestorStrict(primaryRoot, branchSha, primaryHead)
    }

    private fun cleanupWorktreeAndBranch(meta: WorktreeMetadata, forceDirty: Boolean) {
        val checkoutDir = Path.of(meta.checkoutPath)
        if (!Files.exists(checkoutDir) && GitWorktreeSupport.isWorktreeLocked(primaryRoot, checkoutDir)) {
            throw WorktreeException(WorktreeErrorCodes.GIT_COMMAND_FAILED, "Cannot discard locked missing worktree: $checkoutDir")
        }
        val args = if (forceDirty) {
            arrayOf("worktree", "remove", "--force", checkoutDir.toString())
        } else {
            arrayOf("worktree", "remove", checkoutDir.toString())
        }
        GitWorktreeProcess.runRequired(primaryRoot, *args)
        val branch = meta.branch ?: return
        val exists = GitWorktreeProcess.run(primaryRoot, "show-ref", "--verify", "--quiet", "refs/heads/$branch")
        if (exists.exitCode == 0) {
            GitWorktreeProcess.runRequired(primaryRoot, "branch", "-D", branch)
        }
    }

    private fun prepareMemberDir(memberDir: Path, checkoutDir: Path, metaFile: Path) {
        if (Files.exists(checkoutDir)) {
            throw WorktreeException(WorktreeErrorCodes.WORKTREE_ALREADY_EXISTS, "Worktree checkout already exists: $checkoutDir")
        }
        if (Files.exists(metaFile) && GitWorktreeSupport.readMetadata(metaFile).state != WorktreeState.DISCARDED) {
            throw WorktreeException(WorktreeErrorCodes.WORKTREE_ALREADY_EXISTS, "Active worktree metadata already exists: $metaFile")
        }
        Files.createDirectories(memberDir)
    }

    private fun createGitWorktree(checkoutDir: Path, branch: String?, baseSha: String) {
        if (branch != null) {
            GitWorktreeProcess.runRequired(primaryRoot, "worktree", "add", "-b", branch, checkoutDir.toString(), baseSha)
        } else {
            GitWorktreeProcess.runRequired(primaryRoot, "worktree", "add", "--detach", checkoutDir.toString(), baseSha)
        }
    }

    private fun inspectStatusFailClosed(meta: WorktreeMetadata): WorktreeStatus {
        val checkoutDir = Path.of(meta.checkoutPath)
        if (!Files.isDirectory(checkoutDir)) {
            val missingDirty = meta.state != WorktreeState.DISCARDED
            return WorktreeStatus(metadata = meta, checkoutExists = false, dirty = missingDirty, changedFiles = emptyList())
        }
        return try {
            val inspection = GitWorktreeSupport.inspectCheckoutStrict(checkoutDir)
            val changed = GitWorktreeSupport.collectChangedFilesStrict(checkoutDir, meta.baseSha)
            WorktreeStatus(metadata = meta, checkoutExists = true, dirty = inspection.dirtyPaths.isNotEmpty(), changedFiles = changed)
        } catch (_: WorktreeException) {
            WorktreeStatus(metadata = meta, checkoutExists = true, dirty = true, changedFiles = emptyList())
        }
    }

    private fun findMetaEntry(workspaceId: String): Pair<Path, WorktreeMetadata>? {
        if (!Files.isDirectory(worktreesRepoRoot)) return null
        return GitWorktreeSupport.findMetadataFiles(worktreesRepoRoot, META_FILE_NAME, 3, CHECKOUT_DIR_NAME)
            .map { file -> file to GitWorktreeSupport.readMetadata(file) }
            .firstOrNull { (_, meta) -> meta.workspaceId == workspaceId }
    }

    private fun validateRootPlacement() {
        if (GitWorktreeSupport.pathsOverlap(worktreesRepoRoot, primaryRoot)) {
            throw WorktreeException(
                code = WorktreeErrorCodes.INVALID_WORKTREE_ROOT,
                message = "Worktree root $worktreesRepoRoot must be outside primary checkout $primaryRoot",
            )
        }
        val storage = storageRoot ?: return
        if (GitWorktreeSupport.pathsOverlap(worktreesRepoRoot, storage)) {
            throw WorktreeException(
                code = WorktreeErrorCodes.INVALID_WORKTREE_ROOT,
                message = "Worktree root $worktreesRepoRoot must be outside session storage $storage",
            )
        }
    }

    private fun requireGitHeadSha(): String {
        if (!isGitRepository()) {
            throw WorktreeException(
                code = WorktreeErrorCodes.NOT_A_GIT_REPO,
                message = "Workspace is not a Git repository with an initial commit: $primaryRoot",
            )
        }
        return GitWorktreeProcess.runRequired(primaryRoot, "rev-parse", "--verify", "HEAD").trim()
    }

    companion object {
        const val META_FILE_NAME = "worktree-meta.json"
        const val CHECKOUT_DIR_NAME = "checkout"
        const val DEFAULT_DIFF_MAX_BYTES = 65_536

        fun workspaceIdFor(swarmId: String, memberId: String): String = "$swarmId:$memberId"
    }
}
