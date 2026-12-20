package cc.noharry.bothy.desktop.tools

import cc.noharry.bothy.desktop.tools.fs.ManagedFileMutation
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointStore
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.process.DesktopProcessManager
import cc.noharry.bothy.desktop.tools.process.DesktopProcessPolicy
import cc.noharry.agent.spi.SandboxMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat

/**
 * Plan A Wave 1 checkpoint & guard regression suite verifying the 3-table SQLite schema,
 * crash-safe UNDOING/BLOCKED barriers, conflict checks, unattributed confirmation token pinning,
 * guarded undo rollback, headless zero-scan, and filesystem-semantic symlink containment.
 */
class W1ClosureRegressionsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun isWindows(): Boolean = System.getProperty("os.name").orEmpty().lowercase().contains("win")

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun runSql(dbFile: Path, sql: String) {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath().normalize()}").use { conn ->
            conn.createStatement().use { st -> st.execute(sql) }
        }
    }

    private fun queryLong(dbFile: Path, sql: String): Long {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath().normalize()}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    assertTrue(rs.next())
                    return rs.getLong(1)
                }
            }
        }
    }

    private fun queryString(dbFile: Path, sql: String): String {
        DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath().normalize()}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    assertTrue(rs.next())
                    return rs.getString(1)
                }
            }
        }
    }

    private fun writeManaged(
        mgr: WorkspaceCheckpointManager,
        baseline: WorkspaceCheckpointManager.TurnBaseline,
        ws: Path,
        rel: String,
        content: String,
    ) {
        val target = ws.resolve(rel)
        val beforeExisted = Files.exists(target)
        val beforeBytes = if (beforeExisted) Files.readAllBytes(target) else null
        val beforePerms = if (beforeExisted && !isWindows()) {
            PosixFilePermissions.toString(Files.getPosixFilePermissions(target))
        } else null
        target.parent?.let { Files.createDirectories(it) }
        val afterBytes = content.toByteArray(StandardCharsets.UTF_8)
        Files.write(target, afterBytes)
        val afterPerms = if (!isWindows()) PosixFilePermissions.toString(Files.getPosixFilePermissions(target)) else null
        mgr.recordManagedMutation(
            baseline,
            ManagedFileMutation(
                path = rel,
                beforeExisted = beforeExisted,
                beforeSha256 = beforeBytes?.let(::sha256),
                beforePermissions = beforePerms,
                beforeBytes = beforeBytes,
                afterExisted = true,
                afterSha256 = sha256(afterBytes),
                afterPermissions = afterPerms,
            ),
        )
    }

    @Test
    fun schemaHasThreeApplicationTablesAndPreimageDedupWithAtomicOrphanGc() {
        val ws = temp.newFolder("ws-schema").toPath()
        val cpRoot = temp.newFolder("cp-schema").toPath()
        val home = temp.newFolder("home-schema").toPath()
        Files.writeString(ws.resolve("a.txt"), "shared-preimage")
        Files.writeString(ws.resolve("b.txt"), "shared-preimage")

        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)
        val b1 = mgr.beginTurn("th-1", "t-1")
        writeManaged(mgr, b1, ws, "a.txt", "a-v2")
        assertNotNull(mgr.commitTurn(b1))

        val b2 = mgr.beginTurn("th-2", "t-2")
        writeManaged(mgr, b2, ws, "b.txt", "b-v2")
        assertNotNull(mgr.commitTurn(b2))

        val db = mgr.store.dbFile
        assertEquals(1L, queryLong(db, "PRAGMA user_version"))
        assertEquals(
            3L,
            queryLong(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
            ),
        )
        assertEquals(1L, queryLong(db, "SELECT COUNT(*) FROM checkpoint_blobs"))
        assertEquals(2L, queryLong(db, "SELECT COUNT(*) FROM checkpoints"))

        // Purge th-1 keeps shared blob; purge th-2 sweeps orphan blob in the same tx.
        mgr.purgeThreadCheckpoints("th-1")
        assertEquals(1L, queryLong(db, "SELECT COUNT(*) FROM checkpoint_blobs"))
        mgr.purgeThreadCheckpoints("th-2")
        assertEquals(0L, queryLong(db, "SELECT COUNT(*) FROM checkpoints"))
        assertEquals(0L, queryLong(db, "SELECT COUNT(*) FROM checkpoint_files"))
        assertEquals(0L, queryLong(db, "SELECT COUNT(*) FROM checkpoint_blobs"))
    }

    @Test
    fun interruptedUndoingAndBlockedBarriersRefuseAutoRetryAndSilentFallthrough() {
        val ws = temp.newFolder("ws-barrier").toPath()
        val cpRoot = temp.newFolder("cp-barrier").toPath()
        val home = temp.newFolder("home-barrier").toPath()
        Files.writeString(ws.resolve("a.txt"), "v0")
        Files.writeString(ws.resolve("b.txt"), "v0")

        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)
        val b1 = mgr.beginTurn("th-1", "t-1")
        writeManaged(mgr, b1, ws, "a.txt", "v1")
        val cp1 = checkNotNull(mgr.commitTurn(b1))

        val b2 = mgr.beginTurn("th-1", "t-2")
        writeManaged(mgr, b2, ws, "b.txt", "v1")
        val cp2 = checkNotNull(mgr.commitTurn(b2))

        // Simulate crash mid-undo on t-2 (status left as UNDOING).
        runSql(mgr.store.dbFile, "UPDATE checkpoints SET status = 'UNDOING' WHERE seq = ${cp2.workspaceSeq}")

        val retryT2 = mgr.undoTurn("th-1", "t-2")
        assertFalse("Interrupted UNDOING checkpoint must refuse automatic retry", retryT2.ok)

        val implicitUndo = mgr.undoTurn("th-1")
        assertFalse("Implicit undo must refuse to skip over UNDOING checkpoint", implicitUndo.ok)

        val earlierT1 = mgr.undoTurn("th-1", cp1.turnId)
        assertFalse("Explicit undo of earlier turn must refuse while later UNDOING barrier exists", earlierT1.ok)

        // Transition t-2 to BLOCKED: still refuses silent fall-through to t-1.
        runSql(mgr.store.dbFile, "UPDATE checkpoints SET status = 'BLOCKED', reason = 'manual-block' WHERE seq = ${cp2.workspaceSeq}")
        assertFalse("Implicit undo must refuse to skip over BLOCKED barrier", mgr.undoTurn("th-1").ok)
        assertFalse("Explicit undo of earlier turn must refuse over later BLOCKED barrier", mgr.undoTurn("th-1", cp1.turnId).ok)
        assertEquals("v1", Files.readString(ws.resolve("a.txt")))
    }

    @Test
    fun unattributedConfirmationRequiresPinnedTurnIdAndToken() {
        val ws = temp.newFolder("ws-unattr").toPath()
        val cpRoot = temp.newFolder("cp-unattr").toPath()
        val home = temp.newFolder("home-unattr").toPath()
        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)

        val b1 = mgr.beginTurn("th-u", "t-u1")
        Files.writeString(ws.resolve("shell-created.txt"), "from-shell")
        mgr.recordShellActivity("th-u")
        val cp = checkNotNull(mgr.commitTurn(b1))

        val initial = mgr.undoTurn("th-u")
        assertFalse("Unattributed shell edit must require explicit confirmation", initial.ok)
        assertEquals(listOf("shell-created.txt"), initial.unattributedPaths)
        val token = checkNotNull(initial.confirmationToken)

        // Wrong token or omitted turnId must be rejected.
        assertFalse(
            mgr.undoTurn("th-u", turnId = null, confirmedUnattributedPaths = setOf("shell-created.txt"), confirmedCheckpointToken = token).ok,
        )
        assertFalse(
            mgr.undoTurn("th-u", turnId = cp.turnId, confirmedUnattributedPaths = setOf("shell-created.txt"), confirmedCheckpointToken = "wrong-token").ok,
        )

        // Exact turnId + pinned token succeeds.
        val confirmed = mgr.undoTurn(
            threadId = "th-u",
            turnId = cp.turnId,
            confirmedUnattributedPaths = setOf("shell-created.txt"),
            confirmedCheckpointToken = token,
        )
        assertTrue("Pinned unattributed confirmation must succeed: ${confirmed.message}", confirmed.ok)
        assertFalse(Files.exists(ws.resolve("shell-created.txt")))
    }

    @Test
    fun partialUndoFailureRollsBackRestoredFilesAndRecoversStatusToReady() {
        if (isWindows()) return
        val ws = temp.newFolder("ws-rb").toPath()
        val cpRoot = temp.newFolder("cp-rb").toPath()
        val home = temp.newFolder("home-rb").toPath()
        val roDir = Files.createDirectories(ws.resolve("z-locked"))
        Files.writeString(ws.resolve("a.txt"), "a-before")
        Files.writeString(roDir.resolve("b.txt"), "b-before")

        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)
        val b = mgr.beginTurn("th-rb", "t-rb")
        writeManaged(mgr, b, ws, "a.txt", "a-after")
        writeManaged(mgr, b, ws, "z-locked/b.txt", "b-after")
        val cp = checkNotNull(mgr.commitTurn(b))

        // Lock z-locked directory read-only so applying the 2nd file (z-locked/b.txt) fails after a.txt was restored!
        Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            val failed = mgr.undoTurn("th-rb", cp.turnId)
            assertFalse("Undo must fail when second file cannot be replaced", failed.ok)
            assertEquals("a.txt must be rolled back to a-after cleanly", "a-after", Files.readString(ws.resolve("a.txt")))
            assertEquals("READY", queryString(mgr.store.dbFile, "SELECT status FROM checkpoints WHERE seq = ${cp.workspaceSeq}"))
        } finally {
            Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("rwx------"))
        }

        // After permissions are restored, retry succeeds cleanly.
        val retried = mgr.undoTurn("th-rb", cp.turnId)
        assertTrue("Retry after clean rollback must succeed: ${retried.message}", retried.ok)
        assertEquals("a-before", Files.readString(ws.resolve("a.txt")))
        assertEquals("b-before", Files.readString(roDir.resolve("b.txt")))
    }

    @Test
    fun overlappingTurnsBlockClosedManagerRejectsAndHeadlessDoesZeroScan() = runBlocking {
        val ws = temp.newFolder("ws-overlap").toPath()
        val cpRoot = temp.newFolder("cp-overlap").toPath()
        val home = temp.newFolder("home-overlap").toPath()
        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)

        val b1 = mgr.beginTurn("th-a", "t-a")
        val b2 = mgr.beginTurn("th-b", "t-b")
        writeManaged(mgr, b1, ws, "a.txt", "1")
        writeManaged(mgr, b2, ws, "b.txt", "2")
        assertNull("Overlapped turn B must commit as BLOCKED", mgr.commitTurn(b2))
        assertNull("Overlapped turn A must commit as BLOCKED", mgr.commitTurn(b1))
        assertEquals(2L, queryLong(mgr.store.dbFile, "SELECT COUNT(*) FROM checkpoints WHERE status = 'BLOCKED'"))

        mgr.close()
        assertTrue(runCatching { mgr.beginTurn("th-c", "t-c") }.isFailure)
        assertFalse(mgr.undoTurn("th-a").ok)

        // Headless DesktopProcessManager performs zero workspace scan and creates zero checkpoints.db.
        val wsHeadless = temp.newFolder("ws-headless").toPath()
        val homeHeadless = temp.newFolder("home-headless").toPath()
        val procMgr = DesktopProcessManager(
            policy = DesktopProcessPolicy(workspaceRoot = wsHeadless, sandboxMode = SandboxMode.OFF),
            pathGuard = WorkspacePathGuard(wsHeadless),
            checkpointManager = null,
        )
        try {
            procMgr.openConversation("s-headless")
            val snap = procMgr.execCommand("s-headless", "echo hi > out.txt", yieldMillis = 3_000L)
            assertEquals("exited", snap.status)
            assertNull("Headless process manager must skip workspace scan (workspaceMutated=null)", snap.workspaceMutated)
            assertFalse(Files.exists(WorkspaceCheckpointStore(wsHeadless.toRealPath(), homeHeadless).dbFile))
        } finally {
            procMgr.close()
        }
    }

    @Test
    fun pathGuardRejectsSymlinkParentTraversalIntoProtectedRootsBeforeDirectoryCreation() {
        if (isWindows()) return
        val parent = temp.newFolder("guard-parent").toPath()
        val storage = Files.createDirectories(parent.resolve("storage"))
        val deep = Files.createDirectories(storage.resolve("nested"))
        val alias = parent.resolve("alias")
        Files.createSymbolicLink(alias, deep)

        // Lexical alias/../escaped-ws looks outside storage after naive Path.normalize(),
        // but filesystem semantics resolve alias -> storage/nested, then .. -> storage!
        val candidate = alias.resolve("../escaped-ws")
        val resolved = WorkspacePathGuard.resolvePathWithFilesystemSemantics(candidate)
        assertEquals(storage.toRealPath().resolve("escaped-ws"), resolved.second)

        val err = runCatching {
            WorkspacePathGuard(
                root = candidate,
                protectedRoots = setOf(storage.toRealPath()),
            )
        }.exceptionOrNull()
        assertNotNull("WorkspacePathGuard must reject symlink-traversal workspace inside protectedRoots", err)
        assertFalse("Rejected workspace dir must NOT be created inside protected storage", Files.exists(storage.resolve("escaped-ws")))
    }

    @Test
    fun attributionRequiresBaselineContinuityAndRejectsIncompleteBaselineUnconditionally() = runBlocking {
        val ws = temp.newFolder("ws-cont").toPath()
        val cpRoot = temp.newFolder("cp-cont").toPath()
        val home = temp.newFolder("home-cont").toPath()
        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)

        // P0: File created externally mid-turn and then modified by edit_file (with NO shell) MUST commit as unattributed!
        val b1 = mgr.beginTurn("th-c", "t-c1")
        Files.writeString(ws.resolve("external.txt"), "user-draft")
        writeManaged(mgr, b1, ws, "external.txt", "agent-tweak")
        val cp1 = checkNotNull(mgr.commitTurn(b1))
        assertFalse("Externally created file edited mid-turn must be unattributed", cp1.files.single { it.path == "external.txt" }.attributed)
        assertFalse("Automatic undo must refuse to delete externally created file", mgr.undoTurn("th-c").ok)
        assertTrue(Files.exists(ws.resolve("external.txt")))

        // P1 #1: validateTarget exception fails closed and never bypasses validation.
        val wsVal = temp.newFolder("ws-val").toPath()
        val mgrVal = WorkspaceCheckpointManager(WorkspacePathGuard(wsVal), temp.newFolder("cp-val").toPath(), bothyHome = home)
        val bVal = mgrVal.beginTurn("th-v", "t-v1")
        writeManaged(mgrVal, bVal, wsVal, "v.txt", "ok")
        assertNotNull(mgrVal.commitTurn(bVal))
        val lookupErr = mgrVal.undoTurn("th-v") { error("session log unavailable") }
        assertFalse("Lookup failure inside validateTarget must fail closed", lookupErr.ok)
        assertTrue(Files.exists(wsVal.resolve("v.txt")))

        // P1 #2: Deleting an uncaptured 3rd file under maxTrackedFiles=2 MUST reject incomplete baseline unconditionally.
        val wsInc = temp.newFolder("ws-inc").toPath()
        Files.writeString(wsInc.resolve("a.txt"), "a")
        Files.writeString(wsInc.resolve("b.txt"), "b")
        Files.writeString(wsInc.resolve("c.txt"), "c")
        val mgrInc = WorkspaceCheckpointManager(WorkspacePathGuard(wsInc), temp.newFolder("cp-inc").toPath(), maxTrackedFiles = 2, bothyHome = home)
        val bInc = mgrInc.beginTurn("th-inc", "t-inc")
        // Delete one of the 3 files (likely the uncaptured one) and modify another so after has only 2 files!
        val allNames = listOf("a.txt", "b.txt", "c.txt")
        val uncaptured = allNames.first { it !in bInc.entries }
        val captured = allNames.first { it in bInc.entries }
        Files.delete(wsInc.resolve(uncaptured))
        writeManaged(mgrInc, bInc, wsInc, captured, "modified")
        assertNull("Incomplete baseline must unconditionally block partial READY checkpoint", mgrInc.commitTurn(bInc))
        assertEquals("BLOCKED", queryString(mgrInc.store.dbFile, "SELECT status FROM checkpoints WHERE turn_id = 't-inc'"))

        // P1 #3: Headless turn hold AND background shell writer hold block concurrent undo on same workspace/BOTHY_HOME!
        val wsLock = temp.newFolder("ws-lock").toPath()
        val mgrLock = WorkspaceCheckpointManager(WorkspacePathGuard(wsLock), temp.newFolder("cp-lock").toPath(), bothyHome = home)
        val bLk = mgrLock.beginTurn("th-lk", "t-lk")
        writeManaged(mgrLock, bLk, wsLock, "x.txt", "1")
        assertNotNull(mgrLock.commitTurn(bLk))

        WorkspaceCheckpointManager.acquireWorkspaceTurnHold(wsLock.toRealPath(), home).use {
            assertFalse("Active headless turn hold must block concurrent undo", mgrLock.undoTurn("th-lk").ok)
        }
        val bgProc = DesktopProcessManager(
            policy = DesktopProcessPolicy(workspaceRoot = wsLock, sandboxMode = SandboxMode.OFF),
            pathGuard = WorkspacePathGuard(wsLock),
            checkpointManager = null,
            bothyHome = home,
        )
        try {
            bgProc.openConversation("s-bg")
            val snap = bgProc.execCommand("s-bg", "sleep 10", yieldMillis = 80L)
            assertEquals("running", snap.status)
            assertFalse("Active background shell writer must block concurrent undo", mgrLock.undoTurn("th-lk").ok)
            bgProc.kill("s-bg", snap.sessionId)
        } finally {
            bgProc.close()
        }
        assertTrue("Once background writer terminates, undo must succeed cleanly", mgrLock.undoTurn("th-lk").ok)
    }

    @Test
    fun concurrentReadOnlyAndIsolatedChildTurnsDoNotTaintParentCheckpoint() {
        val ws = temp.newFolder("ws-ro-subagent").toPath()
        val isolatedWs = temp.newFolder("ws-isolated-wt").toPath()
        val cpRoot = temp.newFolder("cp-ro-subagent").toPath()
        val home = temp.newFolder("home-ro-subagent").toPath()
        Files.writeString(ws.resolve("app.kt"), "v1")
        Files.writeString(isolatedWs.resolve("app.kt"), "wt-v1")

        val mgr = WorkspaceCheckpointManager(WorkspacePathGuard(ws), cpRoot, bothyHome = home)
        val parent1 = mgr.beginTurn("parent", "t-p1")
        writeManaged(mgr, parent1, ws, "app.kt", "v2")
        // Read-only child turn (default readOnly=false) runs and finishes without mutating while parent is active.
        val childRo = mgr.beginTurn("child-explorer", "t-c1")
        assertNull("Read-only child must not emit a checkpoint or BLOCKED row", mgr.commitTurn(childRo))
        // Non-interactive turn hold that closes before parent commits also does not taint parent.
        WorkspaceCheckpointManager.acquireWorkspaceTurnHold(ws.toRealPath(), home).use { }
        // Concurrent turn on an isolated worktree root never shares primary workspace lock state.
        val wtMgr = WorkspaceCheckpointManager(WorkspacePathGuard(isolatedWs), temp.newFolder("cp-wt").toPath(), bothyHome = home)
        val wtTurn = wtMgr.beginTurn("worker-wt", "t-wt1")
        writeManaged(wtMgr, wtTurn, isolatedWs, "app.kt", "wt-v2")
        assertNotNull(wtMgr.commitTurn(wtTurn))

        val cp1 = mgr.commitTurn(parent1)
        assertNotNull("Parent checkpoint must remain READY despite read-only & isolated children", cp1)
        assertTrue("Parent turn must undo cleanly", mgr.undoTurn("parent", cp1!!.turnId).ok)
        assertEquals("v1", Files.readString(ws.resolve("app.kt")))

        // Explicit readOnly=true child still active during parent commit must NOT taint parent checkpoint.
        val parent2 = mgr.beginTurn("parent", "t-p2")
        val stillActiveRo = mgr.beginTurn("child-reviewer", "t-c2", readOnly = true)
        writeManaged(mgr, parent2, ws, "app.kt", "v3")
        val cp2 = mgr.commitTurn(parent2)
        assertNotNull("Explicit readOnly child must not taint parent even while still active", cp2)
        assertNull(mgr.commitTurn(stillActiveRo))
        assertTrue("Parent turn must undo cleanly after readOnly child finishes", mgr.undoTurn("parent", cp2!!.turnId).ok)
        assertEquals("v1", Files.readString(ws.resolve("app.kt")))
    }
}
