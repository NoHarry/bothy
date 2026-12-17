@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.fs

import cc.noharry.agent.vfs.VfsListResult
import cc.noharry.agent.vfs.VfsReadResult
import cc.noharry.agent.vfs.VfsSearchResult
import cc.noharry.agent.vfs.VfsWriteMode
import cc.noharry.agent.vfs.VfsWriteResult
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspacePathGuardTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    @Test
    fun resolvesRelativeDotVirtualAndContainedAbsolutePathsWithoutSplitBrain() {
        val root = temp.newFolder("ws").toPath()
        val rootFile = root.resolve("a.txt")
        val nestedDir = root.resolve("workspace")
        val nestedFile = nestedDir.resolve("a.txt")
        Files.createDirectories(nestedDir)
        Files.writeString(rootFile, "root-content")
        Files.writeString(nestedFile, "nested-content")

        val guard = WorkspacePathGuard(root)
        val expectedRoot = rootFile.toRealPath()
        val expectedNested = nestedFile.toRealPath()

        // All four forms must target <root>/a.txt
        assertEquals(expectedRoot, guard.resolveExistingFile("a.txt").toRealPath())
        assertEquals(expectedRoot, guard.resolveExistingFile("./a.txt").toRealPath())
        assertEquals(expectedRoot, guard.resolveExistingFile("/workspace/a.txt").toRealPath())
        assertEquals(expectedRoot, guard.resolveExistingFile(expectedRoot.toString()).toRealPath())
        assertEquals("a.txt", guard.relativeDisplay(expectedRoot))

        // Distinct <root>/workspace/a.txt is reached unambiguously via workspace/a.txt or /workspace/workspace/a.txt
        assertEquals(expectedNested, guard.resolveExistingFile("workspace/a.txt").toRealPath())
        assertEquals(expectedNested, guard.resolveExistingFile("./workspace/a.txt").toRealPath())
        assertEquals(expectedNested, guard.resolveExistingFile("/workspace/workspace/a.txt").toRealPath())
        assertEquals(expectedNested, guard.resolveExistingFile(expectedNested.toString()).toRealPath())

        // Directory resolution accepts null, ".", "./", "/workspace", and canonical root
        assertEquals(guard.canonicalRoot, guard.resolveExistingDirectory(null))
        assertEquals(guard.canonicalRoot, guard.resolveExistingDirectory("."))
        assertEquals(guard.canonicalRoot, guard.resolveExistingDirectory("./"))
        assertEquals(guard.canonicalRoot, guard.resolveExistingDirectory("/workspace"))
        assertEquals(guard.canonicalRoot, guard.resolveExistingDirectory(guard.canonicalRoot.toString()))
    }

    @Test
    fun blocksParentTraversalSiblingPrefixTrapAndSymlinkEscapesWithTypedCodes() {
        val parent = temp.newFolder("parent").toPath()
        val root = Files.createDirectories(parent.resolve("app"))
        val siblingPrefix = Files.createDirectories(parent.resolve("app2"))
        val outsideSecret = siblingPrefix.resolve("secret.txt")
        Files.writeString(outsideSecret, "top-secret")

        val linkFile = root.resolve("leak.txt")
        val linkDir = root.resolve("escape_dir")
        Files.createSymbolicLink(linkFile, outsideSecret)
        Files.createSymbolicLink(linkDir, siblingPrefix)

        val guard = WorkspacePathGuard(root)
        assertPathCode(WorkspacePathCodes.PATH_EMPTY) { guard.resolveTargetPath("   ") }
        assertPathCode(WorkspacePathCodes.PATH_TRAVERSAL) { guard.resolveTargetPath("../app2/secret.txt") }
        assertPathCode(WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE) { guard.resolveTargetPath(outsideSecret.toAbsolutePath().toString()) }
        assertPathCode(WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE) { guard.resolveTargetPath("/etc/passwd") }
        assertPathCode(WorkspacePathCodes.PATH_SYMLINK_FORBIDDEN) { guard.resolveExistingFile("leak.txt") }
        assertPathCode(WorkspacePathCodes.PATH_SYMLINK_FORBIDDEN) { guard.resolveTargetPath("escape_dir/new_file.txt") }
        assertPathCode(WorkspacePathCodes.PATH_INVALID_SYNTAX) { guard.resolveTargetPath("bad\u0000name.txt") }
        assertPathCode(WorkspacePathCodes.PATH_RESERVED_NAME) { guard.resolveTargetPath("CON.txt") }
        assertPathCode(WorkspacePathCodes.PATH_NOT_FOUND) { guard.resolveExistingFile("does-not-exist.txt") }
        assertPathCode(WorkspacePathCodes.PATH_NOT_FILE) { guard.resolveTargetPath(".") }
    }

    @Test
    fun desktopVfsSourceProvidesReadOnlyGuardedWorkspaceWithUtf8Safety() = runTest {
        val root = temp.newFolder("vfs-ws").toPath()
        val outside = temp.newFolder("vfs-out").toPath()
        Files.writeString(outside.resolve("secret.txt"), "secret-match")
        Files.writeString(root.resolve("note.txt"), "你好世界-hello\nsecond line\n")
        Files.createSymbolicLink(root.resolve("link.txt"), outside.resolve("secret.txt"))
        Files.createSymbolicLink(root.resolve("link_dir"), outside)

        val guard = WorkspacePathGuard(root)
        val vfs = DesktopProjectVfsSource.createFileSystem(guard)

        // VFS is read-only, skips symlinks in list/search, blocks explicit symlink read, and paginates UTF-8 cleanly
        assertEquals(VfsWriteResult.WriteDenied, vfs.write("/workspace/new.txt", "x", VfsWriteMode.CREATE))
        assertFalse(vfs.deleteTree("/workspace/note.txt"))

        val listed = vfs.list("/workspace") as VfsListResult.Entries
        assertEquals(listOf("note.txt"), listed.entries.map { it.name })

        val linkRead = vfs.read("/workspace/link.txt", 0L, 64) as VfsReadResult.Error
        assertEquals(WorkspacePathCodes.PATH_SYMLINK_FORBIDDEN, linkRead.code)

        // Read 5 bytes from "你好世界-hello": '你' is 3 bytes, '好' is 3 bytes -> must trim to 3 bytes ("你"), zero U+FFFD!
        val page1 = vfs.read("/workspace/note.txt", 0L, 5) as VfsReadResult.Found
        assertEquals("你", page1.text)
        assertEquals(3, page1.bytesRead)
        val page2 = vfs.read("/workspace/note.txt", page1.bytesRead.toLong(), 100) as VfsReadResult.Found
        assertEquals("好世界-hello\nsecond line\n", page2.text)

        // Small 1-byte window on 3-byte UTF-8 char completes the codepoint instead of corrupting it; mid-codepoint offset is rejected.
        val tinyPage = vfs.read("/workspace/note.txt", 0L, 1) as VfsReadResult.Found
        assertEquals("你", tinyPage.text)
        assertEquals(3, tinyPage.bytesRead)
        val midOffset = vfs.read("/workspace/note.txt", 1L, 10) as VfsReadResult.Error
        assertEquals(WorkspacePathCodes.PATH_INVALID_SYNTAX, midOffset.code)

        // Overlong filename must produce a recoverable VfsReadResult.Error instead of crashing the turn.
        val overlong = vfs.read("/workspace/" + "a".repeat(300), 0L, 64)
        assertTrue("Expected recoverable VfsReadResult.Error, got $overlong", overlong is VfsReadResult.Error)

        val search = vfs.search("/workspace", "secret", maxMatches = 10, maxScanBytes = 1024 * 1024) as VfsSearchResult.Matches
        assertTrue("Symlinks must never be searched", search.matches.isEmpty())

        val hit = vfs.search("/workspace", "second", maxMatches = 10, maxScanBytes = 1024 * 1024) as VfsSearchResult.Matches
        assertEquals(1, hit.matches.size)
        assertEquals("/workspace/note.txt", hit.matches.single().path)
        assertEquals(2, hit.matches.single().line)
    }

    @Test
    fun streamingContextSearchBoundsLargeFilesAndRejectsExplosiveGlobsAndSkipDirLeaks() {
        val ws = temp.newFolder("ws-stream-search").toPath()
        val largeContent = buildString {
            appendLine("NEEDLE_ON_LINE_ONE")
            appendLine("after_line_two")
            appendLine("after_line_three")
            repeat(5_000) { appendLine("padding-${"x".repeat(70)}") }
        }
        Files.writeString(ws.resolve("big.log"), largeContent)
        Files.createDirectories(ws.resolve(".git"))
        Files.writeString(ws.resolve(".git/config"), "TARGET_TOKEN\n")
        Files.createDirectories(ws.resolve("node_modules/pkg"))
        Files.writeString(ws.resolve("node_modules/pkg/index.js"), "TARGET_TOKEN\n")

        val guard = WorkspacePathGuard(ws)
        val res = guard.searchText(
            target = guard.canonicalRoot.resolve("big.log"),
            pattern = "NEEDLE_ON_LINE_ONE",
            maxMatches = 1,
            maxScanBytes = 64 * 1024L,
            options = cc.noharry.agent.vfs.VfsSearchOptions(contextLines = 2),
        ) as GuardedSearchResult.Matches
        assertEquals(1, res.matches.size)
        assertEquals(listOf("after_line_two", "after_line_three"), res.matches.single().contextAfter)

        val braceBomb = guard.searchText(
            target = guard.canonicalRoot,
            pattern = "(a+)+$",
            maxMatches = 5,
            maxScanBytes = 64 * 1024L,
            options = cc.noharry.agent.vfs.VfsSearchOptions(include = "{a,b}".repeat(10)),
        ) as GuardedSearchResult.Matches
        assertTrue(braceBomb.matches.isEmpty())

        val gitOnly = guard.searchText(
            target = guard.canonicalRoot,
            pattern = "TARGET_TOKEN",
            maxMatches = 10,
            maxScanBytes = 64 * 1024L,
            options = cc.noharry.agent.vfs.VfsSearchOptions(include = ".git/**"),
        ) as GuardedSearchResult.Matches
        assertEquals(listOf(".git/config"), gitOnly.matches.map { it.relativePath })
    }

    private fun assertPathCode(expectedCode: String, block: () -> Unit) {
        try {
            block()
            fail("Expected WorkspacePathException($expectedCode)")
        } catch (e: WorkspacePathException) {
            assertEquals(expectedCode, e.code)
            assertTrue(e.message.isNotBlank())
            assertFalse("Must never emit bare Failed requirement.", e.message.contains("Failed requirement"))
        }
    }
}
