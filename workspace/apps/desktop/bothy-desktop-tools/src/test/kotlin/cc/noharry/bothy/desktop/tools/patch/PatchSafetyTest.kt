package cc.noharry.bothy.desktop.tools.patch

import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PatchSafetyTest {
    @JvmField @Rule val temp = TemporaryFolder()
    private val root by lazy { temp.newFolder("ws").toPath() }
    private val guard by lazy { WorkspacePathGuard(root) }
    private fun patch(body: String, hook: (Path, Boolean) -> Unit = { _, _ -> }) =
        PatchApplier(guard, beforeMutation = hook).apply("*** Begin Patch\n$body\n*** End Patch")

    @Test fun portableGrammarAndIdentityAreMandatory() {
        for (path in listOf("C:foo", "C:/foo", "C:\\file", "\\\\?\\device", "//server", "a\\b", "a./f",
                "file ", "CON", "prn.md", "AUX", "nul.txt", "com9.a", "Lpt1", "COM¹.txt", "LPT²", "com³", "CONIN$", "CONOUT$", "conout$.txt", "/etc", "a/../f")) {
            assertThrows(IllegalArgumentException::class.java) { patch("*** Add File: $path\n+x") }
        }
        if (com.sun.jna.Platform.isLinux()) {
            assertTrue(guard.supportsSecureDirectoryStream())
        }
        Files.move(root, root.resolveSibling("old"))
        assertThrows(IOException::class.java) { guard.verifyRootUnchanged() }
        Files.createDirectory(root)
        assertThrows(IllegalStateException::class.java) { guard.verifyRootUnchanged() }
    }

    @Test fun duplicateInsertionAnchorRequiresDisambiguatingContext() {
        val file = Files.writeString(root.resolve("file"), "tag\n1\ntag\n2")
        val error = assertThrows(IllegalArgumentException::class.java) { patch("*** Update File: file\n@@ tag\n+abc") }
        assertTrue(error.message!!.contains("Ambiguous insertion anchor"))
        assertEquals("tag\n1\ntag\n2", Files.readString(file))
        patch("*** Update File: file\n@@ tag\n 2\n+abc")
        assertEquals("tag\n1\ntag\n2\nabc", Files.readString(file))
    }

    @Test fun exclusiveMoveAndChangedSourceAreRejectedWithoutOverwriting() {
        val source = Files.writeString(root.resolve("source"), "mine")
        val target = Files.writeString(root.resolve("target"), "competitor")
        assertThrows(IOException::class.java) { guard.move(source, target, replace = false) }
        assertEquals("competitor", Files.readString(target))
        assertEquals("mine", Files.readString(source))
        assertThrows(IllegalArgumentException::class.java) {
            patch("*** Update File: source\n*** Move to: another") { _, _ ->
                Files.move(source, root.resolve("old"))
                Files.writeString(source, "substitute")
            }
        }
        assertFalse(Files.exists(root.resolve("another")))
        assertEquals("substitute", Files.readString(source))
    }

    @Test fun sameInodeEditAfterPlanningAbortsWithoutLosingBytes() {
        val file = root.resolve("file")
        for (op in listOf("*** Update File: file\n@@\n-old\n+new", "*** Delete File: file",
                "*** Update File: file\n*** Move to: moved")) {
            Files.writeString(file, "old")
            val key = guard.stat(file)!!.fileKey()
            val conflict = assertThrows(IllegalArgumentException::class.java) {
                patch(op) { _, rollback -> if (!rollback) Files.writeString(file, "xyz") }
            }
            assertTrue(conflict.message!!.contains("conflict"))
            assertEquals(key, guard.stat(file)!!.fileKey())
            assertEquals("xyz", Files.readString(file))
            assertFalse(Files.exists(root.resolve("moved")))
        }
    }

    @Test fun rollbackPreservesSameInodeConcurrentEditAndBackup() {
        val file = Files.writeString(root.resolve("file"), "old")
        val body = "*** Update File: file\n@@\n-old\n+new\n*** Add File: fail\n+x"
        val conflict = assertThrows(PatchRollbackException::class.java) {
            patch(body) { path, rollback ->
                if (path.endsWith("fail")) throw IOException("injected")
                if (rollback && path == file) {
                    val key = guard.stat(file)!!.fileKey()
                    Files.writeString(file, "xyz")
                    assertEquals(key, guard.stat(file)!!.fileKey())
                }
            }
        }
        assertTrue(conflict.message!!.contains("conflict"))
        assertEquals("xyz", Files.readString(file))
        val journal = Files.list(root).use { it.filter(Files::isDirectory).findFirst().get() }
        assertEquals("old", Files.readString(journal.resolve("bak-0")))
    }

    @Test fun parentReplacedAfterPlanningCannotRedirectCommit() {
        val outside = temp.newFolder().toPath()
        val parent = Files.createDirectory(root.resolve("dir"))
        Files.writeString(outside.resolve("file"), "outside")
        Files.writeString(parent.resolve("file"), "original")
        assertThrows(IllegalArgumentException::class.java) {
            patch("*** Delete File: dir/file") { _, _ ->
                Files.move(parent, root.resolve("renamed"))
                Files.createSymbolicLink(parent, outside)
            }
        }
        assertEquals("outside", Files.readString(outside.resolve("file")))
    }

    @Test fun allOperationEndpointsParticipateInConflictChecks() {
        val original = Files.writeString(root.resolve("file"), "old")
        for (op in listOf("*** Delete File: file", "*** Update File: file\n@@\n-old\n+new",
                "*** Update File: file\n*** Move to: moved", "*** Update File: file\n*** Move to: file/sub")) {
            assertThrows(IllegalArgumentException::class.java) { patch("$op\n*** Add File: file/child\n+x") }
            assertEquals("old", Files.readString(original))
        }
        assertThrows(IllegalArgumentException::class.java) {
            patch("*** Update File: file\n*** Move to: moved\n*** Add File: moved/sub\n+x")
        }
    }

    @Test fun rollbackPrunesCreatedDirectoriesAndPreservesBackupIfRestoreFails() {
        val file = Files.writeString(root.resolve("old"), "original")
        val body = "*** Delete File: old\n*** Add File: sub/a/x\n+new\n*** Add File: fail\n+end"
        assertThrows(IOException::class.java) {
            patch(body) { path, _ -> if (path.endsWith("fail")) throw IOException("injected") }
        }
        assertEquals("original", Files.readString(file))
        assertFalse(Files.exists(root.resolve("sub")))
        val failure = assertThrows(PatchRollbackException::class.java) {
            patch(body) { path, rollback ->
                if (path.endsWith("fail") || (rollback && path == file)) throw IOException("injected")
            }
        }
        val dir = Files.list(root).use { it.findFirst().get() }
        assertTrue(failure.message!!.contains(dir.toString()))
        assertEquals("original", Files.readString(dir.resolve("bak-0")))
    }

    @Test fun rollbackDoesNotOverwriteConcurrentCreation() {
        val old = Files.writeString(root.resolve("original"), "first")
        assertThrows(PatchRollbackException::class.java) {
            patch("*** Delete File: original\n*** Add File: fail\n+x") { path, rollback ->
                if (!rollback && path.endsWith("fail")) {
                    Files.writeString(old, "concurrent")
                    throw IOException("injected")
                }
            }
        }
        assertEquals("concurrent", Files.readString(old))
    }

    @Test fun addOnlyAnchorsSeparatorsMixedContextAndMovePermissions() {
        val file = Files.writeString(root.resolve("file"), "first  \r\nmiddle\nold")
        assertThrows(IllegalArgumentException::class.java) { patch("*** Update File: file\n@@ missing\n+new") }
        patch("*** Update File: file\n@@\n+added")
        assertEquals("first  \r\nmiddle\nold\r\nadded", Files.readString(file))
        val mode = Files.getPosixFilePermissions(file)
        var writes = 0
        patch("*** Update File: file\n*** Move to: moved\n@@\n first\n middle\n-old\n+new\n added") { target, _ ->
            if (target.endsWith("moved")) writes++
        }
        assertEquals(1, writes)
        val moved = root.resolve("moved")
        assertEquals("first  \r\nmiddle\nnew\r\nadded", Files.readString(moved))
        assertEquals(mode, Files.getPosixFilePermissions(moved))
        patch("*** Update File: moved\n@@ middle\n+here")
        assertTrue(Files.readString(moved).contains("middle\nhere\r\nnew"))
    }

    @Test fun afterRenameConcurrentReplacementLeavesUserFileUntouchedAndThrowsRollbackException() {
        val file = Files.writeString(root.resolve("file"), "old")
        val replacement = root.resolve("user-replacement")
        Files.writeString(replacement, "user-new")
        val body = "*** Begin Patch\n*** Update File: file\n@@\n-old\n+patched\n*** End Patch"
        val applier = PatchApplier(
            pathGuard = guard,
            afterRename = { target, rollback ->
                if (!rollback && target == file) {
                    // Simulate another editor atomically replacing the target right after our kernel rename.
                    Files.move(replacement, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            },
        )
        assertThrows(PatchRollbackException::class.java) { applier.apply(body) }
        assertEquals("user-new", Files.readString(file))
    }
}
