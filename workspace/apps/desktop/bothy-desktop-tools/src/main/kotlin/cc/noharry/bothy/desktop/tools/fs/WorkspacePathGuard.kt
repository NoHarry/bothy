package cc.noharry.bothy.desktop.tools.fs

import cc.noharry.agent.vfs.CompiledVfsGlob
import cc.noharry.agent.vfs.VfsGlobMatcher
import cc.noharry.agent.vfs.VfsSearchMatcher
import cc.noharry.agent.vfs.VfsSearchOptions
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.win32.StdCallLibrary
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal data class FileVersion(val key: Any, val sha256: String) {
    constructor(key: Any, bytes: ByteArray) : this(key, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
}

data class GuardedEntry(
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long?,
    val modifiedAtMillis: Long?,
    val revision: String?,
)

data class GuardedTextWindow(
    val text: String,
    val bytesRead: Int,
    val totalBytes: Long,
    val revision: String?,
    val modifiedAtMillis: Long?,
)

data class GuardedSearchMatch(
    val relativePath: String,
    val line: Int,
    val preview: String,
    val contextBefore: List<String> = emptyList(),
    val contextAfter: List<String> = emptyList(),
)

sealed interface GuardedSearchResult {
    data class Matches(
        val matches: List<GuardedSearchMatch>,
        val scannedBytes: Long,
        val truncated: Boolean = false,
        val truncationReason: String? = null,
    ) : GuardedSearchResult
    data object NotFound : GuardedSearchResult
    data object BudgetExceeded : GuardedSearchResult
}

private typealias Directory = SecureDirectoryStream<Path>

/** Paths are display/planning values. Reopen and pin the parent for every filesystem operation. */
class WorkspacePathGuard internal constructor(
    root: Path,
    private val forcePortableMode: Boolean,
    protectedRoots: Set<Path> = emptySet(),
) {
    constructor(root: Path, protectedRoots: Set<Path> = emptySet()) : this(root, forcePortableMode = false, protectedRoots = protectedRoots)

    private val resolvedInputRoot: Path = resolvePathWithFilesystemSemantics(root).let { (anchor, target) ->
        verifyWorkspaceNotInsideProtectedRoots(root, anchor, target, protectedRoots)
        target
    }
    val canonicalRoot: Path = Files.createDirectories(resolvedInputRoot).toRealPath()
    internal val usePortableFs: Boolean = forcePortableMode || Platform.isWindows() || !supportsSecureDirectoryStream()
    private val rootFileKey = readFileKey(canonicalRoot)
    internal val protectedSubtrees: Set<Path> = validateAndNormalizeProtectedRoots(protectedRoots, canonicalRoot)
    internal val allProtectedRoots: Set<Path> = protectedRoots.flatMap { raw ->
        val lex = raw.toAbsolutePath().normalize()
        listOf(lex, canonicalizeNoFollowBestEffort(lex))
    }.toSet()

    /** Test-only deterministic crash-cut hooks for portable 3-way swap recovery tests (always null in production). */
    @Volatile internal var testAfterPortableMove1: (() -> Unit)? = null
    @Volatile internal var testAfterPortableMove2: (() -> Unit)? = null
    @Volatile internal var testAfterPortableMove3: (() -> Unit)? = null

    /** Test-only hook exercising the native Windows ReplaceFileW branch (including ERROR_UNABLE_TO_MOVE_REPLACEMENT_2). */
    @Volatile internal var testWindowsReplaceOverride: ((destination: Path, replacement: Path, backup: Path) -> Boolean)? = null

    fun isProtectedPath(path: Path): Boolean {
        val norm = path.toAbsolutePath().normalize()
        return protectedSubtrees.any { norm == it || norm.startsWith(it) }
    }

    /** Checks ALL declared protected roots (including outside-workspace storage and home roots) after canonical resolution. */
    fun isExternalProtectedPath(path: Path): Boolean {
        val norm = path.toAbsolutePath().normalize()
        if (allProtectedRoots.any { norm == it || norm.startsWith(it) }) return true
        val real = runCatching { path.toRealPath().normalize() }.getOrNull() ?: return false
        return allProtectedRoots.any { real == it || real.startsWith(it) }
    }

    private fun readFileKey(path: Path): Any {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        check(attrs.isDirectory) { "Workspace root is no longer a directory." }
        return fileIdentity(path, attrs) ?: error("Workspace root identity unavailable.")
    }

    internal fun fileIdentity(path: Path, attrs: BasicFileAttributes): Any? {
        if (!forcePortableMode) {
            attrs.fileKey()?.let { return it }
        }
        if (Platform.isWindows()) {
            WindowsFs.readFileId(path)?.let { return it }
        }
        if (usePortableFs) {
            return PortableFileIdentity(
                isDirectory = attrs.isDirectory,
                creationMillis = attrs.creationTime().toMillis(),
                size = if (attrs.isDirectory) 0L else attrs.size(),
                lastModifiedMillis = if (attrs.isDirectory) 0L else attrs.lastModifiedTime().toMillis(),
            )
        }
        return null
    }

    fun verifyRootUnchanged() {
        check(readFileKey(canonicalRoot) == rootFileKey) { "Workspace root identity changed." }
    }

    fun supportsSecureDirectoryStream() = !forcePortableMode && Files.newDirectoryStream(canonicalRoot).use { it is Directory }

    fun relativeDisplay(path: Path): String =
        canonicalRoot.relativize(path).toString().replace('\\', '/').ifEmpty { "." }

    /**
     * Resolves a strictly workspace-relative path (as produced by a `/workspace` VFS mount) into a canonical child path
     * or [canonicalRoot] when [relativePath] is empty. Never strips `/workspace/` a second time.
     */
    fun resolveRelativeOrRoot(relativePath: String): Path {
        if (relativePath.isEmpty()) return canonicalRoot
        if (relativePath.startsWith("/") || relativePath.startsWith("\\")) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Expected a relative workspace path, got '$relativePath'.",
            )
        }
        val segments = parseRelativeSegments(relativePath, allowTrailingSlash = true)
        return resolveSegments(segments)
    }

    /**
     * Resolves a user/model-supplied workspace path (project-relative, `./...`, `/workspace/...`, or a real host
     * absolute path contained within [canonicalRoot]) to a physical [Path] inside [canonicalRoot].
     */
    fun parsePathOrRoot(raw: String?): Path {
        if (raw == null || raw.isBlank()) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_EMPTY,
                message = "Workspace path must not be empty.",
                hint = "Provide a path relative to the workspace root (e.g. 'src/main.kt') or under '/workspace/'.",
            )
        }
        val trimmed = raw
        if (trimmed.any { it.isISOControl() }) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Workspace path contains disallowed control characters.",
            )
        }
        if (trimmed.startsWith("\\\\") || trimmed.startsWith("//")) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "UNC or network paths are not allowed: '$trimmed'.",
                hint = "Use a path relative to the workspace root or under '/workspace/'.",
            )
        }

        if (isWindowsDriveAbsolute(trimmed)) {
            return parseWindowsAbsolutePath(trimmed)
        }
        if (trimmed.startsWith("/")) {
            return parsePosixOrVirtualAbsolutePath(trimmed)
        }
        val segments = parseRelativeSegments(trimmed, allowTrailingSlash = true)
        return resolveSegments(segments)
    }

    internal fun parsePath(raw: String): Path {
        val resolved = parsePathOrRoot(raw)
        if (resolved == canonicalRoot) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_NOT_FILE,
                message = "Path '$raw' refers to the workspace root directory, not a file.",
                hint = "Provide a file path inside the workspace (e.g. 'README.md' or '/workspace/README.md').",
            )
        }
        return resolved
    }

    /** Maps a user/model path to a canonical VFS path under `/workspace` (or `/workspace` itself when [allowRoot]). */
    fun toVirtualWorkspacePath(raw: String, allowRoot: Boolean): String {
        val resolved = if (allowRoot) parsePathOrRoot(raw) else parsePath(raw)
        if (resolved == canonicalRoot) return "/workspace"
        val rel = canonicalRoot.relativize(resolved).toString().replace('\\', '/')
        return "/workspace/$rel"
    }

    fun resolveExistingDirectory(rawPath: String?): Path {
        verifyRootUnchanged()
        if (rawPath.isNullOrBlank()) return canonicalRoot
        val resolved = parsePathOrRoot(rawPath)
        val attrs = statOrRoot(resolved)
            ?: throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_NOT_FOUND,
                message = "Directory does not exist inside workspace: '$rawPath'.",
                hint = "Use a directory path relative to the workspace root or '/workspace'.",
            )
        if (!attrs.isDirectory) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_NOT_DIRECTORY,
                message = "Path '$rawPath' is not a directory.",
            )
        }
        return resolved
    }

    fun resolveExistingFile(rawPath: String): Path {
        val resolved = parsePath(rawPath)
        val attrs = stat(resolved)
            ?: throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_NOT_FOUND,
                message = "File does not exist inside workspace: '$rawPath'.",
                hint = "Inspect existing files with list_dir or grep before editing.",
            )
        if (!attrs.isRegularFile) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_NOT_FILE,
                message = "Path '$rawPath' is not a regular file.",
            )
        }
        return resolved
    }

    fun resolveTargetPath(rawPath: String): Path = parsePath(rawPath).also { stat(it) }

    private fun isWindowsDriveAbsolute(raw: String): Boolean =
        raw.length >= 3 && raw[0].isLetter() && raw[1] == ':' && (raw[2] == '\\' || raw[2] == '/')

    private fun parseWindowsAbsolutePath(raw: String): Path {
        if (!Platform.isWindows()) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Windows drive path '$raw' is not valid on this host workspace '${canonicalRoot}'.",
                hint = "Use a forward-slash relative path inside the workspace or '/workspace/...'.",
            )
        }
        val tail = raw.substring(3)
        if (':' in tail) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Path '$raw' contains a disallowed ':' after the drive prefix.",
            )
        }
        val rawSegments = splitAndRejectTraversal(tail.replace('\\', '/'), allowTrailingSlash = true)
        val candidate = try {
            Path.of(raw).toAbsolutePath().normalize()
        } catch (e: Exception) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Invalid Windows path '$raw': ${e.message ?: "malformed path"}.",
                cause = e,
            )
        }
        val rel = relativizeContainedHostPath(candidate, raw)
            ?: throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Path '$raw' is outside workspace '${canonicalRoot}'.",
                hint = "Use a path relative to the workspace root or under '/workspace/'.",
            )
        // Re-validate every workspace-relative segment against portable segment rules.
        if (rel.isEmpty()) return canonicalRoot
        val segments = parseRelativeSegments(rel, allowTrailingSlash = false)
        // Preserve raw segment validation on the tail inside the workspace.
        rawSegments.takeLast(segments.size).forEach { validateSegment(it) }
        return resolveSegments(segments)
    }

    private fun parsePosixOrVirtualAbsolutePath(raw: String): Path {
        if ('\\' in raw || ':' in raw) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Path '$raw' contains disallowed backslash or colon characters.",
                hint = "Use forward slashes with a workspace-relative path or '/workspace/...'.",
            )
        }
        // Validate syntax and forbid '..' before any Path.normalize().
        val allSegments = splitAndRejectTraversal(raw.removePrefix("/"), allowTrailingSlash = true)
        val normalizedPosix = if (allSegments.isEmpty()) "/" else "/" + allSegments.joinToString("/")

        val virtualRel: String? = when {
            normalizedPosix == "/workspace" -> ""
            normalizedPosix.startsWith("/workspace/") -> normalizedPosix.removePrefix("/workspace/")
            else -> null
        }

        val physicalRel: String? = if (!Platform.isWindows()) {
            val candidate = try {
                Path.of(normalizedPosix)
            } catch (_: Exception) {
                null
            }
            candidate?.let { relativizeContainedHostPath(it, raw) }
        } else {
            null
        }

        if (virtualRel != null && physicalRel != null && virtualRel != physicalRel) {
            val suggested = physicalRel.ifEmpty { "." }
            throw WorkspacePathException(
                code = WorkspacePathCodes.AMBIGUOUS_WORKSPACE_PATH,
                message = "Path '$raw' is ambiguous because workspace root '${canonicalRoot}' lives under '/workspace'.",
                hint = "Use a project-relative path such as '$suggested' instead.",
            )
        }

        val chosenRel = virtualRel ?: physicalRel ?: run {
            val suggestion = raw.trimStart('/')
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Path '$raw' is outside workspace '${canonicalRoot}'.",
                hint = if (suggestion.isNotEmpty()) {
                    "Use a path inside the workspace such as '$suggestion' or '/workspace/$suggestion'."
                } else {
                    "Use a path relative to the workspace root or under '/workspace/'."
                },
            )
        }
        if (chosenRel.isEmpty()) return canonicalRoot
        val relSegments = parseRelativeSegments(chosenRel, allowTrailingSlash = false)
        return resolveSegments(relSegments)
    }

    private fun relativizeContainedHostPath(candidate: Path, rawForError: String): String? {
        val relPath = when {
            candidate.startsWith(canonicalRoot) -> canonicalRoot.relativize(candidate)
            resolvedInputRoot != canonicalRoot && candidate.startsWith(resolvedInputRoot) ->
                resolvedInputRoot.relativize(candidate)
            else -> return null
        }
        val relText = relPath.toString().replace('\\', '/')
        if (relText == "..") {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Path '$rawForError' is outside workspace '${canonicalRoot}'.",
            )
        }
        return relText
    }

    private fun parseRelativeSegments(relative: String, allowTrailingSlash: Boolean): List<String> {
        if ('\\' in relative || ':' in relative) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Path '$relative' contains disallowed backslash or colon characters.",
                hint = "Use forward-slash relative paths inside the workspace.",
            )
        }
        val segments = splitAndRejectTraversal(relative, allowTrailingSlash)
        segments.forEach(::validateSegment)
        return segments
    }

    private fun splitAndRejectTraversal(rawBody: String, allowTrailingSlash: Boolean): List<String> {
        if (rawBody.isEmpty()) return emptyList()
        val body = if (allowTrailingSlash && rawBody.endsWith('/')) {
            val stripped = rawBody.dropLast(1)
            if (stripped.endsWith('/')) {
                throw WorkspacePathException(
                    code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                    message = "Path contains empty segments ('//').",
                )
            }
            stripped
        } else {
            rawBody
        }
        if (body.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        for (part in body.split('/')) {
            if (part.isEmpty()) {
                throw WorkspacePathException(
                    code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                    message = "Path contains empty segments ('//').",
                )
            }
            if (part == "..") {
                throw WorkspacePathException(
                    code = WorkspacePathCodes.PATH_TRAVERSAL,
                    message = "Parent directory traversal ('..') is forbidden.",
                    hint = "Use a normalized path inside the workspace.",
                )
            }
            if (part == ".") continue
            out += part
        }
        return out
    }

    private fun validateSegment(part: String) {
        if (part.isBlank() || part.any { it.isISOControl() }) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Path segment '$part' is blank or contains control characters.",
            )
        }
        if (part.endsWith('.') || part.endsWith(' ')) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Path segment '$part' must not end with a dot or space.",
            )
        }
        if (reserved.matches(part.substringBefore('.').trimEnd())) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_RESERVED_NAME,
                message = "Reserved device filename: '$part'.",
            )
        }
    }

    private fun resolveSegments(segments: List<String>): Path {
        var current = canonicalRoot
        for (segment in segments) {
            current = current.resolve(segment)
        }
        if (!current.startsWith(canonicalRoot) || current != current.normalize()) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Resolved path escapes workspace '${canonicalRoot}'.",
            )
        }
        return current
    }

    private fun <T> at(path: Path, action: (Directory?, Path) -> T): T {
        if (!path.startsWith(canonicalRoot) || path == canonicalRoot || path != path.normalize()) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Path '${path}' is not a valid child of workspace '${canonicalRoot}'.",
            )
        }
        if (isProtectedPath(path)) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_PROTECTED,
                message = "Access to protected runtime storage path '${relativeDisplay(path)}' is forbidden.",
            )
        }
        verifyRootUnchanged()
        Files.newDirectoryStream(canonicalRoot).use { stream ->
            val secure = if (forcePortableMode) null else stream as? Directory
            if (secure != null) {
                val attrs = secure.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
                check(attrs.fileKey() == rootFileKey) { "Workspace root replaced." }
            }
            val opened = mutableListOf<Directory>()
            var dir = secure
            var cursor = canonicalRoot
            try {
                for (part in canonicalRoot.relativize(path.parent)) {
                    if (part.toString().isEmpty()) continue
                    cursor = cursor.resolve(part)
                    val name = if (dir == null) cursor else part
                    if (!attributes(dir, name).isDirectory) {
                        throw WorkspacePathException(
                            code = WorkspacePathCodes.PATH_NOT_DIRECTORY,
                            message = "Expected a real directory at '${relativeDisplay(cursor)}'.",
                        )
                    }
                    dir = dir?.newDirectoryStream(part, NOFOLLOW_LINKS)?.also { opened.add(it) }
                }
                return action(dir, if (dir == null) path else path.fileName)
            } finally {
                opened.asReversed().forEach { it.close() }
            }
        }
    }

    private fun <T> atDirectory(dirPath: Path, action: (Directory?, Path) -> T): T {
        if (!dirPath.startsWith(canonicalRoot) || dirPath != dirPath.normalize()) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Path '$dirPath' is outside workspace '${canonicalRoot}'.",
            )
        }
        if (isProtectedPath(dirPath)) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_PROTECTED,
                message = "Access to protected runtime storage directory '${relativeDisplay(dirPath)}' is forbidden.",
            )
        }
        verifyRootUnchanged()
        Files.newDirectoryStream(canonicalRoot).use { stream ->
            val secure = if (forcePortableMode) null else stream as? Directory
            if (secure != null) {
                val attrs = secure.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
                check(attrs.fileKey() == rootFileKey) { "Workspace root replaced." }
            }
            if (dirPath == canonicalRoot) {
                return action(secure, canonicalRoot)
            }
            val opened = mutableListOf<Directory>()
            var dir = secure
            var cursor = canonicalRoot
            try {
                for (part in canonicalRoot.relativize(dirPath)) {
                    if (part.toString().isEmpty()) continue
                    cursor = cursor.resolve(part)
                    val name = if (dir == null) cursor else part
                    if (!attributes(dir, name).isDirectory) {
                        throw WorkspacePathException(
                            code = WorkspacePathCodes.PATH_NOT_DIRECTORY,
                            message = "Expected a real directory at '${relativeDisplay(cursor)}'.",
                        )
                    }
                    dir = dir?.newDirectoryStream(part, NOFOLLOW_LINKS)?.also { opened.add(it) }
                }
                return action(dir, dirPath)
            } finally {
                opened.asReversed().forEach { it.close() }
            }
        }
    }

    private fun attributes(dir: Directory?, name: Path): BasicFileAttributes {
        val attrs = if (dir == null) Files.readAttributes(name, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        else dir.getFileAttributeView(name, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
        if (attrs.isSymbolicLink) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_SYMLINK_FORBIDDEN,
                message = "Symlinks are forbidden inside the workspace.",
            )
        }
        if (dir == null && Platform.isWindows() && WindowsFs.isReparseLink(name)) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_SYMLINK_FORBIDDEN,
                message = "Symlinks and NTFS junctions are forbidden inside the workspace.",
            )
        }
        return attrs
    }

    internal fun stat(path: Path): BasicFileAttributes? {
        verifyRootUnchanged()
        return try {
            at(path, ::attributes)
        } catch (_: NoSuchFileException) {
            verifyRootUnchanged()
            null
        }
    }

    fun statOrRoot(path: Path): BasicFileAttributes? {
        verifyRootUnchanged()
        if (path == canonicalRoot) {
            return Files.readAttributes(canonicalRoot, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        }
        return stat(path)
    }

    /** Lists regular files and real subdirectories directly inside [dirPath], safely skipping symlinks and patch temp journals. */
    fun listDirectory(dirPath: Path): List<GuardedEntry>? = listDirectoryChecked(dirPath)?.entries

    /** Lists [dirPath] while explicitly reporting whether any entry attribute lookup failed (`complete = false`). */
    fun listDirectoryChecked(dirPath: Path): GuardedDirectoryListing? {
        return try {
            atDirectory(dirPath) { secureDir, realDir ->
                val result = mutableListOf<GuardedEntry>()
                var complete = true
                if (secureDir != null) {
                    for (entry in secureDir) {
                        val fileName = entry.fileName?.toString() ?: continue
                        if (isInternalTempName(fileName)) continue
                        if (isProtectedPath(realDir.resolve(fileName))) continue
                        val attrs = runCatching {
                            secureDir.getFileAttributeView(entry.fileName, BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
                        }.getOrNull()
                        if (attrs == null) {
                            complete = false
                            continue
                        }
                        if (attrs.isSymbolicLink || (!attrs.isRegularFile && !attrs.isDirectory)) continue
                        result += attrs.toGuardedEntry(fileName)
                    }
                } else {
                    Files.newDirectoryStream(realDir).use { stream ->
                        for (entry in stream) {
                            val fileName = entry.fileName?.toString() ?: continue
                            if (isInternalTempName(fileName)) continue
                            if (isProtectedPath(realDir.resolve(fileName))) continue
                            val attrs = runCatching {
                                Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                            }.getOrNull()
                            if (attrs == null) {
                                complete = false
                                continue
                            }
                            if (attrs.isSymbolicLink || (!attrs.isRegularFile && !attrs.isDirectory)) continue
                            if (Platform.isWindows() && WindowsFs.isReparseLink(entry)) continue
                            result += attrs.toGuardedEntry(fileName)
                        }
                    }
                }
                GuardedDirectoryListing(result.sortedBy { it.name }, complete)
            }
        } catch (_: NoSuchFileException) {
            verifyRootUnchanged()
            null
        }
    }

    internal sealed interface GuardedTextReadOutcome {
        data object Binary : GuardedTextReadOutcome
        data class LargeWindow(val window: GuardedTextWindow) : GuardedTextReadOutcome
        class Snapshot(
            val bytes: ByteArray,
            val revision: String,
            val fileKey: Any?,
            val mtimeInstant: java.time.Instant,
            val modifiedAtMillis: Long?,
        ) : GuardedTextReadOutcome
    }

    /**
     * Reads a file for bounded text viewing:
     * - Files `<= MAX_EDITABLE_FILE_BYTES` are read and SHA-256 hashed ONCE into a reusable [GuardedTextReadOutcome.Snapshot]
     *   so multi-chunk line pagination never re-reads or re-hashes the file on every 64 KiB chunk.
     * - Files `> MAX_EDITABLE_FILE_BYTES` read ONLY the requested `[offset, offset + maxBytes)` window with zero whole-file hashing (`revision = null`).
     * - Checks `Thread.currentThread().isInterrupted` during reads for cooperative cancellation.
     */
    internal fun readTextOrSnapshot(path: Path, offset: Long, maxBytes: Int): GuardedTextReadOutcome {
        if (offset < 0L || maxBytes <= 0) {
            throw WorkspacePathException(WorkspacePathCodes.PATH_INVALID_SYNTAX, "Invalid read offset or byte limit.")
        }
        return at(path) { dir, name ->
            val attrs = attributes(dir, name)
            if (!attrs.isRegularFile) {
                throw WorkspacePathException(
                    code = WorkspacePathCodes.PATH_NOT_FILE,
                    message = "Path '${relativeDisplay(path)}' is not a regular file.",
                )
            }
            val options = setOf(READ, NOFOLLOW_LINKS)
            val channel = dir?.newByteChannel(name, options) ?: Files.newByteChannel(name, options)
            channel.use { ch ->
                val sample = readChannelAtMost(ch, BINARY_SAMPLE_BYTES)
                if (sample.any(::isBinaryByte)) return@at GuardedTextReadOutcome.Binary
                val totalLength = ch.size()
                val mtimeInstant = attrs.lastModifiedTime().toInstant()
                val modMillis = attrs.lastModifiedTime().toMillis().takeIf { it > 0L }
                if (totalLength <= MAX_EDITABLE_FILE_BYTES) {
                    val out = java.io.ByteArrayOutputStream(totalLength.toInt().coerceAtLeast(0))
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    if (sample.isNotEmpty()) {
                        out.write(sample)
                        digest.update(sample)
                    }
                    val buf = ByteBuffer.allocate(8192)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw java.io.InterruptedIOException("File read interrupted.")
                        }
                        buf.clear()
                        val n = ch.read(buf)
                        if (n <= 0) break
                        if (out.size().toLong() + n > MAX_EDITABLE_FILE_BYTES) {
                            // File grew past editable cap concurrently: fall back to bounded unhashed window.
                            return@at GuardedTextReadOutcome.LargeWindow(readBoundedWindowFromChannel(ch, offset, maxBytes, ch.size(), null, modMillis))
                        }
                        val chunk = buf.array()
                        out.write(chunk, 0, n)
                        digest.update(chunk, 0, n)
                    }
                    val bytes = out.toByteArray()
                    val hash = java.util.HexFormat.of().formatHex(digest.digest()).take(WorkspaceRevisionCodec.HASH_PREFIX_LENGTH)
                    val revision = WorkspaceRevisionCodec.format(modMillis, bytes.size.toLong(), hash)
                    return@at GuardedTextReadOutcome.Snapshot(
                        bytes = bytes,
                        revision = revision,
                        fileKey = attrs.fileKey(),
                        mtimeInstant = mtimeInstant,
                        modifiedAtMillis = modMillis,
                    )
                }
                GuardedTextReadOutcome.LargeWindow(readBoundedWindowFromChannel(ch, offset, maxBytes, totalLength, null, modMillis))
            }
        }
    }

    /** Reads a bounded UTF-8 text window from [path] through a descriptor-pinned `NOFOLLOW_LINKS` channel. Returns null for binary files. */
    fun readTextWindow(path: Path, offset: Long, maxBytes: Int): GuardedTextWindow? = when (val outcome = readTextOrSnapshot(path, offset, maxBytes)) {
        GuardedTextReadOutcome.Binary -> null
        is GuardedTextReadOutcome.LargeWindow -> outcome.window
        is GuardedTextReadOutcome.Snapshot -> sliceUtf8Window(outcome.bytes, offset, maxBytes, outcome.revision, outcome.modifiedAtMillis)
    }

    internal fun sliceUtf8Window(
        allBytes: ByteArray,
        offset: Long,
        maxBytes: Int,
        revision: String?,
        modifiedAtMillis: Long?,
    ): GuardedTextWindow {
        val totalLength = allBytes.size.toLong()
        if (offset >= totalLength) {
            return GuardedTextWindow("", 0, totalLength, revision, modifiedAtMillis)
        }
        val start = offset.toInt()
        var end = minOf(allBytes.size, start + maxBytes)
        if (start > 0 && (allBytes[start].toInt() and 0xC0) == 0x80) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Read offset $offset lands inside a multi-byte UTF-8 character.",
                hint = "Use 'next_offset' returned by a previous read_file call.",
            )
        }
        if (end < allBytes.size) {
            val firstNeed = utf8ExpectedLength(allBytes[start].toInt() and 0xFF)
            if (end - start < firstNeed) {
                end = minOf(allBytes.size, start + firstNeed)
            }
        }
        val raw = allBytes.copyOfRange(start, end)
        val safeLen = if (start + raw.size < allBytes.size) completeUtf8PrefixLength(raw) else raw.size
        val bytes = if (safeLen == raw.size) raw else raw.copyOf(safeLen)
        return GuardedTextWindow(
            text = bytes.toString(Charsets.UTF_8),
            bytesRead = bytes.size,
            totalBytes = totalLength,
            revision = revision,
            modifiedAtMillis = modifiedAtMillis,
        )
    }

    private fun readBoundedWindowFromChannel(
        ch: java.nio.channels.SeekableByteChannel,
        offset: Long,
        maxBytes: Int,
        totalLength: Long,
        revision: String?,
        modMillis: Long?,
    ): GuardedTextWindow {
        if (offset >= totalLength) {
            return GuardedTextWindow("", 0, totalLength, revision, modMillis)
        }
        ch.position(offset)
        var raw = readChannelAtMost(ch, maxBytes)
        if (raw.isNotEmpty() && offset > 0L && (raw[0].toInt() and 0xC0) == 0x80) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_INVALID_SYNTAX,
                message = "Read offset $offset lands inside a multi-byte UTF-8 character.",
                hint = "Use 'next_offset' returned by a previous read_file call.",
            )
        }
        if (raw.isNotEmpty() && offset + raw.size < totalLength) {
            val firstNeed = utf8ExpectedLength(raw[0].toInt() and 0xFF)
            if (raw.size < firstNeed) {
                val extra = readChannelAtMost(ch, firstNeed - raw.size)
                raw = raw + extra
            }
        }
        val safeLen = if (offset + raw.size < totalLength) completeUtf8PrefixLength(raw) else raw.size
        val bytes = if (safeLen == raw.size) raw else raw.copyOf(safeLen)
        return GuardedTextWindow(
            text = bytes.toString(Charsets.UTF_8),
            bytesRead = bytes.size,
            totalBytes = totalLength,
            revision = revision,
            modifiedAtMillis = modMillis,
        )
    }

    internal data class StreamHashResult(val sha256: String?, val bytesRead: Long)

    /**
     * Computes streaming SHA-256 hex for [path] using an 8 KiB constant buffer through a descriptor-pinned NOFOLLOW channel.
     * ALWAYS reports exact [StreamHashResult.bytesRead] even on failure or limit abort so aggregate turn I/O budgets cannot be bypassed (P1).
     */
    internal fun streamSha256(path: Path, maxBytes: Long): StreamHashResult {
        if (maxBytes <= 0L) return StreamHashResult(null, 0L)
        var bytesRead = 0L
        val hash = runCatching {
            at(path) { dir, name ->
                val attrs = attributes(dir, name)
                if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther || attrs.size() > maxBytes) {
                    return@at null
                }
                val options = setOf(READ, NOFOLLOW_LINKS)
                val channel = dir?.newByteChannel(name, options) ?: Files.newByteChannel(name, options)
                channel.use { ch ->
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    val buf = ByteBuffer.allocate(8192)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) return@at null
                        buf.clear()
                        val n = ch.read(buf)
                        if (n <= 0) break
                        bytesRead += n.toLong()
                        if (bytesRead > maxBytes) return@at null
                        digest.update(buf.array(), 0, n)
                    }
                    java.util.HexFormat.of().formatHex(digest.digest())
                }
            }
        }.getOrNull()
        return StreamHashResult(hash, bytesRead)
    }

    /** Safely reads a small regular file inside [canonicalRoot] (e.g. `AGENTS.md`), returning null if absent or non-regular. */
    fun readRegularFileTextOrNull(rawPath: String, maxBytes: Int = 256_000): String? {
        val target = runCatching { parsePath(rawPath) }.getOrNull() ?: return null
        return try {
            val attrs = stat(target) ?: return null
            if (!attrs.isRegularFile) return null
            val window = readTextWindow(target, 0L, maxBytes) ?: return null
            window.text
        } catch (_: Exception) {
            null
        }
    }

    /** Guarded, symlink-safe streaming regex/literal search inside [target] (file or directory). */
    fun searchText(
        target: Path,
        pattern: String,
        maxMatches: Int,
        maxScanBytes: Long,
        options: VfsSearchOptions = VfsSearchOptions(),
    ): GuardedSearchResult {
        val rootAttrs = statOrRoot(target) ?: return GuardedSearchResult.NotFound
        if (maxMatches == 0) return GuardedSearchResult.Matches(emptyList(), 0L)
        val matcher = VfsSearchMatcher(pattern, ignoreCase = options.ignoreCase)
        val includeGlob = options.include?.let { VfsGlobMatcher.compile(it) ?: return GuardedSearchResult.Matches(emptyList(), 0L) }
        val excludeGlob = options.exclude?.let { VfsGlobMatcher.compile(it) }
        if (rootAttrs.isRegularFile) {
            return searchSingleGuardedFile(target, matcher::matches, includeGlob, excludeGlob, options, maxMatches, maxScanBytes)
        }
        if (!rootAttrs.isDirectory) return GuardedSearchResult.NotFound
        return searchGuardedDirectory(target, matcher::matches, includeGlob, excludeGlob, options, maxMatches, maxScanBytes)
    }

    private fun searchSingleGuardedFile(
        target: Path,
        lineMatcher: (String) -> Boolean,
        includeGlob: CompiledVfsGlob?,
        excludeGlob: CompiledVfsGlob?,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
    ): GuardedSearchResult {
        val rel = relativeDisplay(target)
        if ((includeGlob != null && !includeGlob.matches(rel)) || (excludeGlob != null && excludeGlob.matches(rel))) {
            return GuardedSearchResult.Matches(emptyList(), 0L)
        }
        val matches = mutableListOf<GuardedSearchMatch>()
        val result = scanGuardedFile(target, rel, lineMatcher, options, maxMatches, maxScanBytes, matches)
        val scanned = result.scannedBytes
        return if (result.budgetExceeded || scanned > maxScanBytes) {
            GuardedSearchResult.Matches(matches.toList(), scanned, truncated = true, truncationReason = "SCAN_BUDGET")
        } else {
            val hit = result.matchLimitReached
            GuardedSearchResult.Matches(matches.toList(), scanned, truncated = hit, truncationReason = if (hit) "MATCH_LIMIT" else null)
        }
    }

    private fun searchGuardedDirectory(
        target: Path,
        lineMatcher: (String) -> Boolean,
        includeGlob: CompiledVfsGlob?,
        excludeGlob: CompiledVfsGlob?,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
    ): GuardedSearchResult {
        val rootRel = if (target == canonicalRoot) "" else relativeDisplay(target)
        val requested = buildSet {
            rootRel.replace('\\', '/').split('/').filterTo(this) { it.isNotEmpty() }
            options.include?.replace('\\', '/')?.split('/')?.filterTo(this) { it.isNotEmpty() }
        }
        val allowedSkip = DEFAULT_SEARCH_SKIP_DIRS.filterTo(hashSetOf()) { it in requested }
        val matches = mutableListOf<GuardedSearchMatch>()
        val queue = ArrayDeque<Path>().apply { addLast(target) }
        var scanned = 0L
        var truncated = false
        var reason: String? = null
        while (queue.isNotEmpty() && matches.size < maxMatches) {
            val dir = queue.removeFirst()
            for (entry in listDirectory(dir) ?: continue) {
                if (matches.size >= maxMatches) { truncated = true; reason = reason ?: "MATCH_LIMIT"; break }
                val child = dir.resolve(entry.name)
                if (entry.isDirectory) {
                    if (entry.name !in DEFAULT_SEARCH_SKIP_DIRS || entry.name in allowedSkip) queue.addLast(child)
                    continue
                }
                val rel = relativeDisplay(child)
                if ((includeGlob != null && !includeGlob.matches(rel)) || (excludeGlob != null && excludeGlob.matches(rel))) continue
                val remaining = maxScanBytes - scanned
                if (remaining <= 0L) return GuardedSearchResult.Matches(matches.toList(), scanned, true, "SCAN_BUDGET")
                val res = try {
                    scanGuardedFile(child, rel, lineMatcher, options, maxMatches, remaining, matches)
                } catch (_: NoSuchFileException) { continue } catch (_: WorkspacePathException) { continue }
                scanned += res.scannedBytes
                if (res.budgetExceeded || scanned > maxScanBytes) return GuardedSearchResult.Matches(matches.toList(), scanned, true, "SCAN_BUDGET")
                if (res.matchLimitReached) { truncated = true; reason = reason ?: "MATCH_LIMIT" }
            }
        }
        if (matches.size >= maxMatches && queue.isNotEmpty()) { truncated = true; reason = reason ?: "MATCH_LIMIT" }
        return GuardedSearchResult.Matches(matches.toList(), scanned, truncated = truncated, truncationReason = reason)
    }

    private data class FileScanResult(
        val scannedBytes: Long,
        val budgetExceeded: Boolean,
        val matchLimitReached: Boolean = false,
    )

    private fun scanGuardedFile(
        file: Path,
        relativePath: String,
        lineMatcher: (String) -> Boolean,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
        matches: MutableList<GuardedSearchMatch>,
    ): FileScanResult = at(file) { dir, name ->
        val attrs = attributes(dir, name)
        if (!attrs.isRegularFile) return@at FileScanResult(0L, false)
        val channelOpts = setOf(READ, NOFOLLOW_LINKS)
        val channel = dir?.newByteChannel(name, channelOpts) ?: Files.newByteChannel(name, channelOpts)
        channel.use { ch ->
            Channels.newInputStream(ch).buffered().use { input ->
                val sample = readStreamAtMost(input, BINARY_SAMPLE_BYTES)
                if (sample.any(::isBinaryByte)) {
                    val scanned = sample.size.toLong()
                    return@at FileScanResult(scanned.coerceAtMost(maxScanBytes + 1), scanned > maxScanBytes)
                }
                SequenceInputStream(ByteArrayInputStream(sample), input).use { textInput ->
                    scanTextStream(textInput, relativePath, lineMatcher, options, maxMatches, maxScanBytes, matches)
                }
            }
        }
    }

    private data class PendingGuardedMatch(
        val lineNumber: Int,
        val line: String,
        val before: List<String>,
        val after: MutableList<String> = mutableListOf(),
    )

    private class LineSearchAccumulator(
        private val relativePath: String,
        private val lineMatcher: (String) -> Boolean,
        private val options: VfsSearchOptions,
        private val maxMatches: Int,
        private val matches: MutableList<GuardedSearchMatch>,
    ) {
        private val ctx = options.contextLines.coerceIn(0, 10)
        private val beforeRing = ArrayDeque<String>()
        private val pending = ArrayDeque<PendingGuardedMatch>()
        private var matchedInFile = false
        private var lineNumber = 1
        var hitMatchLimit = false
            private set

        fun flushPending(all: Boolean) {
            while (pending.isNotEmpty() && (all || pending.first().after.size >= ctx)) {
                val done = pending.removeFirst()
                matches += GuardedSearchMatch(relativePath, done.lineNumber, done.line, done.before, done.after.toList())
            }
        }

        fun feedLine(line: String): Boolean {
            for (item in pending) if (item.after.size < ctx) item.after += line
            flushPending(all = false)
            val atCap = matches.size + pending.size >= maxMatches
            val canAcceptMore = !atCap && !(options.filesOnly && matchedInFile)
            if (canAcceptMore && lineMatcher(line)) {
                matchedInFile = true
                if (ctx == 0) matches += GuardedSearchMatch(relativePath, lineNumber, line)
                else pending.addLast(PendingGuardedMatch(lineNumber, line, beforeRing.toList()))
            } else if (atCap && !(options.filesOnly && matchedInFile) && lineMatcher(line)) {
                hitMatchLimit = true
            }
            if (ctx > 0) {
                if (beforeRing.size >= ctx) beforeRing.removeFirst()
                beforeRing.addLast(line)
            }
            lineNumber += 1
            return ((options.filesOnly && matchedInFile) || hitMatchLimit) && pending.isEmpty()
        }
    }

    private fun scanTextStream(
        input: InputStream,
        relativePath: String,
        lineMatcher: (String) -> Boolean,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
        matches: MutableList<GuardedSearchMatch>,
    ): FileScanResult {
        val acc = LineSearchAccumulator(relativePath, lineMatcher, options, maxMatches, matches)
        val lineBuffer = ByteArrayOutputStream()
        val readBuffer = ByteArray(8192)
        var scanned = 0L
        while (true) {
            val read = input.read(readBuffer)
            if (read <= 0) break
            for (i in 0 until read) {
                scanned += 1
                if (scanned > maxScanBytes) {
                    acc.flushPending(all = true)
                    return FileScanResult(scanned, true, acc.hitMatchLimit)
                }
                val b = readBuffer[i]
                if ((b.toInt() and 0xFF) == 10) {
                    val line = decodeLine(lineBuffer)
                    lineBuffer.reset()
                    if (acc.feedLine(line)) return FileScanResult(scanned, false, acc.hitMatchLimit)
                } else {
                    lineBuffer.write(b.toInt())
                }
            }
        }
        if (lineBuffer.size() > 0) acc.feedLine(decodeLine(lineBuffer))
        acc.flushPending(all = true)
        return FileScanResult(scanned, false, acc.hitMatchLimit)
    }

    private fun decodeLine(lineBuffer: ByteArrayOutputStream): String {
        val raw = lineBuffer.toByteArray()
        val trimmed = if (raw.isNotEmpty() && (raw.last().toInt() and 0xFF) == 13) raw.copyOf(raw.size - 1) else raw
        return trimmed.toString(Charsets.UTF_8)
    }

    private fun BasicFileAttributes.toGuardedEntry(name: String): GuardedEntry {
        val modMillis = lastModifiedTime().toMillis().takeIf { it > 0L }
        val size = if (isRegularFile) size() else null
        val rev = "${modMillis ?: 0L}:${size ?: 0L}"
        return GuardedEntry(
            name = name,
            isDirectory = isDirectory,
            sizeBytes = size,
            modifiedAtMillis = modMillis,
            revision = rev,
        )
    }

    private fun isInternalTempName(name: String): Boolean =
        name.startsWith(".bothy-patch-journal-") || name.startsWith(".bothy-swap-") || name.startsWith(".bothy-del-")

    private fun posix(dir: Directory?, name: Path): PosixFileAttributeView? =
        if (dir == null) Files.getFileAttributeView(name, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)
        else dir.getFileAttributeView(name, PosixFileAttributeView::class.java, NOFOLLOW_LINKS)

    internal fun permissions(path: Path) = at(path) { dir, name ->
        posix(dir, name)?.readAttributes()?.permissions()
    }

    internal fun read(path: Path, maxBytes: Long = MAX_EDITABLE_FILE_BYTES): ByteArray = at(path) { dir, name ->
        if (!attributes(dir, name).isRegularFile) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_NOT_FILE,
                message = "Expected regular file at '${relativeDisplay(path)}'.",
            )
        }
        val options = setOf(READ, NOFOLLOW_LINKS)
        val channel = dir?.newByteChannel(name, options) ?: Files.newByteChannel(name, options)
        channel.use { ch ->
            if (maxBytes < Long.MAX_VALUE && ch.size() > maxBytes) {
                throw WorkspacePathException(
                    code = WorkspacePathCodes.PATH_TOO_LARGE,
                    message = "File '${relativeDisplay(path)}' exceeds maximum allowed size ($maxBytes bytes).",
                )
            }
            val out = ByteArrayOutputStream(ch.size().coerceIn(0L, minOf(maxBytes, 65_536L)).toInt())
            val buf = ByteBuffer.allocate(8192)
            while (true) {
                buf.clear()
                val n = ch.read(buf)
                if (n <= 0) break
                if (out.size().toLong() + n > maxBytes) {
                    throw WorkspacePathException(
                        code = WorkspacePathCodes.PATH_TOO_LARGE,
                        message = "File '${relativeDisplay(path)}' grew past maximum allowed size ($maxBytes bytes) while reading.",
                    )
                }
                out.write(buf.array(), 0, n)
            }
            out.toByteArray()
        }
    }

    internal fun snapshot(path: Path, maxBytes: Long = MAX_EDITABLE_FILE_BYTES): Pair<ByteArray, FileVersion> {
        val before = stat(path)
        val key = before?.let { fileIdentity(path, it) }
            ?: throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_CONFLICT,
                message = "Patch conflict: missing file identity for '${relativeDisplay(path)}'.",
            )
        if (maxBytes < Long.MAX_VALUE && before.size() > maxBytes) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_TOO_LARGE,
                message = "File '${relativeDisplay(path)}' exceeds maximum allowed size ($maxBytes bytes).",
            )
        }
        val bytes = read(path, maxBytes = maxBytes)
        val after = stat(path)
        if (after == null || fileIdentity(path, after) != key) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_CONFLICT,
                message = "Patch conflict: identity changed during read of '${relativeDisplay(path)}'.",
            )
        }
        return bytes to FileVersion(key, bytes)
    }

    internal fun verify(path: Path, expected: FileVersion) {
        if (snapshot(path).second != expected) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_CONFLICT,
                message = "Patch conflict: ${relativeDisplay(path)} changed.",
            )
        }
    }

    internal fun create(
        path: Path,
        bytes: ByteArray,
        permissions: Set<PosixFilePermission>?,
        fsync: Boolean = false,
        failClosedWithoutPermissions: Boolean = false,
    ) = at(path) { dir, name ->
        if (dir == null) {
            check(usePortableFs) { "Mutation requires SecureDirectoryStream." }
            return@at createPortable(name, bytes, permissions, fsync = fsync, failClosedWithoutPermissions = failClosedWithoutPermissions)
        }
        val posixView = posix(dir, name)
        if (failClosedWithoutPermissions && permissions == null && posixView != null) {
            throw IOException("Refusing POSIX restore without captured permissions for '${relativeDisplay(path)}'.")
        }
        val options = setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        // Newly created workspace files (`permissions == null`) inherit standard OS umask (typically 0644);
        // staged replacements/restores (`permissions != null`) start as 0600 until exact permissions are applied.
        val attrs = if (permissions == null || posixView == null) emptyArray()
            else arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        dir.newByteChannel(name, options, *attrs).use { channel ->
            val key = checkNotNull(attributes(dir, name).fileKey())
            try {
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                if (attributes(dir, name).fileKey() != key) {
                    throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: temporary file changed.")
                }
                if (permissions != null) checkNotNull(posix(dir, name)).setPermissions(permissions)
                if (fsync) {
                    val fc = channel as? java.nio.channels.FileChannel
                        ?: throw IOException("Cannot fsync restored workspace file '${relativeDisplay(path)}': channel does not support FileChannel.force.")
                    fc.force(true)
                }
                key
            } catch (e: Throwable) {
                // P1-10: If cleanup after write/fsync failure itself fails (or temp file remains on disk), escalate
                // to WorkspaceRollbackException so undo retains `undo_file_staging` for recovery!
                val delErr = runCatching {
                    if (attributes(dir, name).fileKey() == key) dir.deleteFile(name)
                }.exceptionOrNull()
                if (delErr != null) {
                    throw WorkspaceRollbackException(
                        "Failed while creating staged file '${relativeDisplay(path)}' (${e.message}) AND failed to clean up temporary file: ${delErr.message}",
                        delErr,
                    ).apply { addSuppressed(e) }
                }
                throw e
            }
        }
    }

    private fun createPortable(
        path: Path,
        bytes: ByteArray,
        permissions: Set<PosixFilePermission>?,
        fsync: Boolean = false,
        failClosedWithoutPermissions: Boolean = false,
    ): Any {
        if (failClosedWithoutPermissions && permissions == null && !Platform.isWindows()) {
            throw IOException("Refusing POSIX restore without captured permissions for '${relativeDisplay(path)}'.")
        }
        val options = setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS)
        val attrs = if (permissions == null || Platform.isWindows()) emptyArray() else arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        var created = false
        try {
            Files.newByteChannel(path, options, *attrs).use { channel ->
                created = true
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                if (permissions != null) runCatching { posix(null, path)?.setPermissions(permissions) }
                if (fsync) {
                    val fc = channel as? java.nio.channels.FileChannel
                        ?: throw IOException("Cannot fsync restored workspace file '${relativeDisplay(path)}': channel does not support FileChannel.force.")
                    fc.force(true)
                }
            }
            val attrs = attributes(null, path)
            if (!attrs.isRegularFile) {
                throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: temporary file changed.")
            }
            return checkNotNull(fileIdentity(path, attrs))
        } catch (e: Throwable) {
            if (created) {
                val delErr = runCatching { Files.deleteIfExists(path) }.exceptionOrNull()
                val stillExists = delErr != null || runCatching { Files.exists(path, NOFOLLOW_LINKS) }.getOrDefault(true)
                if (stillExists) {
                    throw WorkspaceRollbackException(
                        "Failed while creating staged file '${relativeDisplay(path)}' (${e.message}) AND temporary file could not be removed.",
                        delErr ?: e,
                    ).apply { if (delErr != null) addSuppressed(e) }
                }
            }
            throw e
        }
    }

    /** Forces parent directory entry durability on POSIX filesystems and best-effort Win32 directory buffer flush on Windows. */
    internal fun fsyncDirectory(dir: Path) {
        verifyRootUnchanged()
        val norm = dir.toAbsolutePath().normalize()
        if (norm != canonicalRoot && !norm.startsWith(canonicalRoot)) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE,
                message = "Refusing to fsync directory outside workspace: '$dir'.",
            )
        }
        if (isProtectedPath(norm)) {
            throw WorkspacePathException(
                code = WorkspacePathCodes.PATH_PROTECTED,
                message = "Refusing to fsync protected storage path: '$dir'.",
            )
        }
        if (com.sun.jna.Platform.isWindows()) {
            WindowsFs.flushDirectoryBestEffort(norm)
            return
        }
        val attrs = Files.readAttributes(norm, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) {
            throw IOException("Refusing to fsync symlinked or non-directory workspace path: '$norm'.")
        }
        java.nio.channels.FileChannel.open(norm, java.nio.file.StandardOpenOption.READ, NOFOLLOW_LINKS).use { it.force(true) }
    }

    internal fun move(
        source: Path,
        destination: Path,
        replace: Boolean = false,
        expectedKey: Any = checkNotNull(stat(source)?.let { fileIdentity(source, it) }),
        destinationKey: Any? = null,
        portableSwapPath: Path? = null,
    ) = at(source) { from, src ->
        if (from == null) {
            check(usePortableFs) { "Mutation requires SecureDirectoryStream." }
            val hasHooks = testWindowsReplaceOverride != null || testAfterPortableMove1 != null || testAfterPortableMove2 != null || testAfterPortableMove3 != null
            at(destination) { _, _ -> if (!MacPosixFs.tryAtomicMove(canonicalRoot, rootFileKey, source, destination, replace, expectedKey, destinationKey, forcePortableMode, hasHooks) { p, k, m -> val a = attributes(null, p); if (!a.isRegularFile || fileIdentity(p, a) != k) throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, m) }) movePortable(source, destination, replace, expectedKey, destinationKey, portableSwapPath) }
            return@at
        }
        at(destination) { to, dst ->
            checkNotNull(to) { "Mutation requires SecureDirectoryStream." }
            // Replacement is an exchange. The caller retains the actual displaced inode at source.
            withParentFd(source, from) { old ->
                withParentFd(destination, to) { new ->
                    val attr = attributes(from, src)
                    if (!attr.isRegularFile || attr.fileKey() != expectedKey) {
                        throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: move source changed.")
                    }
                    if (replace) {
                        val existing = attributes(to, dst)
                        if (!existing.isRegularFile || existing.fileKey() != checkNotNull(destinationKey)) {
                            throw WorkspacePathException(
                                WorkspacePathCodes.PATH_CONFLICT,
                                "Patch conflict: replacement destination changed.",
                            )
                        }
                    }
                    val result = if (Platform.isMac()) {
                        // RENAME_SWAP or RENAME_EXCL
                        libc.renameatx_np(old, src.toString(), new, dst.toString(), if (replace) 2 else 4)
                    } else {
                        // RENAME_EXCHANGE or RENAME_NOREPLACE
                        libc.renameat2(old, src.toString(), new, dst.toString(), if (replace) 2 else 1)
                    }
                    if (result != 0) throw IOException("Patch rename conflict: errno " + Native.getLastError())
                }
            }
        }
    }

    private fun movePortable(
        source: Path,
        destination: Path,
        replace: Boolean,
        expectedKey: Any,
        destinationKey: Any?,
        portableSwapPath: Path? = null,
    ) {
        val srcAttr = attributes(null, source)
        if (!srcAttr.isRegularFile || fileIdentity(source, srcAttr) != expectedKey) {
            throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: move source changed.")
        }
        if (!replace) {
            Files.move(source, destination)
            return
        }
        val dstAttr = attributes(null, destination)
        if (!dstAttr.isRegularFile || fileIdentity(destination, dstAttr) != checkNotNull(destinationKey)) {
            throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: replacement destination changed.")
        }
        val swapTmp = portableSwapPath ?: source.resolveSibling(".bothy-swap-${UUID.randomUUID()}")
        val nativeWinReplace = testWindowsReplaceOverride ?: if (Platform.isWindows() && !forcePortableMode) {
            { dst, repl, bak -> WindowsFs.replaceFileAtomic(dst, repl, bak) }
        } else {
            null
        }
        if (nativeWinReplace != null) {
            // Native Win32 ReplaceFileW (dwReplaceFlags = 0; REPLACEFILE_WRITE_THROUGH is unsupported per Microsoft docs).
            // Handles ERROR_UNABLE_TO_MOVE_REPLACEMENT_2 (1177) where destination may already have moved to backup (P1-2).
            val replaced = nativeWinReplace(destination, source, swapTmp)
            if (!replaced) {
                val errCode = if (testWindowsReplaceOverride != null) 1177 else Native.getLastError()
                reconcileFailedWindowsReplace(destination, source, swapTmp, errCode)
            }
            testAfterPortableMove2?.invoke()
            try {
                Files.move(swapTmp, source)
                testAfterPortableMove3?.invoke()
            } catch (e: Throwable) {
                val restoreResult = runCatching { nativeWinReplace(destination, swapTmp, source) }
                if (restoreResult.isFailure || restoreResult.getOrDefault(false).not()) {
                    restoreResult.exceptionOrNull()?.let(e::addSuppressed)
                    throw WorkspaceRollbackException(
                        "Windows ReplaceFileW cleanup failed and restoring '$destination' from '$swapTmp' also failed.",
                        e,
                    )
                }
                throw e
            }
            return
        }
        // Portable three-way swap with deterministic SQLite-recorded `swapTmp` so process death between any move is recoverable.
        Files.move(destination, swapTmp)
        testAfterPortableMove1?.invoke()
        try {
            Files.move(source, destination)
            testAfterPortableMove2?.invoke()
        } catch (e: Throwable) {
            val restoreResult = runCatching { Files.move(swapTmp, destination) }
            if (restoreResult.isFailure) {
                e.addSuppressed(restoreResult.exceptionOrNull()!!)
                throw WorkspaceRollbackException(
                    "Portable swap failed and restoring '$destination' from '$swapTmp' also failed.",
                    e,
                )
            }
            throw e
        }
        try {
            Files.move(swapTmp, source)
            testAfterPortableMove3?.invoke()
        } catch (e: Throwable) {
            val restoreResult = runCatching {
                Files.move(destination, source)
                Files.move(swapTmp, destination)
            }
            if (restoreResult.isFailure) {
                e.addSuppressed(restoreResult.exceptionOrNull()!!)
                throw WorkspaceRollbackException(
                    "Portable swap cleanup failed and restoring '$destination' from '$swapTmp' also failed.",
                    e,
                )
            }
            throw e
        }
    }

    /**
     * Reconciles all three paths (`destination`, `source`, `swapTmp`) after a failed Win32 `ReplaceFileW` call (P1-2).
     * Never silently classifies a partially applied failure (such as `ERROR_UNABLE_TO_MOVE_REPLACEMENT_2`) as clean!
     */
    private fun reconcileFailedWindowsReplace(
        destination: Path,
        source: Path,
        swapTmp: Path,
        errCode: Int,
    ): Nothing {
        val destExists = Files.exists(destination, NOFOLLOW_LINKS)
        val swapExists = Files.exists(swapTmp, NOFOLLOW_LINKS)
        val srcExists = Files.exists(source, NOFOLLOW_LINKS)
        if (destExists && !swapExists && srcExists) {
            // Verified unchanged: safe ordinary failure.
            throw IOException("Windows ReplaceFileW failed without mutating '${relativeDisplay(destination)}': error=$errCode")
        }
        // Filesystem state changed mid-call! Attempt to restore displaced original from backup, and ALWAYS report
        // indeterminate `WorkspaceRollbackException` if any ambiguity or restoration failure remains.
        if (!destExists && swapExists) {
            val restoreErr = runCatching { Files.move(swapTmp, destination) }.exceptionOrNull()
            if (restoreErr != null) {
                throw WorkspaceRollbackException(
                    "Windows ReplaceFileW failed (error=$errCode) after displacing '${relativeDisplay(destination)}' to '${relativeDisplay(swapTmp)}' AND restore failed: ${restoreErr.message}",
                    restoreErr,
                )
            }
            throw WorkspaceRollbackException(
                "Windows ReplaceFileW failed (error=$errCode) after displacing '${relativeDisplay(destination)}'; restored original from '${relativeDisplay(swapTmp)}' (treating as indeterminate for safety).",
            )
        }
        throw WorkspaceRollbackException(
            "Windows ReplaceFileW failed (error=$errCode) with indeterminate filesystem state for '${relativeDisplay(destination)}' (destExists=$destExists, swapExists=$swapExists, srcExists=$srcExists).",
        )
    }

    internal fun delete(path: Path, directory: Boolean = false, expectedKey: Any? = null) = at(path) { dir, name ->
        if (dir == null) {
            check(usePortableFs) { "Mutation requires SecureDirectoryStream." }
            val attr = attributes(null, name)
            if (expectedKey != null && fileIdentity(name, attr) != expectedKey) {
                throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: delete target changed.")
            }
            if (directory && !attr.isDirectory) {
                throw WorkspacePathException(WorkspacePathCodes.PATH_NOT_DIRECTORY, "Delete target is not a directory.")
            }
            if (!directory && !attr.isRegularFile) {
                throw WorkspacePathException(WorkspacePathCodes.PATH_NOT_FILE, "Delete target is not a regular file.")
            }
            Files.delete(name)
            return@at
        }
        val attr = attributes(dir, name)
        if (expectedKey != null && attr.fileKey() != expectedKey) {
            throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: delete target changed.")
        }
        if (directory && !attr.isDirectory) {
            throw WorkspacePathException(WorkspacePathCodes.PATH_NOT_DIRECTORY, "Delete target is not a directory.")
        }
        if (!directory && !attr.isRegularFile) {
            throw WorkspacePathException(WorkspacePathCodes.PATH_NOT_FILE, "Delete target is not a regular file.")
        }
        if (directory) dir.deleteDirectory(name) else dir.deleteFile(name)
    }

    internal fun mkdir(path: Path, privateDir: Boolean = false) = at(path) { dir, name ->
        if (dir == null) {
            check(usePortableFs) { "Mutation requires SecureDirectoryStream." }
            if (privateDir && !Platform.isWindows()) {
                Files.createDirectory(name, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            } else {
                Files.createDirectory(name)
            }
            return@at
        }
        val mode = if (privateDir) 448 else 511 // 0700 for private journals; 0777 (& ~umask -> 0755) for workspace dirs
        withParentFd(path, dir) { fd ->
            if (libc.mkdirat(fd, name.toString(), mode) != 0) {
                throw IOException(if (privateDir) "Cannot create private directory." else "Cannot create directory.")
            }
        }
    }

    // SecureDirectoryStream doesn't expose its fd. Reopen one component at a time and compare both handles.
    private fun withParentFd(path: Path, dir: Directory, action: (Int) -> Unit) {
        check(Platform.isLinux() || Platform.isMac()) { "Descriptor-relative mutation unsupported." }
        val flags = when {
            Platform.isMac() -> 0x100000 or 0x100 or 0x1000000 // O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC
            Platform.isARM() -> LINUX_ARM_DIRECTORY_FLAGS
            else -> LINUX_X86_DIRECTORY_FLAGS
        }
        val fdRoot = if (Platform.isMac()) "/dev/fd" else "/proc/self/fd"
        fun key(fd: Int) = Files.readAttributes(Path.of(fdRoot, fd.toString()), BasicFileAttributes::class.java).fileKey()
        var fd = libc.openat(if (Platform.isMac()) -2 else -100, canonicalRoot.toString(), flags)
        try {
            check(fd >= 0 && key(fd) == rootFileKey) { "Cannot pin workspace root." }
            for (part in canonicalRoot.relativize(path.parent)) {
                if (part.toString().isEmpty()) continue
                val next = libc.openat(fd, part.toString(), flags)
                if (next < 0) throw IOException("Cannot open parent directory.")
                libc.close(fd)
                fd = next
            }
            val parent = dir.getFileAttributeView(BasicFileAttributeView::class.java).readAttributes()
            if (key(fd) != checkNotNull(parent.fileKey())) {
                throw WorkspacePathException(WorkspacePathCodes.PATH_CONFLICT, "Patch conflict: parent directory changed.")
            }
            action(fd)
        } finally {
            if (fd >= 0) libc.close(fd)
        }
    }

    private data class PortableFileIdentity(
        val isDirectory: Boolean,
        val creationMillis: Long,
        val size: Long,
        val lastModifiedMillis: Long,
    )

    private data class WindowsFileId(
        val volumeSerial: Int,
        val fileIndexHigh: Int,
        val fileIndexLow: Int,
    )

    private object WindowsFs {
        private const val OPEN_EXISTING = 3
        private const val GENERIC_WRITE = 0x40000000
        private const val FILE_SHARE_ALL = 0x1 or 0x2 or 0x4
        private const val FILE_FLAG_BACKUP_SEMANTICS = 0x02000000
        private const val FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000
        private const val FILE_ATTRIBUTE_REPARSE_POINT = 0x00000400
        private const val REPLACEFILE_WRITE_THROUGH = 0x00000001
        private const val INVALID_FILE_ATTRIBUTES = -1
        private const val IO_REPARSE_TAG_MOUNT_POINT = 0xA0000003.toInt()
        private const val IO_REPARSE_TAG_SYMLINK = 0xA000000C.toInt()
        private val INVALID_HANDLE = Pointer.createConstant(-1L)

        @Structure.FieldOrder(
            "dwFileAttributes",
            "ftCreationTimeLow", "ftCreationTimeHigh",
            "ftLastAccessTimeLow", "ftLastAccessTimeHigh",
            "ftLastWriteTimeLow", "ftLastWriteTimeHigh",
            "dwVolumeSerialNumber",
            "nFileSizeHigh", "nFileSizeLow",
            "nNumberOfLinks",
            "nFileIndexHigh", "nFileIndexLow",
        )
        class ByHandleFileInfo : Structure() {
            @JvmField var dwFileAttributes: Int = 0
            @JvmField var ftCreationTimeLow: Int = 0
            @JvmField var ftCreationTimeHigh: Int = 0
            @JvmField var ftLastAccessTimeLow: Int = 0
            @JvmField var ftLastAccessTimeHigh: Int = 0
            @JvmField var ftLastWriteTimeLow: Int = 0
            @JvmField var ftLastWriteTimeHigh: Int = 0
            @JvmField var dwVolumeSerialNumber: Int = 0
            @JvmField var nFileSizeHigh: Int = 0
            @JvmField var nFileSizeLow: Int = 0
            @JvmField var nNumberOfLinks: Int = 0
            @JvmField var nFileIndexHigh: Int = 0
            @JvmField var nFileIndexLow: Int = 0
        }

        @Structure.FieldOrder("dwFileAttributes", "ftCreationTimeLow", "ftCreationTimeHigh", "ftLastAccessTimeLow", "ftLastAccessTimeHigh", "ftLastWriteTimeLow", "ftLastWriteTimeHigh", "nFileSizeHigh", "nFileSizeLow", "dwReserved0", "dwReserved1", "cFileName", "cAlternateFileName")
        class Win32FindDataW : Structure() {
            @JvmField var dwFileAttributes: Int = 0
            @JvmField var ftCreationTimeLow: Int = 0
            @JvmField var ftCreationTimeHigh: Int = 0
            @JvmField var ftLastAccessTimeLow: Int = 0
            @JvmField var ftLastAccessTimeHigh: Int = 0
            @JvmField var ftLastWriteTimeLow: Int = 0
            @JvmField var ftLastWriteTimeHigh: Int = 0
            @JvmField var nFileSizeHigh: Int = 0
            @JvmField var nFileSizeLow: Int = 0
            @JvmField var dwReserved0: Int = 0
            @JvmField var dwReserved1: Int = 0
            @JvmField var cFileName: CharArray = CharArray(260)
            @JvmField var cAlternateFileName: CharArray = CharArray(14)
        }

        private interface Kernel32 : StdCallLibrary {
            fun CreateFileW(
                lpFileName: com.sun.jna.WString,
                dwDesiredAccess: Int,
                dwShareMode: Int,
                lpSecurityAttributes: Pointer?,
                dwCreationDisposition: Int,
                dwFlagsAndAttributes: Int,
                hTemplateFile: Pointer?,
            ): Pointer?

            fun GetFileInformationByHandle(hFile: Pointer, lpFileInformation: ByHandleFileInfo): Boolean
            fun GetFileAttributesW(lpFileName: com.sun.jna.WString): Int
            fun FindFirstFileW(lpFileName: com.sun.jna.WString, lpFindFileData: Win32FindDataW): Pointer?
            fun FindClose(hFindFile: Pointer): Boolean
            fun CloseHandle(hObject: Pointer): Boolean
            fun ReplaceFileW(
                lpReplacedFileName: com.sun.jna.WString,
                lpReplacementFileName: com.sun.jna.WString,
                lpBackupFileName: com.sun.jna.WString?,
                dwReplaceFlags: Int,
                lpExclude: Pointer?,
                lpReserved: Pointer?,
            ): Boolean
            fun FlushFileBuffers(hFile: Pointer): Boolean
        }

        private val kernel32 by lazy { Native.load("kernel32", Kernel32::class.java) }

        fun replaceFileAtomic(destination: Path, replacement: Path, backup: Path): Boolean =
            kernel32.ReplaceFileW(
                com.sun.jna.WString(destination.toAbsolutePath().toString()),
                com.sun.jna.WString(replacement.toAbsolutePath().toString()),
                com.sun.jna.WString(backup.toAbsolutePath().toString()),
                0, // REPLACEFILE_WRITE_THROUGH is documented as unsupported by Microsoft.
                null,
                null,
            )

        fun flushDirectoryBestEffort(dir: Path) {
            runCatching {
                val handle = kernel32.CreateFileW(
                    com.sun.jna.WString(dir.toAbsolutePath().toString()),
                    GENERIC_WRITE,
                    FILE_SHARE_ALL,
                    null,
                    OPEN_EXISTING,
                    FILE_FLAG_BACKUP_SEMANTICS or FILE_FLAG_OPEN_REPARSE_POINT,
                    null,
                ) ?: return
                if (handle == INVALID_HANDLE) return
                try {
                    kernel32.FlushFileBuffers(handle)
                } finally {
                    kernel32.CloseHandle(handle)
                }
            }
        }

        fun readFileId(path: Path): WindowsFileId? = runCatching {
            val handle = kernel32.CreateFileW(
                com.sun.jna.WString(path.toAbsolutePath().toString()),
                0,
                FILE_SHARE_ALL,
                null,
                OPEN_EXISTING,
                FILE_FLAG_BACKUP_SEMANTICS or FILE_FLAG_OPEN_REPARSE_POINT,
                null,
            ) ?: return null
            if (handle == INVALID_HANDLE) return null
            try {
                val info = ByHandleFileInfo()
                if (!kernel32.GetFileInformationByHandle(handle, info)) return null
                if (info.dwVolumeSerialNumber == 0 && info.nFileIndexHigh == 0 && info.nFileIndexLow == 0) return null
                WindowsFileId(info.dwVolumeSerialNumber, info.nFileIndexHigh, info.nFileIndexLow)
            } finally {
                kernel32.CloseHandle(handle)
            }
        }.getOrNull()

        /**
         * Fails closed: if Windows reports a reparse point or inspection throws unexpectedly on an existing path,
         * treats it as a forbidden reparse link rather than allowing traversal.
         */
        fun isReparseLink(path: Path): Boolean = try {
            val wPath = com.sun.jna.WString(path.toAbsolutePath().toString())
            val attrs = kernel32.GetFileAttributesW(wPath)
            when {
                attrs == INVALID_FILE_ATTRIBUTES -> !Files.notExists(path, NOFOLLOW_LINKS)
                (attrs and FILE_ATTRIBUTE_REPARSE_POINT) != 0 -> true
                else -> false
            }
        } catch (_: Throwable) {
            true
        }
    }

    private interface Directories : Library {
        fun openat(dir: Int, path: String, flags: Int): Int
        fun mkdirat(dir: Int, path: String, mode: Int): Int
        fun renameat2(old: Int, src: String, new: Int, dst: String, flags: Int): Int
        fun renameatx_np(old: Int, src: String, new: Int, dst: String, flags: Int): Int
        fun close(fd: Int): Int
    }

    companion object {
        private val libc by lazy { Native.load("c", Directories::class.java) }
        private const val LINUX_X86_DIRECTORY_FLAGS = 0x10000 or 0x20000 or 0x80000 // O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC
        private const val LINUX_ARM_DIRECTORY_FLAGS = 0x4000 or 0x8000 or 0x80000 // Linux ARM/ARM64 O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC
        private val reserved = Regex("CON|PRN|AUX|NUL|CON(?:IN|OUT)\\$|(?:COM|LPT)[1-9¹²³]", RegexOption.IGNORE_CASE)
        private const val BINARY_SAMPLE_BYTES = 512
        private val DEFAULT_SEARCH_SKIP_DIRS = setOf(
            ".git", "node_modules", ".gradle", "__pycache__", ".venv", "venv",
            ".pytest_cache", ".mypy_cache", ".ruff_cache", ".hypothesis", ".tox", ".nox",
            ".cache", "htmlcov", ".nyc_output", ".kotlin", ".turbo", ".next",
            ".parcel-cache", ".vite", ".eslintcache", "dist", "build", "target",
        )
        private val TEXT_CONTROL_BYTES = setOf(9, 10, 13)

        private fun isBinaryByte(byte: Byte): Boolean {
            val v = byte.toInt() and 0xFF
            return v == 0 || (v < 32 && v !in TEXT_CONTROL_BYTES)
        }

        private fun readChannelAtMost(channel: SeekableByteChannel, maxBytes: Int): ByteArray {
            val buf = ByteBuffer.allocate(maxBytes)
            while (buf.hasRemaining()) {
                val read = channel.read(buf)
                if (read <= 0) break
            }
            buf.flip()
            val out = ByteArray(buf.remaining())
            buf.get(out)
            return out
        }

        private fun readStreamAtMost(input: InputStream, maxBytes: Int): ByteArray {
            val buffer = ByteArray(maxBytes)
            var bytesRead = 0
            while (bytesRead < maxBytes) {
                val read = input.read(buffer, bytesRead, maxBytes - bytesRead)
                if (read <= 0) break
                bytesRead += read
            }
            return if (bytesRead == buffer.size) buffer else buffer.copyOf(bytesRead)
        }

        private fun utf8ExpectedLength(lead: Int): Int = when {
            lead < 0x80 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> 1
        }

        fun isWindowsReparseLink(path: Path): Boolean =
            Platform.isWindows() && WindowsFs.isReparseLink(path)

        /** Returns platform file identity key, falling back to Win32 `BY_HANDLE_FILE_INFORMATION` when `attrs.fileKey()` is null. */
        internal fun readFileIdentityKey(path: Path, attrs: BasicFileAttributes): Any? =
            attrs.fileKey() ?: if (Platform.isWindows()) WindowsFs.readFileId(path) else null

        /**
         * Resolves [rawPath] left-to-right with OS symlink semantics BEFORE collapsing `..`.
         * Returns `(nearestExistingRealAnchor, resolvedTargetPath)` with no `.` or `..` segments.
         */
        fun resolvePathWithFilesystemSemantics(rawPath: Path): Pair<Path, Path> {
            val abs = rawPath.toAbsolutePath()
            val rootPart = abs.root ?: throw IOException("Path '$rawPath' has no filesystem root.")
            var cur: Path = runCatching { rootPart.toRealPath().normalize() }.getOrElse { rootPart }
            var existingAnchor: Path = cur
            var missingStarted = false
            for (i in 0 until abs.nameCount) {
                val seg = abs.getName(i).toString()
                when {
                    seg.isEmpty() || seg == "." -> continue
                    seg == ".." -> {
                        if (missingStarted) {
                            throw IllegalArgumentException(
                                "Path '$rawPath' uses parent traversal ('..') after non-existent component '$cur'.",
                            )
                        }
                        cur = (cur.parent ?: cur).toRealPath().normalize()
                        existingAnchor = cur
                    }
                    else -> {
                        val next = cur.resolve(seg)
                        if (!missingStarted && Files.exists(next, NOFOLLOW_LINKS)) {
                            cur = try {
                                next.toRealPath().normalize()
                            } catch (err: Exception) {
                                throw IllegalArgumentException("Path '$rawPath' traverses dangling symlink at '$next'.", err)
                            }
                            existingAnchor = cur
                        } else {
                            missingStarted = true
                            cur = next
                        }
                    }
                }
            }
            return existingAnchor to cur
        }

        private fun verifyWorkspaceNotInsideProtectedRoots(
            rawWorkspace: Path,
            wsAnchor: Path,
            wsTarget: Path,
            protectedRoots: Set<Path>,
        ) {
            for (rawProt in protectedRoots) {
                val (_, protTarget) = resolvePathWithFilesystemSemantics(rawProt)
                if (wsTarget == protTarget || wsTarget.startsWith(protTarget) ||
                    wsAnchor == protTarget || wsAnchor.startsWith(protTarget)
                ) {
                    throw IllegalArgumentException(
                        "Workspace path '$rawWorkspace' must not equal or be nested inside protected directory '$rawProt'.",
                    )
                }
            }
        }

        private fun validateAndNormalizeProtectedRoots(protectedRoots: Set<Path>, canonicalRoot: Path): Set<Path> {
            if (protectedRoots.isEmpty()) return emptySet()
            val subtrees = LinkedHashSet<Path>()
            for (raw in protectedRoots) {
                val lex = raw.toAbsolutePath().normalize()
                val real = canonicalizeNoFollowBestEffort(lex)
                if (lex == canonicalRoot || real == canonicalRoot) {
                    throw IllegalArgumentException(
                        "Protected runtime storage path '$raw' must not equal workspace root '$canonicalRoot'.",
                    )
                }
                if (lex.startsWith(canonicalRoot)) subtrees.add(lex)
                if (real.startsWith(canonicalRoot)) subtrees.add(real)
            }
            return subtrees
        }

        private fun canonicalizeNoFollowBestEffort(absPath: Path): Path {
            if (Files.exists(absPath)) return runCatching { absPath.toRealPath().normalize() }.getOrDefault(absPath)
            val tail = ArrayDeque<Path>()
            var cur: Path? = absPath
            while (cur != null && !Files.exists(cur)) {
                cur.fileName?.let { tail.addFirst(it) }
                cur = cur.parent
            }
            var resolved = if (cur != null) runCatching { cur.toRealPath().normalize() }.getOrDefault(cur) else absPath
            while (tail.isNotEmpty()) resolved = resolved.resolve(tail.removeFirst())
            return resolved.normalize()
        }

        internal const val MAX_EDITABLE_FILE_BYTES = 4L * 1024L * 1024L

        internal fun completeUtf8PrefixLength(bytes: ByteArray): Int {
            if (bytes.isEmpty()) return 0
            var idx = bytes.size - 1
            var continuations = 0
            while (idx >= 0 && continuations < 3 && (bytes[idx].toInt() and 0xC0) == 0x80) {
                idx--
                continuations++
            }
            if (idx < 0) return bytes.size
            val expected = utf8ExpectedLength(bytes[idx].toInt() and 0xFF)
            val present = bytes.size - idx
            return if (present < expected && idx > 0) idx else bytes.size
        }
    }
}

/** Shared optimistic-concurrency revision codec used by both file readers and file editors. */
object WorkspaceRevisionCodec {
    const val HASH_PREFIX_LENGTH = 16
    private const val MIN_HASH_PREFIX_LENGTH = 12

    fun format(mtimeMillis: Long?, sizeBytes: Long, sha256Hex: String?): String {
        val mtime = (mtimeMillis ?: 0L).coerceAtLeast(0L)
        val prefix = sha256Hex?.trim()?.takeIf { it.length >= MIN_HASH_PREFIX_LENGTH }?.lowercase()?.take(HASH_PREFIX_LENGTH)
        return if (prefix != null) "$mtime:$sizeBytes:$prefix" else "$mtime:$sizeBytes"
    }

    fun matches(expectedRevision: String, mtimeMillis: Long?, sizeBytes: Long, sha256Hex: String): Boolean {
        val expected = expectedRevision.trim()
        if (expected.isEmpty()) return true
        val mtime = (mtimeMillis ?: 0L).coerceAtLeast(0L)
        val fullSha = sha256Hex.lowercase()
        if (expected.equals(fullSha, ignoreCase = true)) return true
        if (expected.length in MIN_HASH_PREFIX_LENGTH..fullSha.length && isHex(expected) && fullSha.startsWith(expected, ignoreCase = true)) {
            return true
        }
        val parts = expected.split(':')
        if (parts.size == 3 && parts[0] == mtime.toString() && parts[1] == sizeBytes.toString()) {
            val expectedHash = parts[2]
            if (expectedHash.length in MIN_HASH_PREFIX_LENGTH..fullSha.length && isHex(expectedHash) && fullSha.startsWith(expectedHash, ignoreCase = true)) {
                return true
            }
        }
        return false
    }

    private fun isHex(value: String): Boolean = value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}
