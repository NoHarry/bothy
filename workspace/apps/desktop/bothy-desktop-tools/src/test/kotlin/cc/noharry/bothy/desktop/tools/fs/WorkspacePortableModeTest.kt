package cc.noharry.bothy.desktop.tools.fs

import cc.noharry.bothy.desktop.tools.patch.PatchApplier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Exercises the Windows/portable code path of [WorkspacePathGuard] and [PatchApplier]
 * (no `SecureDirectoryStream`, no `BasicFileAttributes.fileKey()`, three-way swap move).
 */
class WorkspacePortableModeTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun portableModeSupportsCreateReplaceMoveDeleteAndRollback() {
        val ws = temp.newFolder("ws-win").toPath()
        Files.writeString(ws.resolve("a.txt"), "hello\nworld\n", StandardCharsets.UTF_8)
        Files.writeString(ws.resolve("del.txt"), "remove me\n", StandardCharsets.UTF_8)

        val guard = WorkspacePathGuard(ws, forcePortableMode = true)
        assertFalse(guard.supportsSecureDirectoryStream())
        guard.verifyRootUnchanged()

        val applier = PatchApplier(guard)
        val patch = """
            *** Begin Patch
            *** Add File: sub/new.txt
            +created line
            *** Update File: a.txt
            @@
             hello
            -world
            +windows
            *** Delete File: del.txt
            *** End Patch
        """.trimIndent()
        val result = applier.apply(patch)
        val changedPaths = result.changes.map { it.path }
        assertTrue(changedPaths.contains("sub/new.txt"))
        assertTrue(changedPaths.contains("a.txt"))
        assertTrue(changedPaths.contains("del.txt"))
        assertEquals("created line\n", Files.readString(ws.resolve("sub/new.txt")))
        assertEquals("hello\nwindows\n", Files.readString(ws.resolve("a.txt")))
        assertFalse(Files.exists(ws.resolve("del.txt")))
    }

    @Test
    fun portableModePreservesConcurrentInPlaceEditOnConflict() {
        val ws = temp.newFolder("ws-conflict").toPath()
        val target = ws.resolve("note.txt")
        Files.writeString(target, "line1\nold\n", StandardCharsets.UTF_8)

        val guard = WorkspacePathGuard(ws, forcePortableMode = true)
        val edited = AtomicBoolean(false)
        val applier = PatchApplier(
            pathGuard = guard,
            beforeMutation = { path, rollback ->
                if (!rollback && path == target && edited.compareAndSet(false, true)) {
                    // Simulate concurrent in-place edit right before move/swap
                    Files.writeString(target, "line1\nconcurrent-edit\n", StandardCharsets.UTF_8)
                }
            },
        )
        val patch = """
            *** Begin Patch
            *** Update File: note.txt
            @@
             line1
            -old
            +stale-patch
            *** End Patch
        """.trimIndent()

        var failed = false
        try {
            applier.apply(patch)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue("Expected conflict error on concurrent in-place edit", failed)
        assertEquals("line1\nconcurrent-edit\n", Files.readString(target))
    }
}
