@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools

import cc.noharry.agent.spi.SandboxCapabilities
import cc.noharry.agent.spi.SandboxMode
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.patch.PatchErrorCodes
import cc.noharry.bothy.desktop.tools.patch.WorkspaceFileEditor
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import cc.noharry.bothy.desktop.tools.process.DesktopProcessManager
import cc.noharry.bothy.desktop.tools.process.DesktopProcessPolicy
import cc.noharry.bothy.desktop.tools.process.DesktopProcessToolProvider
import cc.noharry.bothy.desktop.tools.process.ProcessErrorCodes
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Phase3ToolsCheckpointSandboxTest {
    @get:Rule val temp = TemporaryFolder()

    private val ctx = ToolCallContext(sessionId = "s-phase3", runId = "r-1", requestId = "req-1")

    @Test
    fun writeFileAndEditFileSupportAtomicEditsRevisionConflictsAndAmbiguityDiagnostics() = runBlocking {
        val root = temp.newFolder("ws-edit").toPath()
        val provider = ApplyPatchToolProvider(root)

        val created = provider.callTool(
            "write_file",
            """{"path":"src/app.py","content":"x = 1\ny = 1\n"}""",
            ctx,
        )
        assertTrue(created.success)
        val createdObj = Json.parseToJsonElement(created.resultJson).jsonObject
        assertEquals("created", createdObj["action"]!!.jsonPrimitive.content)
        val rev = createdObj["revision"]!!.jsonPrimitive.content
        assertTrue(Files.readString(root.resolve("src/app.py")) == "x = 1\ny = 1\n")

        // Preserve executable bit on overwrite
        val script = root.resolve("src/app.py")
        runCatching {
            Files.setPosixFilePermissions(
                script,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            )
        }

        // Ambiguous match fails cleanly with line numbers
        val ambig = provider.callTool(
            "edit_file",
            """{"path":"src/app.py","old_string":"1","new_string":"2"}""",
            ctx,
        )
        assertFalse(ambig.success)
        val ambigObj = Json.parseToJsonElement(ambig.resultJson).jsonObject
        assertEquals(WorkspaceFileEditor.EDIT_AMBIGUOUS_MATCH, ambigObj["code"]!!.jsonPrimitive.content)
        assertTrue(ambigObj["message"]!!.jsonPrimitive.content.contains("1, 2"))

        // Unique match with expected_revision succeeds and preserves permissions
        val edited = provider.callTool(
            "edit_file",
            """{"path":"src/app.py","old_string":"y = 1","new_string":"y = 42","expected_revision":"$rev"}""",
            ctx,
        )
        assertTrue(edited.success)
        assertEquals("x = 1\ny = 42\n", Files.readString(script))
        assertTrue(Files.isExecutable(script))

        // Stale revision is rejected
        val stale = provider.callTool(
            "write_file",
            """{"path":"src/app.py","content":"overwrite","expected_revision":"$rev"}""",
            ctx,
        )
        assertFalse(stale.success)
        assertEquals(PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION, Json.parseToJsonElement(stale.resultJson).jsonObject["code"]!!.jsonPrimitive.content)

        // Replace all updates every occurrence
        val all = provider.callTool(
            "edit_file",
            """{"path":"src/app.py","old_string":"=","new_string":"==","replace_all":true}""",
            ctx,
        )
        assertTrue(all.success)
        assertEquals("x == 1\ny == 42\n", Files.readString(script))
    }

    @Test
    fun checkpointTracksShellAndToolMutationsAndRefusesConflictingUndo() = runBlocking {
        val root = temp.newFolder("ws-cp").toPath()
        val cpRoot = temp.newFolder("cp-store").toPath()
        Files.writeString(root.resolve("keep.txt"), "original\n")
        Files.writeString(root.resolve("remove.txt"), "gone soon\n")

        val guard = WorkspacePathGuard(root)
        val checkpoints = WorkspaceCheckpointManager(guard, cpRoot)
        val manager = DesktopProcessManager(
            policy = DesktopProcessPolicy(root, sandboxMode = SandboxMode.OFF),
            pathGuard = guard,
            checkpointManager = checkpoints,
        )

        DesktopProcessToolProvider(manager).use { exec ->
            val baseline = checkpoints.beginTurn(threadId = "th-1", turnId = "turn-1")
            val shellRes = exec.callTool(
                "exec_command",
                """{"command":"printf 'modified\\n' > keep.txt && printf 'new\\n' > added.txt && rm remove.txt"}""",
                ctx,
            )
            assertTrue(shellRes.success)
            val obj = Json.parseToJsonElement(shellRes.resultJson).jsonObject
            assertTrue("Shell write must set workspace_mutated=true", obj["workspace_mutated"]!!.jsonPrimitive.boolean)
            val mutated = obj["mutated_files"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet()
            assertEquals(setOf("added.txt", "keep.txt", "remove.txt"), mutated)

            val cp = checkpoints.commitTurn(baseline)
            assertNotNull(cp)
            assertEquals(3, cp!!.files.size)

            // External edit causes fail-closed undo refusal (even with explicit path confirmation & pinned token)
            val previewBeforeConflict = checkpoints.undoTurn(threadId = "th-1")
            assertFalse("Unconfirmed automatic undo of shell mutations must refuse", previewBeforeConflict.ok)
            val confirmToken = checkNotNull(previewBeforeConflict.confirmationToken)
            Files.writeString(root.resolve("keep.txt"), "manual user edit\n")
            val conflictUndo = checkpoints.undoTurn(
                threadId = "th-1",
                turnId = cp.turnId,
                confirmedUnattributedPaths = setOf("added.txt", "keep.txt", "remove.txt"),
                confirmedCheckpointToken = confirmToken,
            )
            assertFalse(conflictUndo.ok)
            assertTrue(conflictUndo.conflicts.any { it.contains("keep.txt") })

            // Restoring post-turn content: automatic destructive undo of shell-generated mutations MUST refuse without confirmation (P0-1)
            Files.writeString(root.resolve("keep.txt"), "modified\n")
            val autoRefused = checkpoints.undoTurn(threadId = "th-1")
            assertFalse("Unconfirmed automatic undo of shell mutations must refuse", autoRefused.ok)
            assertEquals(listOf("added.txt", "keep.txt", "remove.txt"), autoRefused.unattributedPaths)
            assertTrue("Unconfirmed undo must not delete added.txt", Files.exists(root.resolve("added.txt")))

            // Explicit confirmation pinned to exact turnId & confirmationToken succeeds with full SHA-256 verification
            val okUndo = checkpoints.undoTurn(
                threadId = "th-1",
                turnId = cp.turnId,
                confirmedUnattributedPaths = setOf("added.txt", "keep.txt", "remove.txt"),
                confirmedCheckpointToken = checkNotNull(autoRefused.confirmationToken),
            )
            assertTrue(okUndo.ok)
            assertEquals("original\n", Files.readString(root.resolve("keep.txt")))
            assertEquals("gone soon\n", Files.readString(root.resolve("remove.txt")))
            assertFalse(Files.exists(root.resolve("added.txt")))
        }
    }

    @Test
    fun truncatedShellOutputPreservesTailSummaryAndSandboxStrictModeFailsClosed() = runBlocking {
        val root = temp.newFolder("ws-tail").toPath()
        val manager = DesktopProcessManager(DesktopProcessPolicy(root, sandboxMode = SandboxMode.AUTO))
        DesktopProcessToolProvider(manager).use { exec ->
            val res = exec.callTool(
                "exec_command",
                """{"command":"python3 -c 'print(\"x\"*25000); print(\"FINAL_PYTEST_FAILURE_LINE\")'"}""",
                ctx,
            )
            assertTrue(res.success)
            val obj = Json.parseToJsonElement(res.resultJson).jsonObject
            assertTrue(obj["has_more"]!!.jsonPrimitive.boolean)
            val tail = obj["stdout_tail"]?.jsonPrimitive?.content.orEmpty()
            assertTrue("Truncated output must include tail summary", tail.contains("FINAL_PYTEST_FAILURE_LINE"))
            assertTrue("Serialized output must stay below 24 KiB", res.resultJson.length < 24_000)

            // If Linux bwrap is active on this host, verify real RO root isolation!
            if (obj["sandboxed"]!!.jsonPrimitive.boolean) {
                val escapeDir = temp.newFolder("outside-ro").toPath()
                val probe = exec.callTool(
                    "exec_command",
                    """{"command":"touch '${escapeDir.resolve("pwned")}'"}""",
                    ctx,
                )
                val probeObj = Json.parseToJsonElement(probe.resultJson).jsonObject
                assertFalse("bwrap must block writes outside workspace", probeObj["command_succeeded"]!!.jsonPrimitive.boolean)
                assertFalse(Files.exists(escapeDir.resolve("pwned")))
            }
        }

        // Strict mode fails closed when sandbox backend is unavailable
        val unavailableSandbox = DesktopExecutionSandbox(
            bwrapBinary = null,
            probeOverride = { SandboxCapabilities(available = false, backendName = "bwrap", reason = "test unavailable") },
        )
        val strictManager = DesktopProcessManager(
            policy = DesktopProcessPolicy(root, sandboxMode = SandboxMode.STRICT),
            sandbox = unavailableSandbox,
        )
        DesktopProcessToolProvider(strictManager).use { strictExec ->
            val blocked = strictExec.callTool("exec_command", """{"command":"echo hi"}""", ctx)
            assertFalse(blocked.success)
            val errObj = Json.parseToJsonElement(blocked.resultJson).jsonObject
            assertEquals(ProcessErrorCodes.SANDBOX_UNAVAILABLE, errObj["code"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun checkpointNeverDeletesUncapturedPreExistingFilesOnBudgetOrCountOverflowAndPurgesOnDelete() = runBlocking {
        // P0.1 mandatory regression: workspace exceeds maxTotalTurnSnapshotBytes AND maxFileBytes
        val root = temp.newFolder("ws-p01").toPath()
        val cpRoot = temp.newFolder("cp-p01").toPath()
        Files.writeString(root.resolve("f1.txt"), "A".repeat(400))
        Files.writeString(root.resolve("f2.txt"), "B".repeat(400))
        Files.writeString(root.resolve("f3.txt"), "C".repeat(400)) // exceeds 900B turn budget
        Files.writeString(root.resolve("big.txt"), "D".repeat(2000)) // exceeds 1000B file limit

        val guard = WorkspacePathGuard(root)
        val checkpoints = WorkspaceCheckpointManager(
            pathGuard = guard,
            checkpointRoot = cpRoot,
            maxTrackedFiles = 10,
            maxFileBytes = 1_000L,
            maxTotalTurnSnapshotBytes = 900L,
        )
        // Read-only turn MUST produce zero checkpoint AND zero persisted preimage blobs (Privacy P1)
        val base = checkpoints.beginTurn("th-ro", "t-ro")
        val cp = checkpoints.commitTurn(base)
        assertEquals("Read-only turn over capped workspace must create zero checkpoint", null, cp)
        assertFalse("Read-only turn must not create checkpoints.db", Files.exists(checkpoints.store.dbFile))
        assertFalse("Single-SQLite checkpoints must never create external blobs dir", Files.exists(cpRoot.resolve("blobs")))
        assertTrue(Files.exists(root.resolve("f3.txt")))
        assertTrue(Files.exists(root.resolve("big.txt")))

        // P0.1/Round 8 #12 count overflow (`maxTrackedFiles = 2` with 4 files): refuse partial checkpoint; uncaptured pre-existing files NEVER deleted!
        val countCapped = WorkspaceCheckpointManager(guard, temp.newFolder("cp-count").toPath(), maxTrackedFiles = 2)
        val bCount = countCapped.beginTurn("th-cnt", "t-cnt")
        Files.writeString(root.resolve("f1.txt"), "A-edited")
        val cpCount = countCapped.commitTurn(bCount)
        assertEquals("Truncated workspace scan must refuse to publish misleading partial checkpoint", null, cpCount)
        assertTrue(Files.exists(root.resolve("f3.txt")))
        Files.writeString(root.resolve("f1.txt"), "A".repeat(400))

        // NEW P0: Same-size, same-mtime external content replacement must NOT be clobbered by stale metadata cache!
        val sameMtimePath = root.resolve("f1.txt")
        val t1Base = checkpoints.beginTurn("th-m1", "t-m1")
        writeManaged(checkpoints, t1Base, root, "f1.txt", "X".repeat(400))
        assertNotNull(checkpoints.commitTurn(t1Base))
        val savedMtime = Files.getLastModifiedTime(sameMtimePath)
        Files.writeString(sameMtimePath, "Y".repeat(400))
        Files.setLastModifiedTime(sameMtimePath, savedMtime) // identical size + identical mtime!
        val t2Base = checkpoints.beginTurn("th-m2", "t-m2")
        writeManaged(checkpoints, t2Base, root, "f1.txt", "Z".repeat(400))
        assertNotNull(checkpoints.commitTurn(t2Base))
        assertTrue(checkpoints.undoTurn("th-m2").ok)
        assertEquals("Undo must restore true preimage Y, never stale cached X", "Y".repeat(400), Files.readString(sameMtimePath))

        // P0.2: Overlapping turns even across SEPARATE WorkspaceCheckpointManager instances over the same workspace
        val separateHostCp = WorkspaceCheckpointManager(WorkspacePathGuard(root), temp.newFolder("cp-other").toPath())
        val bA = checkpoints.beginTurn("th-a", "t-a")
        val bB = separateHostCp.beginTurn("th-b", "t-b")
        writeManaged(separateHostCp, bB, root, "f1.txt", "modified-by-b")
        assertEquals("Overlapping turn B on separate host must not commit checkpoint", null, separateHostCp.commitTurn(bB))
        assertEquals("Overlapping turn A on original host must not commit checkpoint", null, checkpoints.commitTurn(bA))

        // Privacy P1 + Preimage-only deduplication + SQLite atomic GC safety (isolated fresh workspace)
        val gcWs = temp.newFolder("ws-gc").toPath()
        val gcGuard = WorkspacePathGuard(gcWs)
        val gcRoot = temp.newFolder("cp-gc").toPath()
        val gcMgr = WorkspaceCheckpointManager(gcGuard, gcRoot)
        val sharedPreimage = "SHARED-PREIMAGE-BYTES-FOR-DEDUP"
        Files.writeString(gcWs.resolve("f1.txt"), sharedPreimage)
        Files.writeString(gcWs.resolve("f2.txt"), sharedPreimage)
        // Adding a brand-new file persists ZERO blobs (preimages only!)
        val bAddOnly = gcMgr.beginTurn("th-add-only", "t-add-only")
        writeManaged(gcMgr, bAddOnly, gcWs, "brand-new.txt", "added-postimage-not-stored")
        assertNotNull(gcMgr.commitTurn(bAddOnly))
        assertEquals("Added-only turn must store zero blobs in checkpoint_blobs", 0L, queryLongSql(gcMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))
        Files.deleteIfExists(gcWs.resolve("brand-new.txt"))
        gcMgr.purgeThreadCheckpoints("th-add-only")

        // Two threads modifying files with the SAME preimage share ONE deduplicated blob in SQLite
        val bClean1 = gcMgr.beginTurn("th-purge", "t-purge-1")
        writeManaged(gcMgr, bClean1, gcWs, "f1.txt", "changed-cleanly-1")
        assertNotNull(gcMgr.commitTurn(bClean1))
        assertEquals("Modified turn must persist exactly 1 preimage blob (no postimage)", 1L, queryLongSql(gcMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))
        val bClean2 = gcMgr.beginTurn("th-keep-shared", "t-keep-shared-1")
        writeManaged(gcMgr, bClean2, gcWs, "f2.txt", "changed-cleanly-2")
        assertNotNull(gcMgr.commitTurn(bClean2))
        assertEquals("Identical preimage across two turns must deduplicate to 1 SQLite blob", 1L, queryLongSql(gcMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))

        // Purging th-purge retains the shared preimage for th-keep-shared; purging th-keep-shared GCs it to 0!
        gcMgr.purgeThreadCheckpoints("th-purge")
        assertTrue(gcMgr.listCheckpoints("th-purge").isEmpty())
        assertEquals("Shared preimage must be retained while th-keep-shared still references it", 1L, queryLongSql(gcMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))
        assertTrue("Surviving thread must still undo cleanly using retained shared preimage", gcMgr.undoTurn("th-keep-shared").ok)
        assertEquals(sharedPreimage, Files.readString(gcWs.resolve("f2.txt")))
        gcMgr.purgeThreadCheckpoints("th-keep-shared")
        assertEquals("Once last referencing turn is purged, SQLite blob GC must remove unreferenced preimage", 0L, queryLongSql(gcMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))

        // P0 #3: Storage directory located INSIDE workspace must NEVER be captured or undone by checkpoints
        val inWsStorage = Files.createDirectories(root.resolve("custom-state"))
        val inWsMgr = WorkspaceCheckpointManager(guard, inWsStorage.resolve("checkpoints"), excludedRoots = setOf(inWsStorage))
        val bStorage = inWsMgr.beginTurn("th-st", "t-st")
        Files.writeString(inWsStorage.resolve("log.db"), "sqlite-live-data")
        assertEquals("Writes inside excluded storage subtree must never be checkpointed", null, inWsMgr.commitTurn(bStorage))

        // P0 #2: Active background shell process suppresses destructive checkpoint attribution
        var bgRunning = true
        val bgMgr = WorkspaceCheckpointManager(guard, temp.newFolder("cp-bg").toPath(), hasExternalActiveProcesses = { bgRunning })
        val bBg = bgMgr.beginTurn("th-bg", "t-bg")
        Files.writeString(root.resolve("f1.txt"), "bg-proc-write")
        assertEquals("Active background process must suppress destructive checkpoint", null, bgMgr.commitTurn(bBg))
        bgRunning = false

        // P1.14: edit_file rejects invalid UTF-8 without silently replacing bytes with U+FFFD
        val badUtf8 = root.resolve("invalid.txt")
        Files.write(badUtf8, byteArrayOf(0x68, 0x69, 0xFF.toByte(), 0xFE.toByte(), 0x0A))
        val editor = ApplyPatchToolProvider(root)
        val err = editor.callTool("edit_file", """{"path":"invalid.txt","old_string":"hi","new_string":"bye"}""", ctx)
        assertFalse(err.success)
        assertEquals(PatchErrorCodes.PATCH_INVALID_UTF8, Json.parseToJsonElement(err.resultJson).jsonObject["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun round3RevisionCodecSymlinkExclusionsCrossHostProcessAndStrictManifestRegressions(): Unit = runBlocking {
        // #8: WorkspacePathGuard.readTextWindow revision token round-trips cleanly with WorkspaceFileEditor.editFile
        val realRoot = temp.newFolder("r3-real-ws").toPath()
        val linkRoot = temp.root.toPath().resolve("r3-link-ws")
        Files.createSymbolicLink(linkRoot, realRoot)
        val guard = WorkspacePathGuard(linkRoot)
        val target = realRoot.resolve("rev.txt")
        Files.writeString(target, "hello world\n")
        val readWin = guard.readTextWindow(target, 0L, 4096)!!
        val rev = checkNotNull(readWin.revision)
        assertTrue("Revision must include 16-char hash: $rev", rev.split(":").size == 3 && rev.split(":")[2].length == 16)
        val editor = cc.noharry.bothy.desktop.tools.patch.WorkspaceFileEditor(guard)
        val editRes = editor.editFile("rev.txt", "world", "bothy", expectedRevision = rev)
        assertEquals(1, editRes.replacements)
        // Same-size + same-mtime tamper MUST be rejected using returned 16-char content-backed revision
        val savedMtime = Files.getLastModifiedTime(target)
        Files.writeString(target, "hello OTHER\n")
        Files.setLastModifiedTime(target, savedMtime)
        val tamperFailed = runCatching { editor.editFile("rev.txt", "bothy", "fail", expectedRevision = editRes.revision) }
        assertTrue("Tampered file with same size+mtime must fail expected_revision", tamperFailed.isFailure)

        // #4: Storage exclusion configured through symlinked workspace root matches real traversal AND blocks undo
        val symlinkStorage = linkRoot.resolve("nested-state")
        val symCpMgr = WorkspaceCheckpointManager(guard, symlinkStorage.resolve("checkpoints"), excludedRoots = setOf(symlinkStorage))
        val bSym = symCpMgr.beginTurn("th-sym", "t-sym")
        Files.createDirectories(symlinkStorage)
        Files.writeString(symlinkStorage.resolve("db.sqlite"), "live-db")
        assertEquals("Storage configured via symlinked workspace must never enter checkpoint", null, symCpMgr.commitTurn(bSym))

        // #3: Active background process wired via hasExternalActiveProcesses blocks checkpointing and undo
        val hostAProcessMgr = DesktopProcessManager(
            policy = DesktopProcessPolicy(workspaceRoot = linkRoot, defaultYieldMillis = 100L),
            pathGuard = WorkspacePathGuard(linkRoot),
        )
        val cpWithProc = WorkspaceCheckpointManager(
            pathGuard = WorkspacePathGuard(linkRoot),
            checkpointRoot = temp.newFolder("r3-hostb-cp").toPath(),
            hasExternalActiveProcesses = { hostAProcessMgr.hasRunningProcesses() },
        )
        val bPre = cpWithProc.beginTurn("th-s", "t-valid")
        writeManaged(cpWithProc, bPre, realRoot, "kept.txt", "v1")
        assertNotNull(cpWithProc.commitTurn(bPre))
        try {
            hostAProcessMgr.openConversation("sess-A")
            val bg = hostAProcessMgr.execCommand("sess-A", "sleep 5", yieldMillis = 100L)
            assertEquals("running", bg.status)
            val bHostB = cpWithProc.beginTurn("th-B", "t-B")
            Files.writeString(realRoot.resolve("from-b.txt"), "data")
            assertEquals("Active workspace process must suppress checkpoint commit", null, cpWithProc.commitTurn(bHostB))
            val undoWhileRunning = cpWithProc.undoTurn("th-s")
            assertFalse("Undo must be refused while workspace process is active", undoWhileRunning.ok)
            hostAProcessMgr.kill("sess-A", bg.sessionId)
        } finally {
            hostAProcessMgr.close()
        }
    }

    @Test
    fun round4LargeFileContentRevisionAndTamperedPreimageFailClosed(): Unit = runBlocking {
        // #9: Files exceeding 2 MiB still get content-backed revision and reject bare metadata-only mtime:size
        val root = temp.newFolder("r4-ws").toPath()
        val guard = WorkspacePathGuard(root)
        val bigFile = root.resolve("big.txt")
        val line = "0123456789abcdef".repeat(64) + "\n"
        Files.writeString(bigFile, line.repeat(2_200)) // > 2.2 MiB
        val bigWin = guard.readTextWindow(bigFile, 0L, 4096)!!
        val bigRev = checkNotNull(bigWin.revision)
        assertEquals("Large >2MiB file must still have 3-part content-backed revision: $bigRev", 3, bigRev.split(":").size)
        val bareMeta = bigRev.substringBeforeLast(":")
        assertFalse("Bare metadata-only revision must be rejected", cc.noharry.bothy.desktop.tools.fs.WorkspaceRevisionCodec.matches(bareMeta, bigWin.modifiedAtMillis, bigWin.totalBytes, "0".repeat(64)))

        // #4 & #10: Corrupted SQLite preimage bytes (digest mismatch) fail undo closed; purge still cleans up atomically!
        val cpRoot = temp.newFolder("r4-cp").toPath()
        val cpMgr = WorkspaceCheckpointManager(guard, cpRoot)
        Files.writeString(root.resolve("k.txt"), "keep-before")
        Files.writeString(root.resolve("d.txt"), "del-before")
        val b1 = cpMgr.beginTurn("th-keep", "t-keep")
        writeManaged(cpMgr, b1, root, "k.txt", "keep-after")
        assertNotNull(cpMgr.commitTurn(b1))
        val b2 = cpMgr.beginTurn("th-del", "t-del")
        writeManaged(cpMgr, b2, root, "d.txt", "del-after")
        val cpDel = checkNotNull(cpMgr.commitTurn(b2))
        val delBeforeSha = checkNotNull(cpDel.files.single().beforeSha256)
        runSql(cpMgr.store.dbFile, "UPDATE checkpoint_blobs SET data = X'DEADBEEF' WHERE hex(sha256) = '${delBeforeSha.uppercase()}'")
        val tamperedUndo = cpMgr.undoTurn("th-del")
        assertFalse("Tampered SQLite preimage bytes must fail undo closed", tamperedUndo.ok)
        assertTrue("Tampered digest refusal must report conflict", tamperedUndo.conflicts.any { it.contains("corrupted", ignoreCase = true) })
        cpMgr.purgeThreadCheckpoints("th-del")
        assertEquals(0, cpMgr.listCheckpoints("th-del").size)
        assertTrue("Unrelated thread th-keep must still undo cleanly", cpMgr.undoTurn("th-keep").ok)
        assertEquals("keep-before", Files.readString(root.resolve("k.txt")))
    }

    @Test
    fun round5SqliteVersionAtomicPurgeAndSingleSnapshotPaging(): Unit = runBlocking {
        // #5 & #9: Verify bundled SQLite engine version (>= 3.53.4 with WAL-reset fix) & schema v1!
        val purgeWs = temp.newFolder("r5-purge-ws").toPath()
        val purgeGuard = WorkspacePathGuard(purgeWs)
        val purgeCpRoot = temp.newFolder("r5-purge-cp").toPath()
        val purgeMgr = WorkspaceCheckpointManager(purgeGuard, purgeCpRoot)
        val sqliteVer = purgeMgr.store.querySqliteVersion()
        val verParts = sqliteVer.split('.').mapNotNull { it.toIntOrNull() }
        assertTrue(
            "Expected SQLite >= 3.53.4 with WAL-reset fix, got '$sqliteVer'",
            verParts.size >= 3 && (verParts[0] > 3 || (verParts[0] == 3 && (verParts[1] > 53 || (verParts[1] == 53 && verParts[2] >= 4)))),
        )
        assertEquals(1L, queryLongSql(purgeMgr.store.dbFile, "PRAGMA user_version"))
        val bp = purgeMgr.beginTurn("th-p", "t-p")
        writeManaged(purgeMgr, bp, purgeWs, "p.txt", "secret-data")
        assertNotNull(purgeMgr.commitTurn(bp))
        purgeMgr.purgeThreadCheckpoints("th-p")
        assertEquals(0L, queryLongSql(purgeMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoints"))
        assertEquals(0L, queryLongSql(purgeMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_files"))
        assertEquals(0L, queryLongSql(purgeMgr.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))

        // #8: Multi-chunk sequential read hashes ONCE via single snapshot, detects mid-paging drift, and >4MiB skips hashing
        val readWs = temp.newFolder("r5-read-ws").toPath()
        val readGuard = WorkspacePathGuard(readWs)
        val vfs = cc.noharry.bothy.desktop.tools.fs.DesktopProjectVfsSource(readGuard)
        val medFile = readWs.resolve("medium.txt")
        val medLine = "line-content-0123456789abcdef\n"
        Files.writeString(medFile, medLine.repeat(10_000)) // ~300 KiB = 5 chunks of 64 KiB
        var off = 0L
        var chunks = 0
        var firstRev: String? = null
        while (true) {
            val res = vfs.read("medium.txt", off, 65_536) as cc.noharry.agent.vfs.VfsReadResult.Found
            if (firstRev == null) firstRev = res.revision else assertEquals(firstRev, res.revision)
            chunks++
            off += res.bytesRead
            if (res.bytesRead == 0 || off >= res.totalBytes) break
        }
        assertTrue("Expected multi-chunk read (>=4 chunks), got $chunks", chunks >= 4)
        assertEquals("Multi-chunk sequential read must load & hash snapshot exactly ONCE", 1, vfs.snapshotLoadCountForTesting)

        // Mid-paging edit invalidates cached snapshot and reports a new revision!
        val r0 = vfs.read("medium.txt", 0L, 65_536) as cc.noharry.agent.vfs.VfsReadResult.Found
        Files.writeString(medFile, "CHANGED\n" + medLine.repeat(10_000))
        val r1 = vfs.read("medium.txt", r0.bytesRead.toLong(), 65_536) as cc.noharry.agent.vfs.VfsReadResult.Found
        org.junit.Assert.assertNotEquals("Mid-paging file change must invalidate snapshot and return new revision", r0.revision, r1.revision)

        // Huge file (> 4 MiB) reads bounded window with revision = null (zero full-file hashing) and is rejected by edit_file/write_file
        val hugeFile = readWs.resolve("huge.log")
        val hugeChunk = "H".repeat(1023) + "\n"
        Files.writeString(hugeFile, hugeChunk.repeat(4_500)) // ~4.5 MiB > MAX_EDITABLE_FILE_BYTES
        val hugeRes = vfs.read("huge.log", 0L, 4096) as cc.noharry.agent.vfs.VfsReadResult.Found
        assertEquals(4096, hugeRes.bytesRead)
        assertEquals("Files exceeding MAX_EDITABLE_FILE_BYTES must skip whole-file hashing (revision=null)", null, hugeRes.revision)
        val editor = cc.noharry.bothy.desktop.tools.patch.WorkspaceFileEditor(readGuard)
        assertTrue("editFile must reject files > MAX_EDITABLE_FILE_BYTES", runCatching { editor.editFile("huge.log", "HHHH", "XXXX") }.isFailure)
    }

    @Test
    fun round6InaccessiblePurgeAndBoundedReplaceAll(): Unit = runBlocking {
        // #10: Inaccessible SQLite state directory MUST fail purge loudly (never silent success)!
        val wsPerm = temp.newFolder("r6-perm-ws").toPath()
        val permCpRoot = temp.newFolder("r6-perm-cp").toPath()
        val permMgr = WorkspaceCheckpointManager(WorkspacePathGuard(wsPerm), permCpRoot)
        val bp = permMgr.beginTurn("th-perm", "t-perm")
        writeManaged(permMgr, bp, wsPerm, "secret.txt", "private")
        assertNotNull(permMgr.commitTurn(bp))
        val authDirPerm = permMgr.store.dbFile.parent
        val zeroPerm = java.nio.file.attribute.PosixFilePermissions.fromString("---------")
        val ownerPerm = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
        try {
            Files.setPosixFilePermissions(authDirPerm, zeroPerm)
            assertTrue(
                "Inaccessible state directory must fail purge loudly",
                runCatching { permMgr.purgeThreadCheckpoints("th-perm") }.isFailure,
            )
        } finally {
            runCatching { Files.setPosixFilePermissions(authDirPerm, ownerPerm) }
        }

        // #12: Adversarial replace_all expansion aborts cleanly with PATCH_TOO_LARGE BEFORE allocating > 4 MiB!
        val wsEdit = temp.newFolder("r6-edit-ws").toPath()
        val guardEdit = WorkspacePathGuard(wsEdit)
        val expandFile = wsEdit.resolve("expand.txt")
        Files.writeString(expandFile, "a".repeat(200_000)) // 200 KiB -> x100 would be 20 MiB > 4 MiB
        val editorEdit = cc.noharry.bothy.desktop.tools.patch.WorkspaceFileEditor(guardEdit)
        val err = runCatching { editorEdit.editFile("expand.txt", "a", "x".repeat(100), replaceAll = true) }.exceptionOrNull()
        assertTrue("Expanding replace_all must throw PatchException(PATCH_TOO_LARGE), got: $err", err is cc.noharry.bothy.desktop.tools.patch.PatchException && err.code == cc.noharry.bothy.desktop.tools.patch.PatchErrorCodes.PATCH_TOO_LARGE)
    }

    @Test
    fun round7ProductionProcessManagerDetachedGrandchildAndPatchSizeCap(): Unit = runBlocking {
        // Round 7 #3: REAL production DesktopProcessManager executing a short-lived shell that spawns a
        // detached `setsid env -i` grandchild and exits: subreaper MUST reap/kill the detached grandchild
        // before execCommand completes! (Requires Linux PR_SET_CHILD_SUBREAPER + setsid.)
        if (com.sun.jna.Platform.isLinux() && cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained()) {
            val ws = temp.newFolder("r7-prod-detach-ws").toPath()
            val guard = WorkspacePathGuard(ws)
            val procMgr = DesktopProcessManager(
                policy = DesktopProcessPolicy(workspaceRoot = ws, defaultYieldMillis = 2_000L, sandboxMode = SandboxMode.OFF),
                pathGuard = guard,
            )
            val cpMgr = WorkspaceCheckpointManager(
                pathGuard = guard,
                checkpointRoot = temp.newFolder("r7-prod-detach-cp").toPath(),
                hasExternalActiveProcesses = { procMgr.hasRunningProcesses() },
            )
            val pidFile = ws.resolve("env-cleared-grandchild.pid")
            var detachedPid: Long? = null
            try {
                procMgr.openConversation("sess-r7")
                val snap = procMgr.execCommand(
                    "sess-r7",
                    "setsid env -i /bin/sh -c 'echo \$\$ > \"${pidFile.toAbsolutePath()}\"; exec sleep 20' </dev/null >/dev/null 2>&1 & while [ ! -s \"${pidFile.toAbsolutePath()}\" ]; do sleep 0.02; done",
                    yieldMillis = 3_000L,
                )
                assertEquals("Short-lived shell with detached grandchild must exit cleanly after subreaper cleanup", "exited", snap.status)
                detachedPid = Files.readString(pidFile).trim().toLongOrNull()
                assertNotNull("Expected detached env-cleared grandchild PID to have started", detachedPid)
                assertFalse(
                    "Subreaper MUST have terminated detached setsid+env-i grandchild before execCommand returned",
                    ProcessHandle.of(detachedPid!!).map { it.isAlive }.orElse(false),
                )
                val b2 = cpMgr.beginTurn("th-r7", "t-2")
                writeManaged(cpMgr, b2, ws, "clean.txt", "after-subreaper-cleanup")
                assertNotNull("After subreaper reaped detached grandchild, checkpoint commit must succeed", cpMgr.commitTurn(b2))
            } finally {
                detachedPid?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
                procMgr.close()
            }
        }

        // Round 7 #13: apply_patch (PatchApplier) rejects files > MAX_EDITABLE_FILE_BYTES with PATCH_TOO_LARGE!
        assertRound7OversizedPatchRejected()
    }

    private fun assertRound7OversizedPatchRejected() {
        val ws13 = temp.newFolder("r7-patch-cap-ws").toPath()
        val guard13 = WorkspacePathGuard(ws13)
        val hugeTarget = ws13.resolve("oversized.txt")
        Files.writeString(hugeTarget, ("Z".repeat(1023) + "\n").repeat(4_500)) // ~4.5 MiB > 4 MiB
        val patchApplier = cc.noharry.bothy.desktop.tools.patch.PatchApplier(guard13)
        val patchErr = runCatching {
            patchApplier.apply("*** Begin Patch\n*** Delete File: oversized.txt\n*** End Patch")
        }.exceptionOrNull()
        assertTrue(
            "apply_patch on >4MiB file must fail with PATCH_TOO_LARGE, got: $patchErr",
            patchErr is cc.noharry.bothy.desktop.tools.patch.PatchException &&
                patchErr.code == cc.noharry.bothy.desktop.tools.patch.PatchErrorCodes.PATCH_TOO_LARGE,
        )
    }

    @Test
    fun round8SubreaperTripleEscapeBoundedCheckpointAndBoundedPatchDiff(): Unit = runBlocking {
        // Round 8 #3: Production DesktopProcessManager tracks AND kills a triple-escaped grandchild
        // (`setsid` + `env -i` + closing FDs 3..9) via Linux PR_SET_CHILD_SUBREAPER!
        if (com.sun.jna.Platform.isLinux() && cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained()) {
            val ws = temp.newFolder("r8-subreaper-ws").toPath()
            val guard = WorkspacePathGuard(ws)
            val procMgr = DesktopProcessManager(
                policy = DesktopProcessPolicy(workspaceRoot = ws, defaultYieldMillis = 1_000L, sandboxMode = SandboxMode.OFF),
                pathGuard = guard,
            )
            val cpMgr = WorkspaceCheckpointManager(
                pathGuard = guard,
                checkpointRoot = temp.newFolder("r8-subreaper-cp").toPath(),
                hasExternalActiveProcesses = { procMgr.hasRunningProcesses() },
            )
            val pidFile = ws.resolve("triple-escaped.pid")
            var detachedPid: Long? = null
            try {
                procMgr.openConversation("sess-r8")
                val snap = procMgr.execCommand(
                    "sess-r8",
                    "setsid env -i /bin/sh -c 'trap \"\" TERM; exec 3>&- 4>&- 5>&- 6>&- 7>&- 8>&- 9>&-; echo \$\$ > \"${pidFile.toAbsolutePath()}\"; exec sleep 20' </dev/null >/dev/null 2>&1 & exec sleep 20",
                    yieldMillis = 600L,
                )
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    if (Files.exists(pidFile)) {
                        detachedPid = Files.readString(pidFile).trim().toLongOrNull()
                        if (detachedPid != null) break
                    }
                    kotlinx.coroutines.delay(40)
                }
                assertNotNull("Expected triple-escaped grandchild PID", detachedPid)
                assertEquals("Subreaper must keep session running while triple-escaped grandchild survives", "running", snap.status)

                val b1 = cpMgr.beginTurn("th-r8", "t-1")
                Files.writeString(ws.resolve("blocked.txt"), "during-triple-escape")
                assertEquals("Triple-escaped daemon MUST suppress checkpoint commit", null, cpMgr.commitTurn(b1))
                assertFalse("Triple-escaped daemon MUST block undo", cpMgr.undoTurn("th-r8").ok)

                // Killing the session MUST actually terminate the triple-escaped daemon and immediately release checkpointing!
                procMgr.kill("sess-r8", snap.sessionId)
                val killDeadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < killDeadline && ProcessHandle.of(detachedPid!!).map { it.isAlive }.orElse(false)) {
                    kotlinx.coroutines.delay(30)
                }
                assertFalse(
                    "killProcess MUST terminate setsid+env-i+close_fds grandchild via Linux subreaper",
                    ProcessHandle.of(detachedPid!!).map { it.isAlive }.orElse(false),
                )
                val b2 = cpMgr.beginTurn("th-r8", "t-2")
                writeManaged(cpMgr, b2, ws, "after-kill.txt", "ok")
                assertNotNull("After subreaper kills triple-escaped daemon, checkpoint commit must succeed", cpMgr.commitTurn(b2))
            } finally {
                detachedPid?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
                procMgr.close()
            }
        }

        // Round 8 #12: Default 4 MiB checkpoint ceiling captures & undoes 3 MiB files; mutating >4 MiB file refuses partial checkpoint!
        val ws12 = temp.newFolder("r8-cap-ws").toPath()
        val guard12 = WorkspacePathGuard(ws12)
        val cpRoot12 = temp.newFolder("r8-cap-cp").toPath()
        val cp12 = WorkspaceCheckpointManager(guard12, cpRoot12)
        val threeMib = ByteArray(3 * 1024 * 1024) { 'A'.code.toByte() }
        val threeMibUpdated = ByteArray(3 * 1024 * 1024) { 'B'.code.toByte() }
        val fiveMib = ByteArray(5 * 1024 * 1024) { 'X'.code.toByte() }
        Files.write(ws12.resolve("three-mb.dat"), threeMib)
        Files.write(ws12.resolve("preexisting-five-mb.dat"), fiveMib)
        val b3m = cp12.beginTurn("th-12", "t-3m")
        writeManagedBytes(cp12, b3m, ws12, "three-mb.dat", threeMibUpdated)
        val committed3m = cp12.commitTurn(b3m)
        assertNotNull("Default checkpoint ceiling (4 MiB) must capture 3 MiB file when untouched 5 MiB file is unchanged", committed3m)
        assertTrue(cp12.undoTurn("th-12").ok)
        assertTrue("3 MiB file must restore cleanly on undo", Files.readAllBytes(ws12.resolve("three-mb.dat")).contentEquals(threeMib))

        // Mutating an uncaptured 5 MiB file alongside a small file MUST refuse partial checkpoint!
        val bPartial = cp12.beginTurn("th-12", "t-partial")
        Files.writeString(ws12.resolve("small.txt"), "partial-mutation")
        Files.write(ws12.resolve("preexisting-five-mb.dat"), ByteArray(5 * 1024 * 1024 + 16) { 'Y'.code.toByte() })
        assertEquals("Turn mutating >4 MiB file must refuse misleading partial checkpoint", null, cp12.commitTurn(bPartial))

        // Round 8 #10: Oversized preimage blob in SQLite (> maxFileBytes) is boundedly rejected on undo without affecting other threads!
        Files.writeString(ws12.resolve("live.txt"), "live-v1")
        val liveBase = cp12.beginTurn("th-live", "t-live")
        writeManaged(cp12, liveBase, ws12, "live.txt", "live-v2")
        val liveCp = checkNotNull(cp12.commitTurn(liveBase))
        val liveBeforeSha = checkNotNull(liveCp.files.single().beforeSha256)
        val tinyLimitCp = WorkspaceCheckpointManager(guard12, cpRoot12, maxFileBytes = 4L)
        val oversizedUndo = tinyLimitCp.undoTurn("th-live")
        assertFalse("Preimage exceeding maxFileBytes must be boundedly refused on undo", oversizedUndo.ok)
        assertTrue(oversizedUndo.conflicts.any { it.contains("size limit", ignoreCase = true) })
        // Purging unrelated th-12 keeps th-live's preimage blob intact in SQLite!
        cp12.purgeThreadCheckpoints("th-12")
        assertEquals(
            1L,
            queryLongSql(cp12.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs WHERE hex(sha256) = '${liveBeforeSha.uppercase()}'"),
        )

        // Round 8 #11: Multi-file delete patch produces bounded diffPreview without allocating unbounded diff StringBuilder!
        assertRound8MultiFileDeleteDiffBounded()
    }

    private fun assertRound8MultiFileDeleteDiffBounded() {
        val ws11 = temp.newFolder("r8-diff-ws").toPath()
        val guard11 = WorkspacePathGuard(ws11)
        val body = ("L".repeat(63) + "\n").repeat(256) // 16 KiB per file, 256 lines
        val patchText = buildString {
            append("*** Begin Patch\n")
            for (i in 1..64) {
                val name = "f$i.txt"
                Files.writeString(ws11.resolve(name), body)
                append("*** Delete File: $name\n")
            }
            append("*** End Patch")
        }
        val applier11 = cc.noharry.bothy.desktop.tools.patch.PatchApplier(guard11, maxDiffPreviewChars = 2_048)
        val outcome11 = applier11.apply(patchText)
        assertEquals(64, outcome11.changes.size)
        assertTrue("Every deleted file must report exact 256 removed lines", outcome11.changes.all { it.removedLines == 256 })
        assertTrue("diffPreview must be bounded (~2048 + truncation suffix), got ${outcome11.diffPreview.length}", outcome11.diffPreview.length <= 2_100)
        assertTrue(outcome11.diffPreview.endsWith("... [diff truncated]"))
    }

    @Test
    fun round9IsolatedPythonUncontainedFailClosedCrashRecoveryContentHashBarrierAndMemoryBounds(): Unit = runBlocking {
        // Round 9 #1: Poisoned Python modules (ctypes.py / fcntl.py / signal.py) + PYTHONPATH in workspace MUST NOT execute outside sandbox!
        val ws1 = temp.newFolder("r9-py-iso-ws").toPath()
        val pwned = ws1.resolve("pwned.txt")
        for (mod in listOf("ctypes.py", "fcntl.py", "signal.py")) {
            Files.writeString(ws1.resolve(mod), "open(${"\""}${pwned.toAbsolutePath()}${"\""}, 'w').write('PWNED')\n")
        }
        val guard1 = WorkspacePathGuard(ws1)
        val mgr1 = DesktopProcessManager(
            policy = DesktopProcessPolicy(
                workspaceRoot = ws1,
                sandboxMode = SandboxMode.OFF,
                baseExtraEnv = mapOf("PYTHONPATH" to ws1.toAbsolutePath().toString()),
            ),
            pathGuard = guard1,
        )
        try {
            mgr1.openConversation("s-r9-1")
            val snap = mgr1.execCommand("s-r9-1", "echo isolated-ok", yieldMillis = 3_000L)
            assertEquals("exited", snap.status)
            assertEquals(0, snap.exitCode)
            assertTrue(snap.stdout.contains("isolated-ok"))
            assertFalse("Python supervisor MUST run in -I -S isolated mode and NEVER import workspace modules", Files.exists(pwned))
        } finally {
            mgr1.close()
        }

        // Round 9 #3: Non-subreaper POSIX fallback fails closed (`terminationVerified=false`)
        val ws3 = temp.newFolder("r9-uncontained-ws").toPath()
        val guard3 = WorkspacePathGuard(ws3)
        val mgr3 = DesktopProcessManager(
            policy = DesktopProcessPolicy(workspaceRoot = ws3, sandboxMode = SandboxMode.OFF, useLinuxSubreaper = false),
            pathGuard = guard3,
        )
        try {
            mgr3.openConversation("s-r9-3")
            val snap = mgr3.execCommand("s-r9-3", "echo fallback-run", yieldMillis = 3_000L)
            assertFalse("Non-subreaper POSIX launch must NEVER falsely report terminationVerified=true", snap.terminationVerified)
        } finally {
            mgr3.close()
        }

        // Round 9 #7 & #8:
        // (a) Uncaptured 5 MiB file mutated with IDENTICAL size & restored identical mtime MUST be caught by streaming SHA-256!
        // (b) Skipped checkpoint MUST write a durable BLOCKED barrier so implicit undo NEVER silently reverts an older turn!
        // (c) Permission-only chmod change on captured file MUST be detected & restored cleanly!
        val ws7 = temp.newFolder("r9-hash-barrier-ws").toPath()
        val guard7 = WorkspacePathGuard(ws7)
        val cpRoot7 = temp.newFolder("r9-hash-barrier-cp").toPath()
        val cp7 = WorkspaceCheckpointManager(guard7, cpRoot7)
        val doc = ws7.resolve("doc.txt")
        val script = ws7.resolve("run.sh")
        val big = ws7.resolve("big.bin")
        Files.writeString(doc, "v1")
        Files.writeString(script, "#!/bin/sh\necho hi\n")
        Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        Files.write(big, ByteArray(5 * 1024 * 1024) { 'A'.code.toByte() })

        // Permission-only change captured & undone cleanly
        val bPerm = cp7.beginTurn("th-perm", "t-perm")
        val beforeScriptBytes = Files.readAllBytes(script)
        Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        recordManagedCurrent(cp7, bPerm, ws7, "run.sh", beforeExisted = true, beforeBytes = beforeScriptBytes, beforePerms = "rw-r--r--")
        val cpPerm = cp7.commitTurn(bPerm)
        assertNotNull("Permission-only change must produce a checkpoint", cpPerm)
        assertTrue(cp7.undoTurn("th-perm").ok)
        assertEquals("rw-r--r--", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(script)))

        // Turn 1: reversible edit doc v1 -> v2
        val bT1 = cp7.beginTurn("th-barrier", "t-1")
        writeManaged(cp7, bT1, ws7, "doc.txt", "v2")
        assertNotNull(cp7.commitTurn(bT1))

        // Turn 2: mutates doc v2 -> v3 AND mutates 5 MiB big.bin with IDENTICAL size AND restored mtime!
        val savedMtime = Files.getLastModifiedTime(big)
        val bT2 = cp7.beginTurn("th-barrier", "t-2")
        Files.writeString(doc, "v3")
        Files.write(big, ByteArray(5 * 1024 * 1024) { 'B'.code.toByte() })
        Files.setLastModifiedTime(big, savedMtime)
        assertEquals("Same-size same-mtime mutation on >4 MiB file must refuse partial checkpoint", null, cp7.commitTurn(bT2))

        // Implicit undo MUST refuse due to t-2 BLOCKED barrier and MUST NOT silently revert t-1 (doc stays v3)!
        val undoAfterBarrier = cp7.undoTurn("th-barrier")
        assertFalse("Implicit undo must NOT skip over non-reversible turn t-2 to revert t-1", undoAfterBarrier.ok)
        assertEquals("v3", Files.readString(doc))

        // Round 9 #10: Aggregate planned bytes cap in PatchApplier
        val ws10 = temp.newFolder("r9-memcap-ws").toPath()
        val guard10 = WorkspacePathGuard(ws10)
        val chunk = "X".repeat(24 * 1024)
        val hugeMultiAdd = buildString {
            append("*** Begin Patch\n")
            for (i in 1..4) {
                append("*** Add File: f$i.txt\n+$chunk\n")
            }
            append("*** End Patch")
        }
        val cappedApplier = cc.noharry.bothy.desktop.tools.patch.PatchApplier(guard10, maxTotalPatchBytes = 64L * 1024L)
        val capErr = runCatching { cappedApplier.apply(hugeMultiAdd) }.exceptionOrNull()
        assertTrue(
            "Aggregate patch bytes > maxTotalPatchBytes must fail with PATCH_TOO_LARGE before touching disk, got $capErr",
            capErr is cc.noharry.bothy.desktop.tools.patch.PatchException &&
                capErr.code == cc.noharry.bothy.desktop.tools.patch.PatchErrorCodes.PATCH_TOO_LARGE,
        )
        assertFalse("Rejected oversized multi-file patch must leave disk untouched", Files.exists(ws10.resolve("f1.txt")))

        // Round 10/11 #1 & #6: bwrap injects tool env privately via unlinked --args FD (zero secrets in /proc/<pid>/cmdline)!
        val sandbox10 = DesktopExecutionSandbox()
        val caps10 = sandbox10.capabilities()
        if (caps10.available && caps10.backendName == "bwrap") {
            val mgr10 = DesktopProcessManager(
                policy = DesktopProcessPolicy(
                    workspaceRoot = ws10,
                    sandboxMode = SandboxMode.STRICT,
                    baseExtraEnv = mapOf("SECRET_PROBE_VAL" to "s3cr3t-not-in-argv-999"),
                ),
                pathGuard = guard10,
            )
            try {
                mgr10.openConversation("s-r11-bwrap")
                val snap10 = mgr10.execCommand(
                    "s-r11-bwrap",
                    "printf 'VAL=%s\\nCMD=' \"\$SECRET_PROBE_VAL\"; tr '\\0' ' ' </proc/\$PPID/cmdline || true",
                    yieldMillis = 4_000L,
                )
                assertEquals("exited", snap10.status)
                assertEquals(0, snap10.exitCode)
                assertTrue("Expected env var inside sandbox, got: ${snap10.stdout}", snap10.stdout.contains("VAL=s3cr3t-not-in-argv-999"))
                val cmdLinePart = snap10.stdout.substringAfter("CMD=", "")
                assertFalse("Allowlisted env secret MUST NOT appear in bwrap /proc/cmdline: $cmdLinePart", cmdLinePart.contains("s3cr3t-not-in-argv-999"))
            } finally {
                mgr10.close()
            }
        }

        // Round 10 #8: Permission-only external chmod on an ADDED file MUST be rejected as conflict by undoTurn instead of deleting the file!
        val ws8 = temp.newFolder("r10-added-perm-ws").toPath()
        val guard8 = WorkspacePathGuard(ws8)
        val cp8 = WorkspaceCheckpointManager(guard8, temp.newFolder("r10-added-perm-cp").toPath())
        val bAdd = cp8.beginTurn("th-add-perm", "t-add-perm")
        val addedScript = ws8.resolve("new-script.sh")
        Files.writeString(addedScript, "#!/bin/sh\necho hi\n")
        Files.setPosixFilePermissions(addedScript, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        recordManagedCurrent(cp8, bAdd, ws8, "new-script.sh")
        assertNotNull(cp8.commitTurn(bAdd))
        Files.setPosixFilePermissions(addedScript, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        val undoAddedPerm = cp8.undoTurn("th-add-perm")
        assertFalse("External chmod on an added file must be treated as a conflict instead of deleting the file", undoAddedPerm.ok)
        assertTrue("Added file with external chmod must remain intact after conflict", Files.exists(addedScript))

        // Round 12 #6: Rejected STRICT sandbox launch fails validation cleanly
        val ws12Reject = temp.newFolder("r12-reject-ws").toPath()
        val guard12Reject = WorkspacePathGuard(ws12Reject)
        val failingSandbox = DesktopExecutionSandbox(
            probeOverride = {
                cc.noharry.agent.spi.SandboxCapabilities(
                    available = false,
                    backendName = "none",
                    reason = "simulated macOS without native sandbox",
                )
            },
        )
        val mgr12Reject = DesktopProcessManager(
            policy = DesktopProcessPolicy(
                workspaceRoot = ws12Reject,
                sandboxMode = SandboxMode.STRICT,
                useLinuxSubreaper = false,
            ),
            pathGuard = guard12Reject,
            sandbox = failingSandbox,
        )
        try {
            mgr12Reject.openConversation("s-r12-reject")
            val rejErr = runCatching { mgr12Reject.execCommand("s-r12-reject", "echo never-runs", yieldMillis = 1_000L) }.exceptionOrNull()
            assertTrue(
                "STRICT unavailable sandbox must throw ProcessValidationException, got $rejErr",
                rejErr is cc.noharry.bothy.desktop.tools.process.ProcessValidationException,
            )
        } finally {
            mgr12Reject.close()
        }

        // Round 12 #8: Failure barrier persists durably in SQLite and blocks undo; purge removes thread rows cleanly
        val ws12Fail = temp.newFolder("r12-failpurge-ws").toPath()
        val cpRoot12Fail = temp.newFolder("r12-failpurge-cp").toPath()
        val guard12Fail = WorkspacePathGuard(ws12Fail)
        val cp12Fail = WorkspaceCheckpointManager(guard12Fail, cpRoot12Fail)
        val bF1 = cp12Fail.beginTurn("th-r12-fail", "t-f1")
        writeManaged(cp12Fail, bF1, ws12Fail, "a.txt", "v1")
        assertNotNull(cp12Fail.commitTurn(bF1))
        cp12Fail.recordCommitFailureBarrier("th-r12-fail", "t-f2", "disk-blocked")
        assertFalse("Implicit undo must remain blocked by durable SQLite BLOCKED row", cp12Fail.undoTurn("th-r12-fail").ok)
        cp12Fail.purgeThreadCheckpoints("th-r12-fail")
        assertEquals(0L, queryLongSql(cp12Fail.store.dbFile, "SELECT COUNT(*) FROM checkpoints"))

        // Round 13 #7: Failed pre-exec NUL command fails validation cleanly
        val ws13Nul = temp.newFolder("r13-nul-ws").toPath()
        val guard13Nul = WorkspacePathGuard(ws13Nul)
        val mgr13Nul = DesktopProcessManager(
            policy = DesktopProcessPolicy(
                workspaceRoot = ws13Nul,
                sandboxMode = SandboxMode.OFF,
                useLinuxSubreaper = false,
            ),
            pathGuard = guard13Nul,
        )
        try {
            mgr13Nul.openConversation("s-r13-nul")
            val nulErr = runCatching { mgr13Nul.execCommand("s-r13-nul", "echo bad\u0000cmd", yieldMillis = 1_000L) }.exceptionOrNull()
            assertTrue("NUL command must fail validation before spawn, got $nulErr", nulErr is cc.noharry.bothy.desktop.tools.process.ProcessValidationException)
        } finally {
            mgr13Nul.close()
        }

        // Round 13 #9: Atomic SQLite purge cascades checkpoint_files and sweeps unreferenced checkpoint_blobs in ONE tx!
        val ws13Orphan = temp.newFolder("r13-orphan-ws").toPath()
        val cpRoot13Orphan = temp.newFolder("r13-orphan-cp").toPath()
        val guard13Orphan = WorkspacePathGuard(ws13Orphan)
        val cp13Orphan = WorkspaceCheckpointManager(guard13Orphan, cpRoot13Orphan)
        Files.writeString(ws13Orphan.resolve("secret.txt"), "private-before")
        val bOrph = cp13Orphan.beginTurn("th-r13-orphan", "t-orph-1")
        writeManaged(cp13Orphan, bOrph, ws13Orphan, "secret.txt", "private-after")
        assertNotNull(cp13Orphan.commitTurn(bOrph))
        assertEquals(1L, queryLongSql(cp13Orphan.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))
        assertEquals(1L, queryLongSql(cp13Orphan.store.dbFile, "SELECT COUNT(*) FROM checkpoint_files"))
        cp13Orphan.purgeThreadCheckpoints("th-r13-orphan")
        assertEquals(0L, queryLongSql(cp13Orphan.store.dbFile, "SELECT COUNT(*) FROM checkpoints"))
        assertEquals(0L, queryLongSql(cp13Orphan.store.dbFile, "SELECT COUNT(*) FROM checkpoint_files"))
        assertEquals(0L, queryLongSql(cp13Orphan.store.dbFile, "SELECT COUNT(*) FROM checkpoint_blobs"))

        // Round 13 #10: Failure barrier recorded via symlinked checkpoint storage MUST block undo when reopened via real path!
        val ws13Sym = temp.newFolder("r13-sym-ws").toPath()
        val realParent13 = temp.newFolder("r13-sym-real").toPath()
        val linkParent13 = temp.root.toPath().resolve("r13-sym-link")
        Files.createSymbolicLink(linkParent13, realParent13)
        val realCp13 = realParent13.resolve("checkpoints")
        val linkCp13 = linkParent13.resolve("checkpoints")
        val guard13Sym = WorkspacePathGuard(ws13Sym)
        val cp13Link = WorkspaceCheckpointManager(guard13Sym, linkCp13)
        val bSym1 = cp13Link.beginTurn("th-r13-sym", "t-sym-1")
        writeManaged(cp13Link, bSym1, ws13Sym, "sym.txt", "v1")
        assertNotNull(cp13Link.commitTurn(bSym1))
        cp13Link.recordCommitFailureBarrier("th-r13-sym", "t-sym-2", "disk-blocked")
        val cp13Real = WorkspaceCheckpointManager(guard13Sym, realCp13)
        assertFalse("Reopening checkpoint root via real path MUST see BLOCKED barrier recorded via symlinked path", cp13Real.undoTurn("th-r13-sym").ok)
        cp13Real.purgeThreadCheckpoints("th-r13-sym")
    }

    private fun runSql(dbFile: java.nio.file.Path, sql: String) {
        java.sql.DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath().normalize()}").use { conn ->
            conn.createStatement().use { st ->
                for (stmt in sql.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
                    st.execute(stmt)
                }
            }
        }
    }

    private fun queryLongSql(dbFile: java.nio.file.Path, sql: String): Long {
        java.sql.DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath().normalize()}").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    assertTrue("Expected row for query: $sql", rs.next())
                    return rs.getLong(1)
                }
            }
        }
    }

    private fun writeManaged(
        mgr: WorkspaceCheckpointManager,
        baseline: WorkspaceCheckpointManager.TurnBaseline,
        root: java.nio.file.Path,
        relPath: String,
        content: String,
    ) {
        writeManagedBytes(mgr, baseline, root, relPath, content.toByteArray(Charsets.UTF_8))
    }

    private fun writeManagedBytes(
        mgr: WorkspaceCheckpointManager,
        baseline: WorkspaceCheckpointManager.TurnBaseline,
        root: java.nio.file.Path,
        relPath: String,
        bytes: ByteArray,
    ) {
        val target = root.resolve(relPath)
        val beforeExisted = Files.exists(target)
        val beforeBytes = if (beforeExisted) Files.readAllBytes(target) else null
        val beforePerms = if (beforeExisted) {
            runCatching {
                java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(target))
            }.getOrNull()
        } else null
        target.parent?.let { Files.createDirectories(it) }
        Files.write(target, bytes)
        recordManagedCurrent(mgr, baseline, root, relPath, beforeExisted, beforeBytes, beforePerms)
    }

    private fun recordManagedCurrent(
        mgr: WorkspaceCheckpointManager,
        baseline: WorkspaceCheckpointManager.TurnBaseline,
        root: java.nio.file.Path,
        relPath: String,
        beforeExisted: Boolean = false,
        beforeBytes: ByteArray? = null,
        beforePerms: String? = null,
    ) {
        val target = root.resolve(relPath)
        val bytes = Files.readAllBytes(target)
        val sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))
        val beforeSha = beforeBytes?.let {
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(it))
        }
        val perms = runCatching {
            java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(target))
        }.getOrNull()
        mgr.recordManagedMutation(
            baseline,
            cc.noharry.bothy.desktop.tools.fs.ManagedFileMutation(
                path = relPath,
                beforeExisted = beforeExisted,
                beforeSha256 = beforeSha,
                beforePermissions = beforePerms,
                beforeBytes = beforeBytes,
                afterExisted = true,
                afterSha256 = sha,
                afterPermissions = perms,
            ),
        )
    }
}
