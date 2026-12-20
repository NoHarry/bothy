package cc.noharry.bothy.desktop.gui.inspector

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DesktopWorkspaceServiceTest {

    @Test
    fun rejectsPathTraversalAndSymlinkEscapeOutsideWorkspaceRoot() = runBlocking {
        withTempDir("inspector-traversal") { parent ->
            val root = Files.createDirectories(parent.resolve("workspace"))
            val outside = Files.writeString(parent.resolve("secret.txt"), "secret\n")
            Files.writeString(root.resolve("inside.txt"), "ok\n")
            val link = root.resolve("escape-link.txt")
            runCatching { Files.createSymbolicLink(link, outside) }

            assertThrowsIllegalArgument { resolveWorkspacePath(root, "../secret.txt") }
            assertThrowsIllegalArgument { resolveWorkspacePath(root, "sub/../../secret.txt") }
            assertThrowsIllegalArgument { resolveWorkspacePath(root, "/etc/hosts") }
            if (Files.isSymbolicLink(link)) {
                assertThrowsIllegalArgument { resolveWorkspacePath(root, "escape-link.txt") }
            }
            assertThrowsIllegalArgument { runBlocking { listDirectory(root, "../") } }
            assertThrowsIllegalArgument { runBlocking { readFilePreview(root, "../secret.txt") } }
            assertThrowsIllegalArgument { runBlocking { readFileDiff(root, "../secret.txt") } }
        }
    }

    @Test
    fun listsDirectoriesFirstAndSkipsIgnoredFolders() = runBlocking {
        withTempDir("inspector-list") { root ->
            listOf(".git", ".gradle", "build", "node_modules", "target", ".idea", "zeta", "alpha")
                .forEach { Files.createDirectories(root.resolve(it)) }
            Files.writeString(root.resolve("README.md"), "# Hello\n")
            Files.writeString(root.resolve("app.kt"), "fun main() {}\n")

            val entries = listDirectory(root)
            assertEquals(listOf("alpha", "zeta", "app.kt", "README.md"), entries.map { it.name })
            assertEquals(listOf(true, true, false, false), entries.map { it.isDirectory })
            assertEquals("README.md", entries.last().relativePath)
            assertTrue(entries.last().sizeBytes > 0L)
        }
    }

    @Test
    fun fuzzySearchMatchesSegmentsRanksNamesAndSkipsIgnoredDirs() = runBlocking {
        withTempDir("inspector-search") { root ->
            Files.createDirectories(root.resolve("src/inspector"))
            Files.createDirectories(root.resolve("build/generated"))
            Files.createDirectories(root.resolve("node_modules/pkg"))
            Files.writeString(root.resolve("src/inspector/DesktopWorkspaceService.kt"), "")
            Files.writeString(root.resolve("src/inspector/InspectorFilesTab.kt"), "")
            Files.writeString(root.resolve("build/generated/DesktopWorkspaceService.kt"), "")
            Files.writeString(root.resolve("node_modules/pkg/index.js"), "")

            val byName = searchWorkspaceFiles(root, "WorkspaceService")
            assertEquals(listOf("src/inspector/DesktopWorkspaceService.kt"), byName)
            val bySegments = searchWorkspaceFiles(root, "insp files")
            assertEquals(listOf("src/inspector/InspectorFilesTab.kt"), bySegments)
            val bySubsequence = searchWorkspaceFiles(root, "dws")
            assertTrue("src/inspector/DesktopWorkspaceService.kt" in bySubsequence)
            assertFalse(bySubsequence.any { it.startsWith("build/") || it.startsWith("node_modules/") })
            assertEquals(1, searchWorkspaceFiles(root, "", limit = 1).size)

            Files.writeString(root.resolve("src/inspector/FreshFile.kt"), "")
            assertTrue(searchWorkspaceFiles(root, "FreshFile").isEmpty())
            invalidateWorkspaceFileCache(root)
            assertEquals(listOf("src/inspector/FreshFile.kt"), searchWorkspaceFiles(root, "FreshFile"))
        }
    }

    @Test
    fun nativePickerInitialDirResolvesParentDirectorySafely() = runBlocking {
        withTempDir("native-picker-dir") { root ->
            val child = root.resolve("my-project").also { Files.createDirectories(it) }
            assertEquals(root.toAbsolutePath().normalize(), resolveNativePickerInitialDir(child))
            assertNull(resolveNativePickerInitialDir(root.resolve("missing")))
            assertNull(resolveNativePickerInitialDir(null))
        }
    }

    @Test
    fun filePreviewHandlesUtf8TruncationBinaryAndMissingFiles() = runBlocking {
        withTempDir("inspector-preview") { root ->
            Files.writeString(root.resolve("notes.txt"), "line1\n你好世界\nline3\n")
            val textPreview = readFilePreview(root, "notes.txt", maxChars = 100)
            assertNull(textPreview.error)
            assertFalse(textPreview.isBinary)
            assertFalse(textPreview.truncated)
            assertEquals(listOf("line1", "你好世界", "line3", ""), textPreview.lines)

            val truncated = readFilePreview(root, "notes.txt", maxChars = 5)
            assertTrue(truncated.truncated)
            assertEquals(listOf("line1"), truncated.lines)

            Files.write(root.resolve("blob.bin"), byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 0x00, 0x01))
            val binaryPreview = readFilePreview(root, "blob.bin")
            assertTrue(binaryPreview.isBinary)
            assertTrue(binaryPreview.lines.isEmpty())

            val missing = readFilePreview(root, "does-not-exist.kt")
            assertNotNull(missing.error)
        }
    }

    @Test
    fun parsesUnifiedDiffAndPorcelainBranchTracking() {
        val sample = listOf(
            "diff --git a/Foo.kt b/Foo.kt",
            "index 1111111..2222222 100644",
            "--- a/Foo.kt",
            "+++ b/Foo.kt",
            "@@ -1,3 +1,3 @@",
            " package demo",
            "-val x = 1",
            "+val x = 2",
        ).joinToString("\r\n")

        val parsed = parseUnifiedDiff(sample)
        assertEquals(8, parsed.size)
        assertEquals(DiffLineKind.HEADER, parsed[0].kind)
        assertEquals(DiffLineKind.HEADER, parsed[3].kind)
        assertEquals(DiffLineKind.HUNK, parsed[4].kind)
        assertEquals(DiffLineKind.CONTEXT, parsed[5].kind)
        assertEquals(DiffLineKind.REMOVED, parsed[6].kind)
        assertEquals(DiffLineKind.ADDED, parsed[7].kind)

        val porcelain = listOf(
            "## feat/workbench...origin/feat/workbench [ahead 2, behind 1]",
            "A  added.kt",
            " M edited.kt",
            "R  old.kt -> renamed.kt",
            "?? scratch.txt",
        ).joinToString("\n")
        val summary = parsePorcelainStatus(porcelain)
        assertEquals("feat/workbench", summary.branch)
        assertEquals(2, summary.ahead)
        assertEquals(1, summary.behind)
        assertEquals(listOf("added.kt", "edited.kt", "renamed.kt", "scratch.txt"), summary.changes.map { it.path })
        assertTrue(summary.changes[0].staged)
        assertFalse(summary.changes[1].staged)
        assertTrue(summary.changes[3].untracked)
    }

    @Test
    fun readsRealGitStatusAndDiffInTempRepository() = runBlocking {
        withTempDir("inspector-git") { repo ->
            assertFalse(readGitSummary(repo).isGitRepo)
            initCommitRepo(repo)
            Files.writeString(repo.resolve("tracked.txt"), "hello\nbothy\n")
            Files.createDirectories(repo.resolve("sub"))
            Files.writeString(repo.resolve("sub/untracked.txt"), "new line 1\nnew line 2\n")

            val summary = readGitSummary(repo)
            assertTrue(summary.isGitRepo)
            assertEquals("main", summary.branch)
            assertEquals('M', summary.changes.first { it.path == "tracked.txt" }.workTreeStatus)
            assertTrue(summary.changes.first { it.path == "sub/untracked.txt" }.untracked)

            val trackedDiff = readFileDiff(repo, "tracked.txt")
            assertTrue(trackedDiff.any { it.kind == DiffLineKind.HUNK && it.text.startsWith("@@") })
            assertTrue(trackedDiff.any { it.kind == DiffLineKind.REMOVED && it.text == "-world" })
            assertTrue(trackedDiff.any { it.kind == DiffLineKind.ADDED && it.text == "+bothy" })

            val untrackedDiff = readFileDiff(repo, "sub/untracked.txt")
            assertTrue(untrackedDiff.any { it.kind == DiffLineKind.ADDED && it.text == "+new line 1" })

            val subSummary = readGitSummary(repo.resolve("sub"))
            assertTrue(subSummary.isGitRepo)
            assertEquals(listOf("untracked.txt"), subSummary.changes.map { it.path })
        }
    }

    private fun initCommitRepo(repo: Path) {
        runGit(repo, "init", "-b", "main")
        runGit(repo, "config", "user.email", "test@example.com")
        runGit(repo, "config", "user.name", "Test User")
        Files.writeString(repo.resolve("tracked.txt"), "hello\nworld\n")
        runGit(repo, "add", "tracked.txt")
        runGit(repo, "commit", "-m", "initial")
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected path traversal guard rejection.
        }
    }

    private suspend fun withTempDir(prefix: String, block: suspend (Path) -> Unit) {
        val dir = Files.createTempDirectory(prefix)
        try {
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun runGit(repo: Path, vararg args: String) {
        val pb = ProcessBuilder(listOf("git") + args).directory(repo.toFile())
        pb.environment().keys.filter { it.startsWith("GIT_") }.toList().forEach { pb.environment().remove(it) }
        val proc = pb.redirectErrorStream(true).start()
        val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
        assertEquals("git ${args.joinToString(" ")} failed: $out", 0, proc.waitFor())
    }
}
