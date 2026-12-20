package cc.noharry.bothy.desktop.gui.inspector

import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Single changed or untracked file reported by `git status --porcelain=v1`. */
data class GitFileChange(
    val path: String,
    val indexStatus: Char,
    val workTreeStatus: Char,
    val staged: Boolean,
    val untracked: Boolean,
)

/** Snapshot of local Git repository state for a workspace root. */
data class GitWorkspaceSummary(
    val isGitRepo: Boolean,
    val branch: String,
    val ahead: Int = 0,
    val behind: Int = 0,
    val changes: List<GitFileChange> = emptyList(),
)

/** Semantic classification of a single unified diff line. */
enum class DiffLineKind {
    HEADER,
    HUNK,
    ADDED,
    REMOVED,
    CONTEXT,
}

/** Single classified line inside a unified diff viewer. */
data class DiffLine(
    val kind: DiffLineKind,
    val text: String,
)

/** One directory or file entry inside the workspace file browser. */
data class FileTreeEntry(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
)

/** Bounded UTF-8 preview payload for a workspace file. */
data class FilePreviewResult(
    val relativePath: String,
    val lines: List<String> = emptyList(),
    val isBinary: Boolean = false,
    val truncated: Boolean = false,
    val sizeBytes: Long = 0L,
    val error: String? = null,
)

internal val WORKSPACE_IGNORED_ENTRIES: Set<String> = setOf(
    ".git",
    ".gradle",
    "build",
    "node_modules",
    "target",
    ".idea",
)

private val SEARCH_EXTRA_IGNORED_DIRS: Set<String> = setOf(
    ".kotlin",
    ".venv",
    "__pycache__",
    ".pytest_cache",
    ".ruff_cache",
    "DerivedData",
    "XCFrameworks",
    "Frameworks",
    "Pods",
    "out",
    "dist",
    ".next",
    ".nuxt",
    ".turbo",
    ".cache",
)

private const val MAX_SEARCH_WALK_DEPTH = 12
private const val MAX_SEARCH_VISITED_ENTRIES = 15_000
private const val FILE_INDEX_TTL_MS = 10_000L
private const val MAX_PREVIEW_READ_BYTES = 512_000
private const val BINARY_PROBE_BYTES = 8_192
private const val MAC_DIR_DIALOG_PROPERTY = "apple.awt.fileDialogForDirectories"

private data class CachedWorkspaceFiles(
    val loadedAtMs: Long,
    val relativePaths: List<String>,
)

private val workspaceFileIndexCache = ConcurrentHashMap<Path, CachedWorkspaceFiles>()
private val nativeFolderPickerBusy = AtomicBoolean(false)

/** Clears any cached file search index for [root] so the next query rescans disk. */
fun invalidateWorkspaceFileCache(root: Path) {
    workspaceFileIndexCache.remove(root.toAbsolutePath().normalize())
}

/**
 * Resolves [relativePath] strictly within [root], throwing [IllegalArgumentException] on
 * lexical `..` traversal, absolute escapes, or symlink escapes outside [root].
 */
fun resolveWorkspacePath(root: Path, relativePath: String): Path {
    val normalizedRoot = root.toAbsolutePath().normalize()
    val trimmed = relativePath.trim()
    if (trimmed.isEmpty() || trimmed == ".") return normalizedRoot
    val candidate = normalizedRoot.resolve(trimmed).normalize()
    require(candidate.startsWith(normalizedRoot)) {
        "Path escapes workspace root: $relativePath"
    }
    if (Files.exists(normalizedRoot) && Files.exists(candidate)) {
        val realRoot = normalizedRoot.toRealPath()
        val realCandidate = candidate.toRealPath()
        require(realCandidate.startsWith(realRoot)) {
            "Resolved path escapes workspace root: $relativePath"
        }
    }
    return candidate
}

/** Lists immediate children of [relativeDir] under [root], sorted directories-first alphabetically. */
suspend fun listDirectory(
    root: Path,
    relativeDir: String = "",
): List<FileTreeEntry> = withContext(Dispatchers.IO) {
    val normalizedRoot = root.toAbsolutePath().normalize()
    val targetDir = resolveWorkspacePath(normalizedRoot, relativeDir)
    if (!Files.isDirectory(targetDir)) return@withContext emptyList()
    Files.list(targetDir).use { stream ->
        stream
            .toList()
            .mapNotNull { entry -> toFileTreeEntry(normalizedRoot, entry) }
            .sortedWith(compareBy<FileTreeEntry>({ !it.isDirectory }, { it.name.lowercase() }, { it.name }))
    }
}

private fun toFileTreeEntry(normalizedRoot: Path, entry: Path): FileTreeEntry? {
    val name = entry.fileName?.toString().orEmpty()
    if (name.isEmpty() || name in WORKSPACE_IGNORED_ENTRIES) return null
    val attrs = runCatching { Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
    val isDir = attrs?.isDirectory ?: Files.isDirectory(entry)
    val size = if (isDir) 0L else (attrs?.size() ?: runCatching { Files.size(entry) }.getOrDefault(0L))
    val rel = normalizedRoot.relativize(entry.toAbsolutePath().normalize()).toString().replace('\\', '/')
    return FileTreeEntry(name = name, relativePath = rel, isDirectory = isDir, sizeBytes = size)
}

/** Fast bounded workspace file search backed by a short-TTL in-memory index for instant `@file` & quick open. */
suspend fun searchWorkspaceFiles(
    root: Path,
    query: String,
    limit: Int = 24,
): List<String> = withContext(Dispatchers.IO) {
    if (limit <= 0) return@withContext emptyList()
    val normalizedRoot = root.toAbsolutePath().normalize()
    if (!Files.isDirectory(normalizedRoot)) return@withContext emptyList()
    val files = loadOrScanWorkspaceFileIndex(normalizedRoot)
    val trimmedQuery = query.trim()
    files.mapNotNull { rel ->
        val score = scoreWorkspaceFileMatch(rel, trimmedQuery)
        if (score > 0) rel to score else null
    }
        .sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.length }.thenBy { it.first })
        .take(limit)
        .map { it.first }
}

private fun loadOrScanWorkspaceFileIndex(normalizedRoot: Path): List<String> {
    val now = System.currentTimeMillis()
    val cached = workspaceFileIndexCache[normalizedRoot]
    if (cached != null && now - cached.loadedAtMs < FILE_INDEX_TTL_MS) return cached.relativePaths
    val scanned = scanWorkspaceRelativePaths(normalizedRoot)
    workspaceFileIndexCache[normalizedRoot] = CachedWorkspaceFiles(loadedAtMs = now, relativePaths = scanned)
    return scanned
}

private fun scanWorkspaceRelativePaths(normalizedRoot: Path): List<String> {
    val paths = mutableListOf<String>()
    var visited = 0
    val visitor = object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (++visited > MAX_SEARCH_VISITED_ENTRIES) return FileVisitResult.TERMINATE
            if (dir == normalizedRoot) return FileVisitResult.CONTINUE
            val name = dir.fileName?.toString().orEmpty()
            return if (name in WORKSPACE_IGNORED_ENTRIES || name in SEARCH_EXTRA_IGNORED_DIRS) {
                FileVisitResult.SKIP_SUBTREE
            } else {
                FileVisitResult.CONTINUE
            }
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (++visited > MAX_SEARCH_VISITED_ENTRIES) return FileVisitResult.TERMINATE
            paths += normalizedRoot.relativize(file).toString().replace('\\', '/')
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult =
            FileVisitResult.CONTINUE
    }
    Files.walkFileTree(normalizedRoot, EnumSet.noneOf(FileVisitOption::class.java), MAX_SEARCH_WALK_DEPTH, visitor)
    return paths
}

/** Pure relevance scorer for workspace file search queries (0 means non-match). */
internal fun scoreWorkspaceFileMatch(relativePath: String, query: String): Int {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return 10
    val lowerPath = relativePath.lowercase()
    val fileName = lowerPath.substringAfterLast('/')
    if (fileName == q) return 1000
    if (fileName.startsWith(q)) return 850
    if (fileName.contains(q)) return 700
    if (lowerPath.contains(q)) return 550
    val tokens = q.split(' ', '/', '\\', '-', '_').filter { it.isNotEmpty() }
    if (tokens.size > 1 && tokens.all { lowerPath.contains(it) }) return 420
    return if (isOrderedSubsequence(lowerPath, q)) 250 else 0
}

private fun isOrderedSubsequence(target: String, needle: String): Boolean {
    var cursor = 0
    for (ch in needle) {
        val found = target.indexOf(ch, startIndex = cursor)
        if (found < 0) return false
        cursor = found + 1
    }
    return true
}

/** Reads a UTF-8 safe bounded preview of [relativePath] inside [root] with binary detection. */
suspend fun readFilePreview(
    root: Path,
    relativePath: String,
    maxChars: Int = 100_000,
): FilePreviewResult = withContext(Dispatchers.IO) {
    val normalizedRoot = root.toAbsolutePath().normalize()
    val target = resolveWorkspacePath(normalizedRoot, relativePath)
    val cleanRel = normalizedRoot.relativize(target).toString().replace('\\', '/')
    if (!Files.exists(target)) {
        return@withContext FilePreviewResult(relativePath = cleanRel, error = "File not found")
    }
    if (Files.isDirectory(target)) {
        return@withContext FilePreviewResult(relativePath = cleanRel, error = "Path is a directory")
    }
    readValidatedFilePreview(target, cleanRel, maxChars.coerceAtLeast(1))
}

private fun readValidatedFilePreview(
    target: Path,
    cleanRel: String,
    maxChars: Int,
): FilePreviewResult {
    val sizeBytes = runCatching { Files.size(target) }.getOrDefault(0L)
    val byteBudget = minOf(maxChars.toLong() * 4L, MAX_PREVIEW_READ_BYTES.toLong()).toInt().coerceAtLeast(1024)
    val bytes = readBoundedBytes(target, byteBudget)
    if (isLikelyBinary(bytes)) {
        return FilePreviewResult(relativePath = cleanRel, isBinary = true, sizeBytes = sizeBytes)
    }
    val decoded = decodeUtf8Lenient(bytes)
    val truncated = decoded.length > maxChars || sizeBytes > bytes.size.toLong()
    val body = if (decoded.length > maxChars) decoded.substring(0, maxChars) else decoded
    val lines = if (body.isEmpty()) emptyList() else body.split('\n').map { it.removeSuffix("\r") }
    return FilePreviewResult(
        relativePath = cleanRel,
        lines = lines,
        isBinary = false,
        truncated = truncated,
        sizeBytes = sizeBytes,
    )
}

internal fun readBoundedBytes(file: Path, maxBytes: Int): ByteArray {
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(maxBytes)
        var offset = 0
        while (offset < maxBytes) {
            val read = input.read(buffer, offset, maxBytes - offset)
            if (read <= 0) break
            offset += read
        }
        return if (offset == buffer.size) buffer else buffer.copyOf(offset)
    }
}

internal fun isLikelyBinary(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    val probeLen = minOf(bytes.size, BINARY_PROBE_BYTES)
    var suspicious = 0
    for (i in 0 until probeLen) {
        val b = bytes[i].toInt() and 0xFF
        if (b == 0) return true
        if (b < 0x09 || (b in 0x0E..0x1F)) suspicious++
    }
    return suspicious * 10 > probeLen * 3
}

internal fun decodeUtf8Lenient(bytes: ByteArray): String {
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    return decoder.decode(ByteBuffer.wrap(bytes)).toString()
}

/**
 * Non-blocking suspend wrapper around the OS native folder picker (single-flight guarded, parented
 * to the active window frame, and properly disposing native AWT/AppKit peers after close).
 */
suspend fun pickWorkspaceDirectoryNativeAsync(
    initialDir: Path? = null,
    title: String = "Select Workspace Folder",
): Path? {
    if (GraphicsEnvironment.isHeadless()) return null
    if (!nativeFolderPickerBusy.compareAndSet(false, true)) return null
    val deferred = CompletableDeferred<Path?>()
    val isMac = System.getProperty("os.name", "").lowercase().contains("mac")
    val startDir = resolveNativePickerInitialDir(initialDir)
    EventQueue.invokeLater {
        try {
            val owner = activeAwtOwnerFrame()
            deferred.complete(if (isMac) pickDirectoryMac(startDir, owner, title) else pickDirectorySwing(startDir, owner, title))
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
        } finally {
            nativeFolderPickerBusy.set(false)
        }
    }
    return deferred.await()
}

/**
 * Synchronous OS folder picker fallback: uses macOS native `java.awt.FileDialog` (`NSOpenPanel`)
 * with `apple.awt.fileDialogForDirectories` restored in `finally`, falling back to `JFileChooser`
 * on non-macOS systems. Returns `null` when cancelled or running headless.
 */
fun pickWorkspaceDirectoryNative(
    initialDir: Path? = null,
    title: String = "Select Workspace Folder",
): Path? {
    if (GraphicsEnvironment.isHeadless()) return null
    if (!nativeFolderPickerBusy.compareAndSet(false, true)) return null
    val isMac = System.getProperty("os.name", "").lowercase().contains("mac")
    val startDir = resolveNativePickerInitialDir(initialDir)
    var chosen: Path? = null
    val task = {
        val owner = activeAwtOwnerFrame()
        chosen = if (isMac) pickDirectoryMac(startDir, owner, title) else pickDirectorySwing(startDir, owner, title)
    }
    return try {
        if (SwingUtilities.isEventDispatchThread()) task() else SwingUtilities.invokeAndWait(task)
        chosen
    } finally {
        nativeFolderPickerBusy.set(false)
    }
}

internal fun resolveNativePickerInitialDir(initialDir: Path?): Path? {
    val norm = initialDir?.toAbsolutePath()?.normalize() ?: return null
    if (!Files.isDirectory(norm)) return null
    return norm.parent?.takeIf { Files.isDirectory(it) } ?: norm
}

private fun activeAwtOwnerFrame(): Frame? =
    Frame.getFrames().firstOrNull { it.isShowing && it.isActive } ?: Frame.getFrames().firstOrNull { it.isShowing }

private fun pickDirectoryMac(initialDir: Path?, owner: Frame?, title: String): Path? {
    val previous = System.getProperty(MAC_DIR_DIALOG_PROPERTY)
    var dialog: FileDialog? = null
    return try {
        System.setProperty(MAC_DIR_DIALOG_PROPERTY, "true")
        dialog = FileDialog(owner, title, FileDialog.LOAD).apply {
            isMultipleMode = false
            if (initialDir != null && Files.isDirectory(initialDir)) {
                directory = initialDir.toAbsolutePath().normalize().toString()
            }
        }
        dialog.isVisible = true
        val dir = dialog.directory ?: return null
        val file = dialog.file
        val selected = (if (file.isNullOrBlank()) Path.of(dir) else Path.of(dir, file)).toAbsolutePath().normalize()
        if (Files.isDirectory(selected)) selected else selected.parent
    } finally {
        runCatching { dialog?.dispose() }
        if (previous == null) System.clearProperty(MAC_DIR_DIALOG_PROPERTY)
        else System.setProperty(MAC_DIR_DIALOG_PROPERTY, previous)
    }
}

private fun pickDirectorySwing(initialDir: Path?, owner: Frame?, title: String): Path? {
    val chooser = JFileChooser(initialDir?.takeIf { Files.isDirectory(it) }?.toFile()).apply {
        dialogTitle = title
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        isAcceptAllFileFilterUsed = false
    }
    if (chooser.showOpenDialog(owner) != JFileChooser.APPROVE_OPTION) return null
    return chooser.selectedFile?.toPath()?.toAbsolutePath()?.normalize()
}
