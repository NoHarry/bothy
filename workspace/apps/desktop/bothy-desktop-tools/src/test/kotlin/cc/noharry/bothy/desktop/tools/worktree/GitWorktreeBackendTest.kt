package cc.noharry.bothy.desktop.tools.worktree

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GitWorktreeBackendTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun parallelWritersDiffMergeFirstAndPreserveConflictOnSecond() {
        val (repo, bothyHome, storage) = createRepoFixture("shared.txt" to "base line\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val alpha = backend.provision("swarm-1", "alpha", WorktreeRole.WRITER)
        val beta = backend.provision("swarm-1", "beta", WorktreeRole.WRITER)
        assertWorktreeOutsidePrimaryAndStorage(alpha.checkoutDir, repo, storage, bothyHome)
        assertEquals("bothy-swarm/swarm-1/alpha", alpha.metadata.branch)
        assertEquals("bothy-swarm/swarm-1/beta", beta.metadata.branch)
        assertEquals(alpha.metadata.baseSha, beta.metadata.baseSha)

        Files.writeString(alpha.checkoutDir.resolve("shared.txt"), "alpha line\n")
        Files.writeString(alpha.checkoutDir.resolve("alpha-only.txt"), "new from alpha\n")
        Files.writeString(beta.checkoutDir.resolve("shared.txt"), "beta line\n")

        val alphaDiff = backend.diff(alpha.metadata.workspaceId)
        assertTrue(alphaDiff.changedFiles.containsAll(listOf("shared.txt", "alpha-only.txt")))
        assertTrue(alphaDiff.diff.contains("alpha line") && alphaDiff.diff.contains("new from alpha"))

        val merged = backend.integrate(alpha.metadata.workspaceId) as WorktreeIntegrateOutcome.Merged
        assertEquals(WorktreeState.MERGED, merged.metadata.state)
        assertEquals("alpha line\n", Files.readString(repo.resolve("shared.txt")))
        assertEquals("new from alpha\n", Files.readString(repo.resolve("alpha-only.txt")))

        val conflicted = backend.integrate(beta.metadata.workspaceId) as WorktreeIntegrateOutcome.Conflicted
        assertEquals(WorktreeState.CONFLICTED, conflicted.metadata.state)
        assertTrue(conflicted.conflicts.contains("shared.txt"))
        assertTrue(gitOut(repo, "status", "--porcelain=v1").isBlank())
        assertEquals("alpha line\n", Files.readString(repo.resolve("shared.txt")))
        assertEquals("beta line\n", Files.readString(beta.checkoutDir.resolve("shared.txt")))
    }

    @Test
    fun verifierUsesDetachedHeadAndRejectsIntegrate() {
        val (repo, bothyHome, storage) = createRepoFixture("app.txt" to "v1\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val verifier = backend.provision("swarm-v", "checker", WorktreeRole.VERIFIER)

        assertNull(verifier.metadata.branch)
        assertEquals(WorktreeRole.VERIFIER, verifier.metadata.role)
        assertEquals("HEAD", gitOut(verifier.checkoutDir, "rev-parse", "--abbrev-ref", "HEAD").trim())

        val outcome = backend.integrate(verifier.metadata.workspaceId)
        assertTrue(outcome is WorktreeIntegrateOutcome.Rejected)
        assertEquals(WorktreeErrorCodes.VERIFIER_NOT_INTEGRATABLE, (outcome as WorktreeIntegrateOutcome.Rejected).code)
    }

    @Test
    fun worktreeIncludeCopiesAllowlistedAndRejectsSecretsTraversalAndSymlinks() {
        val (repo, bothyHome, storage) = createRepoFixture(
            ".gitignore" to "local.cfg\n.env\n.env.local\ncerts/\nsecrets/\nlinks/\n",
            ".worktreeinclude" to listOf(
                "local.cfg",
                "certs/public.txt",
                ".env",
                ".env.local",
                "certs/private.key",
                "certs/server.pem",
                "secrets/api-credentials.json",
                "../outside.txt",
                ".git/config",
                "links/escape.txt",
            ).joinToString("\n") + "\n",
        )
        populateIncludeTestFiles(repo)
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val provisioned = backend.provision("swarm-inc", "w1", WorktreeRole.WRITER)

        assertEquals("ok-local\n", Files.readString(provisioned.checkoutDir.resolve("local.cfg")))
        assertEquals("ok-cert-note\n", Files.readString(provisioned.checkoutDir.resolve("certs/public.txt")))
        listOf(".env", ".env.local", "certs/private.key", "certs/server.pem", "secrets/api-credentials.json", "links/escape.txt")
            .forEach { rel -> assertFalse("Must not copy $rel", Files.exists(provisioned.checkoutDir.resolve(rel))) }
        val skippedPatterns = provisioned.includeReport.skipped.map { it.pattern }.toSet()
        assertTrue(skippedPatterns.containsAll(listOf(".env", ".env.local", "certs/private.key", "certs/server.pem", "../outside.txt", ".git/config")))
        assertTrue(skippedPatterns.contains("links/escape.txt"))
    }

    @Test
    fun rejectsNonGitDirectoryWithNotAGitRepo() {
        val nonGitDir = temp.newFolder("plain-dir").toPath()
        val bothyHome = temp.newFolder("bothy-home-nongit").toPath()
        val backend = GitWorktreeBackend(nonGitDir, bothyHome)

        assertFalse(backend.isGitRepository())
        val ex = assertWorktreeException { backend.provision("s1", "m1", WorktreeRole.WRITER) }
        assertEquals(WorktreeErrorCodes.NOT_A_GIT_REPO, ex.code)
    }

    @Test
    fun rejectsWorktreeRootInsidePrimaryOrStorage() {
        val (repo, bothyHome, _) = createRepoFixture("readme.md" to "hi\n")
        val insidePrimaryEx = assertWorktreeException {
            GitWorktreeBackend(repo, repo.resolve(".bothy-bad"))
        }
        assertEquals(WorktreeErrorCodes.INVALID_WORKTREE_ROOT, insidePrimaryEx.code)

        val overlappingStorage = bothyHome.resolve("worktrees")
        val insideStorageEx = assertWorktreeException {
            GitWorktreeBackend(repo, bothyHome, storageDir = overlappingStorage)
        }
        assertEquals(WorktreeErrorCodes.INVALID_WORKTREE_ROOT, insideStorageEx.code)
    }

    @Test
    fun persistedMetadataSurvivesRestartAndDiscardRespectsForceDirty() {
        val (repo, bothyHome, storage) = createRepoFixture("file.txt" to "init\n")
        val firstBackend = GitWorktreeBackend(repo, bothyHome, storage)
        val provisioned = firstBackend.provision("s-restart", "worker-1", WorktreeRole.WRITER)
        Files.writeString(provisioned.checkoutDir.resolve("file.txt"), "dirty edit\n")

        val restarted = GitWorktreeBackend(repo, bothyHome, storage)
        val listed = restarted.listPersisted("s-restart")
        assertEquals(1, listed.size)
        assertEquals(provisioned.metadata.workspaceId, listed.single().metadata.workspaceId)
        assertTrue(listed.single().dirty)
        assertTrue(listed.single().changedFiles.contains("file.txt"))

        val blocked = restarted.discard(provisioned.metadata.workspaceId, forceDirty = false)
        assertTrue(blocked is WorktreeDiscardOutcome.RequiresForce)
        assertTrue(Files.isDirectory(provisioned.checkoutDir))

        val discarded = restarted.discard(provisioned.metadata.workspaceId, forceDirty = true)
        assertTrue(discarded is WorktreeDiscardOutcome.Discarded)
        assertFalse(Files.exists(provisioned.checkoutDir))
        assertEquals(WorktreeState.DISCARDED, restarted.findByWorkspaceId(provisioned.metadata.workspaceId)?.metadata?.state)
        assertFalse(gitBranchExists(repo, requireNotNull(provisioned.metadata.branch)))
    }

    @Test
    fun rejectsIntegrateWhenPrimaryCheckoutIsDirty() {
        val (repo, bothyHome, storage) = createRepoFixture("main.txt" to "clean\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val worker = backend.provision("s-dirty", "w1", WorktreeRole.WRITER)
        Files.writeString(worker.checkoutDir.resolve("main.txt"), "worker change\n")
        Files.writeString(repo.resolve("uncommitted.txt"), "dirty primary\n")

        val outcome = backend.integrate(worker.metadata.workspaceId)
        assertTrue(outcome is WorktreeIntegrateOutcome.Rejected)
        assertEquals(WorktreeErrorCodes.PRIMARY_DIRTY, (outcome as WorktreeIntegrateOutcome.Rejected).code)
        assertNotNull(backend.findByWorkspaceId(worker.metadata.workspaceId))
    }

    @Test
    fun listPersistedIgnoresUserWorktreeMetaJsonInsideCheckout() {
        val (repo, bothyHome, storage) = createRepoFixture(
            "worktree-meta.json" to "{not valid metadata json!}\n",
        )
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val provisioned = backend.provision("swarm-meta", "worker-a", WorktreeRole.WRITER)

        assertTrue(Files.isRegularFile(provisioned.checkoutDir.resolve("worktree-meta.json")))
        val scoped = backend.listPersisted("swarm-meta")
        val all = backend.listPersisted(null)
        assertEquals(1, scoped.size)
        assertEquals(1, all.size)
        assertEquals(provisioned.metadata.workspaceId, scoped.single().metadata.workspaceId)
    }

    @Test
    fun worktreeIncludeRejectsEscapingDestinationSymlinkInsideCheckout() {
        val (repo, bothyHome, storage) = createRepoFixture(
            ".gitignore" to "payload.txt\n",
            ".worktreeinclude" to "payload.txt\n",
        )
        val outsideDir = temp.newFolder("outside-dest-${System.nanoTime()}").toPath()
        val outsideTarget = outsideDir.resolve("victim.txt")
        Files.writeString(outsideTarget, "untouched\n")
        Files.createSymbolicLink(repo.resolve("tracked-link.txt"), outsideTarget)
        gitExec(repo, "add", "tracked-link.txt")
        gitExec(repo, "-c", "user.name=Test", "-c", "user.email=test@local", "commit", "-m", "track symlink")

        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val provisioned = backend.provision("swarm-dst", "w1", WorktreeRole.WRITER)
        Files.writeString(repo.resolve("payload.txt"), "fresh-content\n")
        Files.deleteIfExists(provisioned.checkoutDir.resolve("payload.txt"))
        Files.createSymbolicLink(provisioned.checkoutDir.resolve("payload.txt"), outsideTarget)

        val report = WorktreeIncludeCopier.copyAllowed(repo, provisioned.checkoutDir)
        assertEquals("untouched\n", Files.readString(outsideTarget))
        assertTrue(report.copied.isEmpty())
        assertTrue(report.skipped.any { it.pattern == "payload.txt" && it.reason == "escaping_symlink_rejected" })
    }

    @Test
    fun detachedHeadCommittedNewFileIsRefusedByUnforcedDiscardAndMergedIntoPrimary() {
        val (repo, bothyHome, storage) = createRepoFixture("base.txt" to "base\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val worker = backend.provision("swarm-det", "w1", WorktreeRole.WRITER)
        commitDetachedFile(worker.checkoutDir, "detached-new.txt", "from detached head\n")

        val blocked = backend.discard(worker.metadata.workspaceId, forceDirty = false) as WorktreeDiscardOutcome.RequiresForce
        assertFalse(blocked.dirty)
        assertTrue(blocked.unmerged)
        assertTrue(Files.isDirectory(worker.checkoutDir))

        val merged = backend.integrate(worker.metadata.workspaceId) as WorktreeIntegrateOutcome.Merged
        assertEquals(WorktreeState.MERGED, merged.metadata.state)
        assertEquals("from detached head\n", Files.readString(repo.resolve("detached-new.txt")))

        val discarded = backend.discard(worker.metadata.workspaceId, forceDirty = false)
        assertTrue(discarded is WorktreeDiscardOutcome.Discarded)
    }

    @Test
    fun detachedHeadUncommittedNewFileIsMergedIntoPrimaryViaVerifiedSha() {
        val (repo, bothyHome, storage) = createRepoFixture("base.txt" to "base\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val worker = backend.provision("swarm-det-dirty", "w1", WorktreeRole.WRITER)

        gitExec(worker.checkoutDir, "checkout", "--detach")
        Files.writeString(worker.checkoutDir.resolve("detached-untracked.txt"), "untracked on detach\n")

        val blocked = backend.discard(worker.metadata.workspaceId, forceDirty = false) as WorktreeDiscardOutcome.RequiresForce
        assertTrue(blocked.dirty)

        val merged = backend.integrate(worker.metadata.workspaceId) as WorktreeIntegrateOutcome.Merged
        assertEquals(WorktreeState.MERGED, merged.metadata.state)
        assertEquals("untracked on detach\n", Files.readString(repo.resolve("detached-untracked.txt")))
    }

    @Test
    fun gitInspectionFailureFailsClosedAcrossIntegrateDiscardDiffAndStatus() {
        val (repo, bothyHome, storage) = createRepoFixture("base.txt" to "base\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val worker = backend.provision("swarm-corrupt", "w1", WorktreeRole.WRITER)

        Files.writeString(worker.checkoutDir.resolve(".git"), "gitdir: /nonexistent/broken-worktree-gitdir\n")

        assertTrue(requireNotNull(backend.findByWorkspaceId(worker.metadata.workspaceId)).dirty)
        val diffEx = assertWorktreeException { backend.diff(worker.metadata.workspaceId) }
        assertEquals(WorktreeErrorCodes.GIT_COMMAND_FAILED, diffEx.code)

        val integrateOut = backend.integrate(worker.metadata.workspaceId) as WorktreeIntegrateOutcome.Rejected
        assertEquals(WorktreeErrorCodes.GIT_COMMAND_FAILED, integrateOut.code)

        val discardBlocked = backend.discard(worker.metadata.workspaceId, forceDirty = false) as WorktreeDiscardOutcome.RequiresForce
        assertTrue(discardBlocked.dirty && discardBlocked.unmerged)
        assertTrue(Files.isDirectory(worker.checkoutDir))

        val forcedEx = assertWorktreeException { backend.discard(worker.metadata.workspaceId, forceDirty = true) }
        assertEquals(WorktreeErrorCodes.GIT_COMMAND_FAILED, forcedEx.code)
        assertTrue(Files.isDirectory(worker.checkoutDir))
        assertEquals(WorktreeState.ACTIVE, backend.findByWorkspaceId(worker.metadata.workspaceId)?.metadata?.state)
    }

    @Test
    fun lockedCheckoutRefusesDiscardAndPreservesCheckoutIgnoredFileAndMetadata() {
        val (repo, bothyHome, storage) = createRepoFixture(".gitignore" to "local-notes.txt\n", "base.txt" to "base\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val worker = backend.provision("swarm-lock", "w1", WorktreeRole.WRITER)
        val ignoredFile = worker.checkoutDir.resolve("local-notes.txt")
        Files.writeString(ignoredFile, "keep-local-ignored\n")
        gitExec(repo, "worktree", "lock", worker.checkoutDir.toString())

        val ex = assertWorktreeException { backend.discard(worker.metadata.workspaceId, forceDirty = false) }
        assertEquals(WorktreeErrorCodes.GIT_COMMAND_FAILED, ex.code)
        assertTrue(Files.isDirectory(worker.checkoutDir))
        assertEquals("keep-local-ignored\n", Files.readString(ignoredFile))
        assertEquals(WorktreeState.ACTIVE, backend.findByWorkspaceId(worker.metadata.workspaceId)?.metadata?.state)
        assertTrue(gitBranchExists(repo, requireNotNull(worker.metadata.branch)))

        val forcedEx = assertWorktreeException { backend.discard(worker.metadata.workspaceId, forceDirty = true) }
        assertEquals(WorktreeErrorCodes.GIT_COMMAND_FAILED, forcedEx.code)
        assertEquals("keep-local-ignored\n", Files.readString(ignoredFile))
    }

    @Test
    fun temporarilyMovedCheckoutRefusesUnforcedDiscardWithoutPruningAndRestoresIntact() {
        val (repo, bothyHome, storage) = createRepoFixture("base.txt" to "base\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val worker = backend.provision("swarm-offline", "w1", WorktreeRole.WRITER)
        commitDetachedFile(worker.checkoutDir, "offline-work.txt", "unmerged offline commit\n")

        val offlinePath = temp.root.toPath().resolve("offline-checkout-${System.nanoTime()}")
        Files.move(worker.checkoutDir, offlinePath)

        val blocked = backend.discard(worker.metadata.workspaceId, forceDirty = false) as WorktreeDiscardOutcome.RequiresForce
        assertTrue(blocked.unmerged)
        assertTrue(requireNotNull(backend.findByWorkspaceId(worker.metadata.workspaceId)).dirty)
        assertTrue(gitOut(repo, "worktree", "list", "--porcelain").contains(worker.checkoutDir.toString()))

        Files.move(offlinePath, worker.checkoutDir)
        val merged = backend.integrate(worker.metadata.workspaceId) as WorktreeIntegrateOutcome.Merged
        assertEquals(WorktreeState.MERGED, merged.metadata.state)
        assertEquals("unmerged offline commit\n", Files.readString(repo.resolve("offline-work.txt")))
    }

    @Test
    fun forceDiscardMissingCheckoutRemovesOnlyTargetAndPreservesSiblingOfflineWorktree() {
        val (repo, bothyHome, storage) = createRepoFixture("base.txt" to "base\n")
        val backend = GitWorktreeBackend(repo, bothyHome, storage)
        val workerA = backend.provision("swarm-two-off", "worker-a", WorktreeRole.WRITER)
        val workerB = backend.provision("swarm-two-off", "worker-b", WorktreeRole.WRITER)
        commitDetachedFile(workerA.checkoutDir, "a-only.txt", "from A\n")
        commitDetachedFile(workerB.checkoutDir, "b-only.txt", "from B\n")

        val offlineA = temp.root.toPath().resolve("offline-a-${System.nanoTime()}")
        val offlineB = temp.root.toPath().resolve("offline-b-${System.nanoTime()}")
        Files.move(workerA.checkoutDir, offlineA)
        Files.move(workerB.checkoutDir, offlineB)

        val discardedA = backend.discard(workerA.metadata.workspaceId, forceDirty = true)
        assertTrue(discardedA is WorktreeDiscardOutcome.Discarded)
        val worktreeList = gitOut(repo, "worktree", "list", "--porcelain")
        assertFalse(worktreeList.contains(workerA.checkoutDir.toString()))
        assertTrue(worktreeList.contains(workerB.checkoutDir.toString()))

        Files.move(offlineB, workerB.checkoutDir)
        assertTrue(gitOut(workerB.checkoutDir, "rev-parse", "--verify", "HEAD").trim().isNotBlank())
        val mergedB = backend.integrate(workerB.metadata.workspaceId) as WorktreeIntegrateOutcome.Merged
        assertEquals(WorktreeState.MERGED, mergedB.metadata.state)
        assertEquals("from B\n", Files.readString(repo.resolve("b-only.txt")))
    }

    private fun commitDetachedFile(checkoutDir: Path, fileName: String, content: String) {
        gitExec(checkoutDir, "checkout", "--detach")
        Files.writeString(checkoutDir.resolve(fileName), content)
        gitExec(checkoutDir, "add", fileName)
        gitExec(checkoutDir, "-c", "user.name=Test", "-c", "user.email=test@local", "commit", "-m", "detached $fileName")
    }

    private fun populateIncludeTestFiles(repo: Path) {
        Files.writeString(repo.resolve("local.cfg"), "ok-local\n")
        Files.createDirectories(repo.resolve("certs"))
        Files.writeString(repo.resolve("certs/public.txt"), "ok-cert-note\n")
        Files.writeString(repo.resolve("certs/private.key"), "PRIVATE-KEY\n")
        Files.writeString(repo.resolve("certs/server.pem"), "PEM-CERT\n")
        Files.writeString(repo.resolve(".env"), "API_KEY=secret\n")
        Files.writeString(repo.resolve(".env.local"), "TOKEN=secret2\n")
        Files.createDirectories(repo.resolve("secrets"))
        Files.writeString(repo.resolve("secrets/api-credentials.json"), "{\"key\":\"secret\"}\n")
        val outside = temp.root.toPath().resolve("outside.txt")
        Files.writeString(outside, "outside-secret\n")
        Files.createDirectories(repo.resolve("links"))
        Files.createSymbolicLink(repo.resolve("links/escape.txt"), outside)
    }

    private fun createRepoFixture(vararg initialFiles: Pair<String, String>): Triple<Path, Path, Path> {
        val repo = temp.newFolder("repo-${System.nanoTime()}").toPath()
        val bothyHome = temp.newFolder("bothy-${System.nanoTime()}").toPath()
        val storage = bothyHome.resolve("storage")
        Files.createDirectories(storage)
        gitExec(repo, "init")
        initialFiles.forEach { (rel, content) ->
            val target = repo.resolve(rel)
            Files.createDirectories(target.parent)
            Files.writeString(target, content, StandardCharsets.UTF_8)
        }
        gitExec(repo, "add", "-A")
        gitExec(repo, "-c", "user.name=Test", "-c", "user.email=test@local", "commit", "-m", "init")
        return Triple(repo, bothyHome, storage)
    }

    private fun assertWorktreeOutsidePrimaryAndStorage(checkoutDir: Path, primary: Path, storage: Path, bothyHome: Path) {
        val realCheckout = checkoutDir.toRealPath()
        assertFalse(realCheckout.startsWith(primary.toRealPath()))
        assertFalse(realCheckout.startsWith(storage.toRealPath()))
        assertTrue(realCheckout.startsWith(bothyHome.toRealPath().resolve("worktrees")))
    }

    private fun assertWorktreeException(block: () -> Unit): WorktreeException {
        try { block() } catch (ex: WorktreeException) { return ex }
        throw AssertionError("Expected WorktreeException to be thrown")
    }

    private fun gitExec(dir: Path, vararg args: String) {
        val result = GitWorktreeProcess.run(dir, *args)
        assertEquals("git ${args.joinToString(" ")} failed: ${result.stderr}", 0, result.exitCode)
    }

    private fun gitOut(dir: Path, vararg args: String): String = GitWorktreeProcess.runRequired(dir, *args)

    private fun gitBranchExists(dir: Path, branch: String): Boolean =
        GitWorktreeProcess.run(dir, "show-ref", "--verify", "--quiet", "refs/heads/$branch").exitCode == 0
}
