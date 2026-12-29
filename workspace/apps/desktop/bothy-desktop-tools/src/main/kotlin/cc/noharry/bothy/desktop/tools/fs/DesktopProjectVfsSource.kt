package cc.noharry.bothy.desktop.tools.fs

import cc.noharry.agent.vfs.VFS_ENTRY_DIR
import cc.noharry.agent.vfs.VFS_ENTRY_FILE
import cc.noharry.agent.vfs.VfsEntry
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsListResult
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsReadResult
import cc.noharry.agent.vfs.VfsSearchMatch
import cc.noharry.agent.vfs.VfsSearchOptions
import cc.noharry.agent.vfs.VfsSearchResult
import cc.noharry.agent.vfs.VfsSource
import cc.noharry.agent.vfs.VfsSourceResolver
import cc.noharry.agent.vfs.VfsStat
import cc.noharry.agent.vfs.VfsStatResult
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import cc.noharry.agent.vfs.VfsWriteMode
import cc.noharry.agent.vfs.VfsWriteResult
import java.io.IOException
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Read-only guarded [VfsSource] exposing the desktop project workspace at `/workspace` through [WorkspacePathGuard].
 * Every list, stat, read, and search operation obeys the exact same symlink, reparse-point, and containment rules as
 * `apply_patch` and `exec_command`, eliminating VFS vs tool split-brain.
 */
class DesktopProjectVfsSource(
    private val pathGuard: WorkspacePathGuard,
) : VfsSource {
    private class CachedSnapshot(
        val bytes: ByteArray,
        val revision: String,
        val fileKey: Any?,
        val mtimeInstant: java.time.Instant,
        val modifiedAtMillis: Long?,
        val cachedAtNanos: Long,
    )

    private val snapshotCache = LinkedHashMap<Path, CachedSnapshot>(4, 0.75f, true)
    private val snapshotLoadCounter = java.util.concurrent.atomic.AtomicInteger(0)

    internal val snapshotLoadCountForTesting: Int
        get() = snapshotLoadCounter.get()

    override suspend fun list(relativePath: String): VfsListResult {
        val target = try {
            pathGuard.resolveRelativeOrRoot(relativePath)
        } catch (e: WorkspacePathException) {
            return VfsListResult.Error(e.code, e.message, retryable = false)
        }
        return try {
            val entries = pathGuard.listDirectory(target) ?: return VfsListResult.NotFound
            VfsListResult.Entries(
                entries.map { entry ->
                    VfsEntry(
                        name = entry.name,
                        type = if (entry.isDirectory) VFS_ENTRY_DIR else VFS_ENTRY_FILE,
                        revision = entry.revision,
                        sizeBytes = entry.sizeBytes,
                        modifiedAtMillis = entry.modifiedAtMillis,
                    )
                },
            )
        } catch (e: WorkspacePathException) {
            when (e.code) {
                WorkspacePathCodes.PATH_NOT_FOUND -> VfsListResult.NotFound
                else -> VfsListResult.Error(e.code, e.message, retryable = false)
            }
        } catch (e: InvalidPathException) {
            VfsListResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, e.message ?: "Invalid path.", retryable = false)
        } catch (e: IOException) {
            VfsListResult.Error("FS_ERROR", e.message ?: "Filesystem error while listing directory.", retryable = false)
        }
    }

    override suspend fun stat(relativePath: String): VfsStatResult {
        val target = try {
            pathGuard.resolveRelativeOrRoot(relativePath)
        } catch (e: WorkspacePathException) {
            return VfsStatResult.Error(e.code, e.message, retryable = false)
        }
        return try {
            val attrs = pathGuard.statOrRoot(target) ?: return VfsStatResult.NotFound
            val modMillis = attrs.lastModifiedTime().toMillis().takeIf { it > 0L }
            val size = if (attrs.isRegularFile) attrs.size() else null
            VfsStatResult.Found(
                VfsStat(
                    type = if (attrs.isDirectory) VFS_ENTRY_DIR else VFS_ENTRY_FILE,
                    revision = "${modMillis ?: 0L}:${size ?: 0L}",
                    sizeBytes = size,
                    modifiedAtMillis = modMillis,
                ),
            )
        } catch (e: WorkspacePathException) {
            when (e.code) {
                WorkspacePathCodes.PATH_NOT_FOUND -> VfsStatResult.NotFound
                else -> VfsStatResult.Error(e.code, e.message, retryable = false)
            }
        } catch (e: InvalidPathException) {
            VfsStatResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, e.message ?: "Invalid path.", retryable = false)
        } catch (e: IOException) {
            VfsStatResult.Error("FS_ERROR", e.message ?: "Filesystem error while inspecting path.", retryable = false)
        }
    }

    override suspend fun read(relativePath: String, offset: Long, maxBytes: Int): VfsReadResult {
        currentCoroutineContext().ensureActive()
        if (offset < 0L || maxBytes <= 0) return VfsReadResult.InvalidPath
        val target = try {
            pathGuard.resolveRelativeOrRoot(relativePath)
        } catch (e: WorkspacePathException) {
            return VfsReadResult.Error(e.code, e.message, retryable = false)
        }
        if (target == pathGuard.canonicalRoot) {
            return VfsReadResult.Error(
                code = WorkspacePathCodes.PATH_NOT_FILE,
                message = "Cannot read directory '/workspace' as a file.",
                retryable = false,
            )
        }
        return try {
            val window = readWindowWithSingleSnapshot(target, offset, maxBytes)
                ?: return VfsReadResult.BinaryUnsupported
            VfsReadResult.Found(
                text = window.text,
                bytesRead = window.bytesRead,
                totalBytes = window.totalBytes,
                revision = window.revision,
                sizeBytes = window.totalBytes,
                modifiedAtMillis = window.modifiedAtMillis,
            )
        } catch (_: NoSuchFileException) {
            synchronized(snapshotCache) { snapshotCache.remove(target) }
            VfsReadResult.NotFound
        } catch (e: WorkspacePathException) {
            when (e.code) {
                WorkspacePathCodes.PATH_NOT_FOUND -> VfsReadResult.NotFound
                else -> VfsReadResult.Error(e.code, e.message, retryable = false)
            }
        } catch (e: InvalidPathException) {
            VfsReadResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, e.message ?: "Invalid path.", retryable = false)
        } catch (e: IOException) {
            VfsReadResult.Error("FS_ERROR", e.message ?: "Filesystem error while reading file.", retryable = false)
        }
    }

    private fun readWindowWithSingleSnapshot(target: Path, offset: Long, maxBytes: Int): GuardedTextWindow? {
        val now = System.nanoTime()
        if (offset > 0L) {
            val cached = synchronized(snapshotCache) {
                snapshotCache.entries.removeIf { now - it.value.cachedAtNanos > SNAPSHOT_TTL_NANOS }
                snapshotCache[target]
            }
            if (cached != null) {
                val attrs = pathGuard.stat(target)
                if (attrs != null &&
                    attrs.isRegularFile &&
                    attrs.fileKey() == cached.fileKey &&
                    attrs.size() == cached.bytes.size.toLong() &&
                    attrs.lastModifiedTime().toInstant() == cached.mtimeInstant
                ) {
                    val sliced = pathGuard.sliceUtf8Window(cached.bytes, offset, maxBytes, cached.revision, cached.modifiedAtMillis)
                    if (offset + sliced.bytesRead >= cached.bytes.size) {
                        synchronized(snapshotCache) { snapshotCache.remove(target) }
                    }
                    return sliced
                }
                synchronized(snapshotCache) { snapshotCache.remove(target) }
            }
        } else {
            synchronized(snapshotCache) { snapshotCache.remove(target) }
        }
        snapshotLoadCounter.incrementAndGet()
        return when (val outcome = pathGuard.readTextOrSnapshot(target, offset, maxBytes)) {
            WorkspacePathGuard.GuardedTextReadOutcome.Binary -> {
                synchronized(snapshotCache) { snapshotCache.remove(target) }
                null
            }
            is WorkspacePathGuard.GuardedTextReadOutcome.LargeWindow -> {
                synchronized(snapshotCache) { snapshotCache.remove(target) }
                outcome.window
            }
            is WorkspacePathGuard.GuardedTextReadOutcome.Snapshot -> {
                val sliced = pathGuard.sliceUtf8Window(outcome.bytes, offset, maxBytes, outcome.revision, outcome.modifiedAtMillis)
                synchronized(snapshotCache) {
                    val insertNow = System.nanoTime()
                    snapshotCache.entries.removeIf { insertNow - it.value.cachedAtNanos > SNAPSHOT_TTL_NANOS }
                    if (offset + sliced.bytesRead < outcome.bytes.size) {
                        while (snapshotCache.size >= MAX_CACHED_SNAPSHOTS) {
                            val oldestKey = snapshotCache.keys.firstOrNull() ?: break
                            snapshotCache.remove(oldestKey)
                        }
                        snapshotCache[target] = CachedSnapshot(
                            bytes = outcome.bytes,
                            revision = outcome.revision,
                            fileKey = outcome.fileKey,
                            mtimeInstant = outcome.mtimeInstant,
                            modifiedAtMillis = outcome.modifiedAtMillis,
                            cachedAtNanos = insertNow,
                        )
                    } else {
                        snapshotCache.remove(target)
                    }
                }
                sliced
            }
        }
    }

    override suspend fun write(
        relativePath: String,
        content: String,
        mode: VfsWriteMode,
        expectedRevision: String?,
    ): VfsWriteResult = VfsWriteResult.WriteDenied

    override suspend fun search(
        relativePath: String,
        pattern: String,
        maxMatches: Int,
        maxScanBytes: Long,
    ): VfsSearchResult = search(relativePath, pattern, VfsSearchOptions(), maxMatches, maxScanBytes)

    override suspend fun search(
        relativePath: String,
        pattern: String,
        options: VfsSearchOptions,
        maxMatches: Int,
        maxScanBytes: Long,
    ): VfsSearchResult {
        if (pattern.isEmpty() || maxMatches < 0) return VfsSearchResult.InvalidPattern
        val target = try {
            pathGuard.resolveRelativeOrRoot(relativePath)
        } catch (e: WorkspacePathException) {
            return VfsSearchResult.Error(e.code, e.message, retryable = false)
        }
        return try {
            when (val res = pathGuard.searchText(target, pattern, maxMatches, maxScanBytes, options)) {
                is GuardedSearchResult.Matches -> VfsSearchResult.Matches(
                    matches = res.matches.map {
                        VfsSearchMatch(it.relativePath, it.line, it.preview, it.contextBefore, it.contextAfter)
                    },
                    scannedBytes = res.scannedBytes,
                    truncated = res.truncated,
                    truncationReason = res.truncationReason,
                )
                GuardedSearchResult.NotFound -> VfsSearchResult.NotFound
                GuardedSearchResult.BudgetExceeded -> VfsSearchResult.BudgetExceeded
            }
        } catch (e: WorkspacePathException) {
            when (e.code) {
                WorkspacePathCodes.PATH_NOT_FOUND -> VfsSearchResult.NotFound
                else -> VfsSearchResult.Error(e.code, e.message, retryable = false)
            }
        } catch (e: InvalidPathException) {
            VfsSearchResult.Error(WorkspacePathCodes.PATH_INVALID_SYNTAX, e.message ?: "Invalid path.", retryable = false)
        } catch (e: IOException) {
            VfsSearchResult.Error("FS_ERROR", e.message ?: "Filesystem error while searching workspace.", retryable = false)
        }
    }

    override suspend fun deleteTree(relativePath: String): Boolean = false

    companion object {
        const val WORKSPACE_MOUNT_PATH = "/workspace"
        private const val SOURCE_URI = "bothy://desktop-workspace"
        private const val MAX_CACHED_SNAPSHOTS = 2
        private const val SNAPSHOT_TTL_NANOS = 2_000_000_000L

        fun createFileSystem(pathGuard: WorkspacePathGuard): VfsFileSystem {
            val source = DesktopProjectVfsSource(pathGuard)
            val mount = VfsMount(
                id = "desktop-workspace",
                source = SOURCE_URI,
                target = VfsPath(WORKSPACE_MOUNT_PATH),
                mode = VfsMountMode.READ_ONLY,
                priority = 10,
            )
            val manifest = VfsWorkspaceManifest(
                schemaVersion = 1,
                vfsContractVersion = "1.0.0",
                bundleVersion = null,
                workspaceRoot = VfsPath("/"),
                mounts = listOf(mount),
            )
            return VfsFileSystem(manifest, VfsSourceResolver { if (it == SOURCE_URI) source else null })
        }
    }
}
