package cc.noharry.bothy.desktop.tools.fs

import cc.noharry.agent.vfs.CompiledVfsGlob
import cc.noharry.agent.vfs.VFS_ENTRY_DIR
import cc.noharry.agent.vfs.VFS_ENTRY_FILE
import cc.noharry.agent.vfs.VfsEntry
import cc.noharry.agent.vfs.VfsListResult
import cc.noharry.agent.vfs.VfsReadResult
import cc.noharry.agent.vfs.VfsSearchMatch
import cc.noharry.agent.vfs.VfsSearchOptions
import cc.noharry.agent.vfs.VfsSearchResult
import cc.noharry.agent.vfs.VfsSource
import cc.noharry.agent.vfs.VfsStat
import cc.noharry.agent.vfs.VfsStatResult
import cc.noharry.agent.vfs.VfsWriteMode
import cc.noharry.agent.vfs.VfsWriteResult
import cc.noharry.agent.vfs.VfsGlobMatcher
import cc.noharry.agent.vfs.VfsSearchMatcher
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Strictly read-only [VfsSource] exposing external absolute host paths under `/host` when OS sandboxing is disabled.
 *
 * Enforces canonical [protectedRoots] denial (preventing reads of runtime storage, `.bothy`, or secret stores even via
 * symlinks), binary rejection, UTF-8 safe window slicing, and bounded search budgets. Writes are unconditionally denied.
 */
class DesktopExternalReadOnlyVfsSource(
    protectedRoots: Set<Path> = emptySet(),
) : VfsSource {
    private val normalizedProtected: Set<Path> = protectedRoots
        .map { p -> runCatching { p.toRealPath().normalize() }.getOrElse { p.toAbsolutePath().normalize() } }
        .toSet()

    override suspend fun list(relativePath: String): VfsListResult {
        val target = resolveHostPath(relativePath)
            ?: return VfsListResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, "Invalid host path '$relativePath'.", retryable = false)
        if (isProtected(target)) return VfsListResult.Error(WorkspacePathCodes.PATH_PROTECTED, "Access to protected path '/$relativePath' is forbidden.", retryable = false)
        return try {
            if (!Files.exists(target)) return VfsListResult.NotFound
            if (!Files.isDirectory(target)) {
                return VfsListResult.Error(WorkspacePathCodes.PATH_NOT_DIRECTORY, "Path '/$relativePath' is not a directory.", retryable = false)
            }
            val entries = mutableListOf<VfsEntry>()
            Files.newDirectoryStream(target).use { stream ->
                for (child in stream) {
                    val name = child.fileName?.toString() ?: continue
                    if (isProtected(child)) continue
                    val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java) }.getOrNull() ?: continue
                    if (!attrs.isRegularFile && !attrs.isDirectory) continue
                    val mod = attrs.lastModifiedTime().toMillis().takeIf { it > 0L }
                    val size = if (attrs.isRegularFile) attrs.size() else null
                    entries += VfsEntry(name, if (attrs.isDirectory) VFS_ENTRY_DIR else VFS_ENTRY_FILE, "${mod ?: 0L}:${size ?: 0L}", size, mod)
                }
            }
            VfsListResult.Entries(entries.sortedBy { it.name })
        } catch (_: NoSuchFileException) {
            VfsListResult.NotFound
        } catch (e: IOException) {
            VfsListResult.Error("FS_ERROR", e.message ?: "Filesystem error while listing host directory.", retryable = false)
        }
    }

    override suspend fun stat(relativePath: String): VfsStatResult {
        val target = resolveHostPath(relativePath)
            ?: return VfsStatResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, "Invalid host path '$relativePath'.", retryable = false)
        if (isProtected(target)) return VfsStatResult.Error(WorkspacePathCodes.PATH_PROTECTED, "Access to protected path '/$relativePath' is forbidden.", retryable = false)
        return try {
            val attrs = Files.readAttributes(target, BasicFileAttributes::class.java)
            val mod = attrs.lastModifiedTime().toMillis().takeIf { it > 0L }
            val size = if (attrs.isRegularFile) attrs.size() else null
            VfsStatResult.Found(VfsStat(if (attrs.isDirectory) VFS_ENTRY_DIR else VFS_ENTRY_FILE, "${mod ?: 0L}:${size ?: 0L}", size, mod))
        } catch (_: NoSuchFileException) {
            VfsStatResult.NotFound
        } catch (e: IOException) {
            VfsStatResult.Error("FS_ERROR", e.message ?: "Filesystem error while inspecting host path.", retryable = false)
        }
    }

    override suspend fun read(relativePath: String, offset: Long, maxBytes: Int): VfsReadResult {
        currentCoroutineContext().ensureActive()
        if (offset < 0L || maxBytes <= 0) return VfsReadResult.InvalidPath
        val target = resolveHostPath(relativePath)
            ?: return VfsReadResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, "Invalid host path '$relativePath'.", retryable = false)
        if (isProtected(target)) return VfsReadResult.Error(WorkspacePathCodes.PATH_PROTECTED, "Access to protected path '/$relativePath' is forbidden.", retryable = false)
        return try {
            val attrs = Files.readAttributes(target, BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) {
                return VfsReadResult.Error(WorkspacePathCodes.PATH_NOT_FILE, "Path '/$relativePath' is not a regular file.", retryable = false)
            }
            Files.newByteChannel(target, setOf(READ)).use { ch ->
                val sample = readAtMost(ch, BINARY_SAMPLE_BYTES)
                if (sample.any { it.toInt() == 0 }) return VfsReadResult.BinaryUnsupported
                val totalLength = ch.size()
                val modMillis = attrs.lastModifiedTime().toMillis().takeIf { it > 0L }
                if (offset >= totalLength) {
                    return VfsReadResult.Found("", 0, totalLength, revision = null, sizeBytes = totalLength, modifiedAtMillis = modMillis)
                }
                ch.position(offset)
                var raw = readAtMost(ch, maxBytes)
                if (raw.isNotEmpty() && offset > 0L && (raw[0].toInt() and 0xC0) == 0x80) {
                    return VfsReadResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, "Read offset lands inside a multi-byte UTF-8 character.", retryable = false)
                }
                if (raw.isNotEmpty() && offset + raw.size < totalLength) {
                    val need = utf8SeqLen(raw[0].toInt() and 0xFF)
                    if (raw.size < need) raw = raw + readAtMost(ch, need - raw.size)
                }
                val safeLen = if (offset + raw.size < totalLength) completeUtf8PrefixLen(raw) else raw.size
                val bytes = if (safeLen == raw.size) raw else raw.copyOf(safeLen)
                VfsReadResult.Found(bytes.toString(Charsets.UTF_8), bytes.size, totalLength, revision = null, sizeBytes = totalLength, modifiedAtMillis = modMillis)
            }
        } catch (_: NoSuchFileException) {
            VfsReadResult.NotFound
        } catch (e: IOException) {
            VfsReadResult.Error("FS_ERROR", e.message ?: "Filesystem error while reading host file.", retryable = false)
        }
    }

    override suspend fun write(relativePath: String, content: String, mode: VfsWriteMode, expectedRevision: String?): VfsWriteResult =
        VfsWriteResult.WriteDenied

    override suspend fun search(relativePath: String, pattern: String, maxMatches: Int, maxScanBytes: Long): VfsSearchResult =
        search(relativePath, pattern, VfsSearchOptions(), maxMatches, maxScanBytes)

    private data class HostFileScanOutcome(
        val scannedBytes: Long,
        val truncated: Boolean = false,
        val reason: String? = null,
    )

    override suspend fun search(
        relativePath: String,
        pattern: String,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
    ): VfsSearchResult {
        if (pattern.isEmpty() || maxMatches < 0) return VfsSearchResult.InvalidPattern
        val target = resolveHostPath(relativePath)
            ?: return VfsSearchResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, "Invalid host path '$relativePath'.", retryable = false)
        if (isProtected(target)) return VfsSearchResult.Error(WorkspacePathCodes.PATH_PROTECTED, "Access to protected path '/$relativePath' is forbidden.", retryable = false)
        if (!Files.exists(target)) return VfsSearchResult.NotFound
        if (maxMatches == 0) return VfsSearchResult.Matches(emptyList(), 0L)
        val matcher = runCatching { VfsSearchMatcher(pattern, ignoreCase = options.ignoreCase) }.getOrElse { return VfsSearchResult.InvalidPattern }
        val includeGlob = options.include?.let { VfsGlobMatcher.compile(it) ?: return VfsSearchResult.Matches(emptyList(), 0L) }
        val excludeGlob = options.exclude?.let { VfsGlobMatcher.compile(it) }
        val matches = mutableListOf<VfsSearchMatch>()
        var scanned = 0L
        var truncated = false
        var reason: String? = null
        val queue = ArrayDeque<Path>().apply { add(target) }
        val visitedDirs = HashSet<Any>()
        while (queue.isNotEmpty() && !truncated) {
            currentCoroutineContext().ensureActive()
            val cur = queue.removeFirst()
            if (isProtected(cur)) continue
            val attrs = runCatching { Files.readAttributes(cur, BasicFileAttributes::class.java) }.getOrNull() ?: continue
            if (attrs.isDirectory) {
                enqueueSearchChildren(cur, attrs, visitedDirs, queue)
            } else if (attrs.isRegularFile) {
                val out = searchRegularHostFile(cur, attrs, matcher, includeGlob, excludeGlob, options, maxMatches, maxScanBytes, scanned, matches)
                scanned += out.scannedBytes
                if (out.truncated) {
                    truncated = true
                    reason = out.reason
                }
            }
        }
        return VfsSearchResult.Matches(matches, scanned, truncated, reason)
    }

    private fun enqueueSearchChildren(
        cur: Path,
        attrs: BasicFileAttributes,
        visitedDirs: MutableSet<Any>,
        queue: ArrayDeque<Path>,
    ) {
        val key = attrs.fileKey() ?: cur.toAbsolutePath().normalize()
        if (!visitedDirs.add(key)) return
        runCatching {
            Files.newDirectoryStream(cur).use { ds ->
                ds.sortedBy { it.fileName?.toString().orEmpty() }.forEach { child ->
                    val name = child.fileName?.toString().orEmpty()
                    if (name !in SKIP_DIRS && !Files.isSymbolicLink(child)) queue.add(child)
                }
            }
        }
    }

    private fun searchRegularHostFile(
        cur: Path,
        attrs: BasicFileAttributes,
        matcher: VfsSearchMatcher,
        includeGlob: CompiledVfsGlob?,
        excludeGlob: CompiledVfsGlob?,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
        scannedSoFar: Long,
        matches: MutableList<VfsSearchMatch>,
    ): HostFileScanOutcome {
        val displayPath = cur.toAbsolutePath().normalize().toString().replace('\\', '/')
        val relForGlob = displayPath.trimStart('/')
        if (includeGlob != null && !includeGlob.matches(relForGlob)) return HostFileScanOutcome(0L)
        if (excludeGlob != null && excludeGlob.matches(relForGlob)) return HostFileScanOutcome(0L)
        val size = attrs.size()
        if (size > MAX_SEARCH_FILE_BYTES) return HostFileScanOutcome(0L)
        if (scannedSoFar + size > maxScanBytes && scannedSoFar > 0L) {
            return HostFileScanOutcome(0L, truncated = true, reason = "SCAN_BUDGET")
        }
        val bytes = runCatching { Files.readAllBytes(cur) }.getOrNull() ?: return HostFileScanOutcome(0L)
        val readBytes = bytes.size.toLong()
        if (bytes.take(BINARY_SAMPLE_BYTES).any { it.toInt() == 0 }) return HostFileScanOutcome(readBytes)
        val lines = bytes.toString(Charsets.UTF_8).lines()
        val ctx = options.contextLines.coerceIn(0, 20)
        for (idx in lines.indices) {
            if (!matcher.matches(lines[idx])) continue
            val before = if (ctx > 0) lines.subList((idx - ctx).coerceAtLeast(0), idx).map { it.take(240) } else emptyList()
            val after = if (ctx > 0) lines.subList(idx + 1, minOf(lines.size, idx + 1 + ctx)).map { it.take(240) } else emptyList()
            matches += VfsSearchMatch(displayPath, idx + 1, lines[idx].take(240), before, after)
            if (matches.size >= maxMatches) return HostFileScanOutcome(readBytes, truncated = true, reason = "MATCH_LIMIT")
        }
        return HostFileScanOutcome(readBytes)
    }

    override suspend fun deleteTree(relativePath: String): Boolean = false

    private fun resolveHostPath(relativePath: String): Path? {
        if ('\\' in relativePath || ':' in relativePath || relativePath.any { it.isISOControl() }) return null
        val segments = relativePath.trimStart('/').split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) return null
        val posix = if (segments.isEmpty()) "/" else "/" + segments.joinToString("/")
        return try {
            Path.of(posix).toAbsolutePath().normalize()
        } catch (_: InvalidPathException) {
            null
        }
    }

    private fun isProtected(path: Path): Boolean {
        val norm = path.toAbsolutePath().normalize()
        if (normalizedProtected.any { norm == it || norm.startsWith(it) }) return true
        val real = runCatching { path.toRealPath().normalize() }.getOrNull() ?: return false
        return normalizedProtected.any { real == it || real.startsWith(it) }
    }

    private fun readAtMost(ch: java.nio.channels.SeekableByteChannel, maxBytes: Int): ByteArray {
        val buf = ByteBuffer.allocate(maxBytes)
        while (buf.hasRemaining()) {
            val n = ch.read(buf)
            if (n <= 0) break
        }
        return buf.array().copyOf(buf.position())
    }

    private fun utf8SeqLen(lead: Int): Int = when {
        lead < 0x80 -> 1
        (lead and 0xE0) == 0xC0 -> 2
        (lead and 0xF0) == 0xE0 -> 3
        (lead and 0xF8) == 0xF0 -> 4
        else -> 1
    }

    private fun completeUtf8PrefixLen(raw: ByteArray): Int {
        if (raw.isEmpty()) return 0
        var i = raw.size - 1
        var cont = 0
        while (i >= 0 && cont < 3 && (raw[i].toInt() and 0xC0) == 0x80) { i -= 1; cont += 1 }
        if (i < 0) return raw.size
        val need = utf8SeqLen(raw[i].toInt() and 0xFF)
        return if (raw.size - i < need) i else raw.size
    }

    companion object {
        const val HOST_MOUNT_PATH = "/host"
        const val SOURCE_URI = "bothy://desktop-host-ro"
        private const val BINARY_SAMPLE_BYTES = 4096
        private const val MAX_SEARCH_FILE_BYTES = 4L * 1024L * 1024L
        private val SKIP_DIRS = setOf(".git", "node_modules", "__pycache__", ".venv", "proc", "sys", "dev")
    }
}
