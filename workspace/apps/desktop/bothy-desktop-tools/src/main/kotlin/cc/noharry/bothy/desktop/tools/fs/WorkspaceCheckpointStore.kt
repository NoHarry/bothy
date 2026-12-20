package cc.noharry.bothy.desktop.tools.fs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Pure-Kotlin atomic file + content-addressed blob workspace checkpoint store (`checkpoints.json`, `schemaVersion = 1`).
 * Persists checkpoint metadata atomically alongside deduplicated SHA-256 preimage blobs under `blobs/`, guarded by `checkpoints.lock`.
 */
internal class WorkspaceCheckpointStore(canonicalWorkspaceRoot: Path, bothyHome: Path = defaultBothyHome()) {
    val workspaceId: String = workspaceDigest(canonicalWorkspaceRoot)
    val stateDir: Path = canonicalOrNormalized(bothyHome).resolve("state").resolve("workspaces").resolve(workspaceId)
    val dbFile: Path = stateDir.resolve("checkpoints.json")
    val blobsDir: Path = stateDir.resolve("blobs")
    private val lockFile: Path = stateDir.resolve("checkpoints.lock")
    private val lockState: WorkspaceLockState = lockPool.computeIfAbsent(lockFile.toAbsolutePath().normalize()) { WorkspaceLockState(it) }

    internal data class LoadedUndoCandidate(
        val checkpoint: TurnCheckpoint,
        val status: String,
        val blockedReason: String?,
        val preimages: Map<String, ByteArray>,
        val preimageBytes: Long,
        val blobConflicts: List<String>,
    )

    internal class TurnLockHold internal constructor(
        private val state: WorkspaceLockState,
        val readOnly: Boolean,
        sawWriterAtStart: Boolean,
        sawMutatedHoldAtStart: Boolean,
    ) {
        @Volatile var mutated: Boolean = false
        @Volatile var sawConcurrentMutation: Boolean = sawMutatedHoldAtStart
        @Volatile var sawWriterOverlap: Boolean = sawWriterAtStart
        @Volatile var overlapped: Boolean = sawWriterAtStart
        private var released = false

        fun markMutated() {
            state.mutex.withLock {
                if (released) return
                mutated = true
                for (other in state.activeHolds) {
                    if (other === this) continue
                    other.sawConcurrentMutation = true
                    if (!other.readOnly) other.overlapped = true
                    if (other.mutated) {
                        sawConcurrentMutation = true
                        overlapped = true
                    }
                }
            }
        }

        fun isOverlappedForCommit(hasLocalMutations: Boolean): Boolean = state.mutex.withLock {
            if (overlapped || sawWriterOverlap || sawConcurrentMutation) return true
            if (state.activeWriterHolds.isNotEmpty()) return true
            hasLocalMutations && state.activeHolds.any { it !== this && !it.readOnly }
        }

        fun release() {
            state.mutex.withLock {
                if (released) return
                released = true
                state.activeHolds.remove(this)
                if (state.activeHolds.isEmpty() && state.activeWriterHolds.isEmpty()) state.releaseOsLockLocked()
            }
        }
    }

    fun acquireTurnHold(readOnly: Boolean = false): TurnLockHold = lockState.mutex.withLock {
        ensureStateDir()
        if (lockState.activeHolds.isEmpty() && lockState.activeWriterHolds.isEmpty()) lockState.acquireOsLockLocked()
        val sawWriter = lockState.activeWriterHolds.isNotEmpty()
        val sawMutated = !readOnly && lockState.activeHolds.any { it.mutated }
        TurnLockHold(lockState, readOnly, sawWriter, sawMutated).also { lockState.activeHolds += it }
    }

    fun markExternalMutation() = lockState.mutex.withLock {
        for (hold in lockState.activeHolds) {
            hold.sawConcurrentMutation = true
            if (!hold.readOnly) hold.overlapped = true
        }
    }

    fun acquireProcessWriterHold(): AutoCloseable = lockState.mutex.withLock {
        ensureStateDir()
        if (lockState.activeHolds.isEmpty() && lockState.activeWriterHolds.isEmpty()) lockState.acquireOsLockLocked()
        val token = object : AutoCloseable {
            private var closed = false
            override fun close(): Unit = lockState.mutex.withLock {
                if (closed) return
                closed = true
                lockState.activeWriterHolds.remove(this)
                if (lockState.activeHolds.isEmpty() && lockState.activeWriterHolds.isEmpty()) lockState.releaseOsLockLocked()
            }
        }
        lockState.activeWriterHolds += token
        token
    }

    fun <T> withExclusiveLock(allowDuringActiveTurn: Boolean = false, block: () -> T): T = lockState.mutex.withLock {
        if (!allowDuringActiveTurn && (lockState.activeHolds.isNotEmpty() || lockState.activeWriterHolds.isNotEmpty())) {
            throw ActiveTurnConflictException("Another turn or background process is active on this workspace.")
        }
        ensureStateDir()
        val alreadyHeld = lockState.activeHolds.isNotEmpty() || lockState.activeWriterHolds.isNotEmpty()
        if (!alreadyHeld) lockState.acquireOsLockLocked(nonBlocking = !allowDuringActiveTurn)
        try { block() } finally {
            if (!alreadyHeld && lockState.activeHolds.isEmpty() && lockState.activeWriterHolds.isEmpty()) lockState.releaseOsLockLocked()
        }
    }

    fun recordReady(
        profile: ByteArray,
        threadId: String,
        turnId: String,
        createdAtMs: Long,
        files: List<CheckpointFileEntry>,
        preimages: Map<String, ByteArray>,
    ): TurnCheckpoint = withStoreLock(createDir = true) {
        val profileHex = bytes32ToHex(profile)
        val catalog = loadCatalogLocked()
        if (catalog.checkpoints.any { it.profileHex == profileHex && it.turnId == turnId }) {
            throw IOException("Duplicate checkpoint for turn '$turnId'.")
        }
        val storedFiles = files.map(::toStoredFile).sortedBy { it.path }
        storedFiles.forEach(::validateFileEntry)
        writePreimageBlobsLocked(preimages)
        val seq = catalog.nextSeq
        val row = StoredCheckpointRow(seq, profileHex, threadId, turnId, createdAtMs, STATUS_READY, null, storedFiles)
        validateRow(row)
        saveCatalogLocked(catalog.copy(nextSeq = seq + 1L, checkpoints = catalog.checkpoints + row))
        toCheckpoint(row, storedFiles.map(::fromStoredFile))
    }

    fun recordBlocked(profile: ByteArray, threadId: String, turnId: String, reason: String) = withStoreLock(createDir = true) {
        val profileHex = bytes32ToHex(profile)
        val catalog = loadCatalogLocked()
        val existingIdx = catalog.checkpoints.indexOfFirst { it.profileHex == profileHex && it.turnId == turnId }
        val updated = if (existingIdx >= 0) {
            val prev = catalog.checkpoints[existingIdx]
            val next = prev.copy(status = STATUS_BLOCKED, reason = reason)
            validateRow(next)
            catalog.copy(checkpoints = catalog.checkpoints.toMutableList().apply { set(existingIdx, next) })
        } else {
            val seq = catalog.nextSeq
            val row = StoredCheckpointRow(seq, profileHex, threadId, turnId, System.currentTimeMillis(), STATUS_BLOCKED, reason, emptyList())
            validateRow(row)
            catalog.copy(nextSeq = seq + 1L, checkpoints = catalog.checkpoints + row)
        }
        saveCatalogLocked(updated)
    }

    fun listCheckpoints(profile: ByteArray, threadId: String? = null, limit: Int = 200): List<TurnCheckpoint> {
        if (!Files.isRegularFile(dbFile)) return emptyList()
        val safeLimit = limit.coerceIn(1, 10_000)
        val profileHex = bytes32ToHex(profile)
        return withStoreLock(createDir = false) {
            loadCatalogLocked().checkpoints
                .asSequence()
                .filter { it.profileHex == profileHex && it.status != STATUS_BLOCKED && (threadId == null || it.threadId == threadId) }
                .sortedByDescending { it.seq }
                .take(safeLimit)
                .map { row -> toCheckpoint(row, row.files.sortedBy { it.path }.map(::fromStoredFile)) }
                .toList()
        }
    }

    fun loadUndoCandidate(profile: ByteArray, threadId: String?, turnId: String?, maxFileBytes: Long, maxTotalBytes: Long): LoadedUndoCandidate? {
        if (!Files.isRegularFile(dbFile)) return null
        val profileHex = bytes32ToHex(profile)
        return withStoreLock(createDir = false) {
            val catalog = loadCatalogLocked()
            val row = selectUndoRow(catalog.checkpoints, profileHex, threadId, turnId) ?: return@withStoreLock null
            findBlockingLaterRow(catalog.checkpoints, profileHex, row.seq)?.let { reason ->
                return@withStoreLock LoadedUndoCandidate(toCheckpoint(row, emptyList()), STATUS_BLOCKED, reason, emptyMap(), 0L, emptyList())
            }
            if (row.status != STATUS_READY) {
                return@withStoreLock LoadedUndoCandidate(
                    toCheckpoint(row, emptyList()),
                    row.status,
                    row.reason ?: "checkpoint status is ${row.status}",
                    emptyMap(),
                    0L,
                    emptyList(),
                )
            }
            val files = row.files.sortedBy { it.path }.map(::fromStoredFile)
            val (preimages, totalBytes, conflicts) = loadVerifiedPreimages(files, maxFileBytes, maxTotalBytes)
            LoadedUndoCandidate(toCheckpoint(row, files), row.status, row.reason, preimages, totalBytes, conflicts)
        }
    }

    fun transitionStatus(seq: Long, expectedFrom: String, targetTo: String, reason: String? = null): Boolean = withStoreLock(createDir = true) {
        val catalog = loadCatalogLocked()
        val idx = catalog.checkpoints.indexOfFirst { it.seq == seq && it.status == expectedFrom }
        if (idx < 0) return@withStoreLock false
        val updatedRow = catalog.checkpoints[idx].copy(status = targetTo, reason = reason)
        validateRow(updatedRow)
        val rows = catalog.checkpoints.toMutableList().apply { set(idx, updatedRow) }
        saveCatalogLocked(catalog.copy(checkpoints = rows))
        true
    }

    fun purgeThread(profile: ByteArray, threadId: String) {
        if (!Files.isRegularFile(dbFile)) return
        val profileHex = bytes32ToHex(profile)
        withStoreLock(createDir = false) {
            val catalog = loadCatalogLocked()
            val remaining = catalog.checkpoints.filterNot { it.profileHex == profileHex && it.threadId == threadId }
            saveCatalogLocked(catalog.copy(checkpoints = remaining))
            sweepUnreferencedBlobsLocked(remaining)
        }
    }

    internal fun countCheckpoints(status: String? = null): Long = withStoreLock(createDir = false) {
        if (!Files.isRegularFile(dbFile)) return@withStoreLock 0L
        loadCatalogLocked().checkpoints.count { status == null || it.status == status }.toLong()
    }

    internal fun countCheckpointFiles(): Long = withStoreLock(createDir = false) {
        if (!Files.isRegularFile(dbFile)) return@withStoreLock 0L
        loadCatalogLocked().checkpoints.sumOf { it.files.size.toLong() }
    }

    internal fun countBlobs(sha256Hex: String? = null): Long = withStoreLock(createDir = false) {
        if (!Files.isDirectory(blobsDir)) return@withStoreLock 0L
        val target = sha256Hex?.lowercase()
        Files.list(blobsDir).use { stream ->
            stream.filter { Files.isRegularFile(it) && (target == null || it.fileName.toString().lowercase() == target) }.count()
        }
    }

    internal fun checkpointStatusBySeq(seq: Long): String? = withStoreLock(createDir = false) {
        if (!Files.isRegularFile(dbFile)) return@withStoreLock null
        loadCatalogLocked().checkpoints.firstOrNull { it.seq == seq }?.status
    }

    internal fun checkpointStatusByTurn(turnId: String): String? = withStoreLock(createDir = false) {
        if (!Files.isRegularFile(dbFile)) return@withStoreLock null
        loadCatalogLocked().checkpoints.firstOrNull { it.turnId == turnId }?.status
    }

    internal fun schemaVersionOnDisk(): Int = withStoreLock(createDir = false) {
        if (!Files.isRegularFile(dbFile)) 0 else loadCatalogLocked().schemaVersion
    }

    internal fun forceStatusForTest(seq: Long, status: String, reason: String? = null) = withStoreLock(createDir = true) {
        val catalog = loadCatalogLocked()
        val idx = catalog.checkpoints.indexOfFirst { it.seq == seq }
        if (idx < 0) throw IOException("No checkpoint with seq=$seq")
        val updatedRow = catalog.checkpoints[idx].copy(status = status, reason = reason)
        validateRow(updatedRow)
        val rows = catalog.checkpoints.toMutableList().apply { set(idx, updatedRow) }
        saveCatalogLocked(catalog.copy(checkpoints = rows))
    }

    internal fun blobPath(sha256Hex: String): Path = blobsDir.resolve(bytes32ToHex(hexToBytes32(sha256Hex)))

    private fun loadVerifiedPreimages(
        files: List<CheckpointFileEntry>,
        maxFileBytes: Long,
        maxTotalBytes: Long,
    ): Triple<Map<String, ByteArray>, Long, List<String>> {
        val preimages = LinkedHashMap<String, ByteArray>()
        val conflicts = mutableListOf<String>()
        var totalBytes = 0L
        for (entry in files) {
            val sha = entry.beforeSha256 ?: continue
            if (sha in preimages) continue
            val shaBytes = hexToBytes32(sha)
            val path = blobsDir.resolve(bytes32ToHex(shaBytes))
            if (!Files.isRegularFile(path)) {
                conflicts += "${entry.path} (pre-turn blob missing or corrupted)"
                continue
            }
            val size = runCatching { Files.size(path) }.getOrDefault(-1L)
            when {
                size < 0L || size > maxFileBytes -> conflicts += "${entry.path} (pre-turn blob exceeds size limit)"
                totalBytes + size > maxTotalBytes -> conflicts += "${entry.path} (undo memory budget exceeded)"
                else -> {
                    val data = runCatching { Files.readAllBytes(path) }.getOrNull()
                    if (data == null || data.size.toLong() != size || !sha256Bytes(data).contentEquals(shaBytes)) {
                        conflicts += "${entry.path} (pre-turn blob missing or corrupted)"
                    } else {
                        totalBytes += size
                        preimages[sha] = data
                    }
                }
            }
        }
        return Triple(preimages, totalBytes, conflicts)
    }

    private fun writePreimageBlobsLocked(preimages: Map<String, ByteArray>) {
        if (preimages.isEmpty()) return
        ensureDirPrivate(blobsDir)
        for ((shaHex, bytes) in preimages) {
            val shaBytes = hexToBytes32(shaHex)
            if (!sha256Bytes(bytes).contentEquals(shaBytes)) throw IOException("Preimage SHA-256 mismatch for $shaHex.")
            val target = blobsDir.resolve(bytes32ToHex(shaBytes))
            if (!Files.exists(target)) writeAtomicPrivateFile(target, bytes)
        }
    }

    private fun sweepUnreferencedBlobsLocked(remaining: List<StoredCheckpointRow>) {
        if (!Files.isDirectory(blobsDir)) return
        val live = buildSet {
            for (row in remaining) {
                for (f in row.files) f.beforeSha?.lowercase()?.let(::add)
            }
        }
        Files.list(blobsDir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.forEach { file ->
                if (file.fileName.toString().lowercase() !in live) runCatching { Files.deleteIfExists(file) }
            }
        }
    }

    private fun selectUndoRow(rows: List<StoredCheckpointRow>, profileHex: String, threadId: String?, turnId: String?): StoredCheckpointRow? = when {
        !turnId.isNullOrBlank() && threadId != null -> rows.firstOrNull { it.profileHex == profileHex && it.turnId == turnId && it.threadId == threadId && it.status != STATUS_UNDONE }
        !turnId.isNullOrBlank() -> rows.firstOrNull { it.profileHex == profileHex && it.turnId == turnId && it.status != STATUS_UNDONE }
        threadId != null -> rows.filter { it.profileHex == profileHex && it.threadId == threadId && it.status != STATUS_UNDONE }.maxByOrNull { it.seq }
        else -> rows.filter { it.profileHex == profileHex && it.status != STATUS_UNDONE }.maxByOrNull { it.seq }
    }

    private fun findBlockingLaterRow(rows: List<StoredCheckpointRow>, profileHex: String, seq: Long): String? =
        rows.filter { it.profileHex == profileHex && it.seq > seq && (it.status == STATUS_BLOCKED || it.status == STATUS_UNDOING) }
            .maxByOrNull { it.seq }
            ?.let { it.reason ?: "later checkpoint has status ${it.status}" }

    private fun <T> withStoreLock(createDir: Boolean, block: () -> T): T = lockState.mutex.withLock {
        val hadOsLock = lockState.hasOsLock()
        val needsOsLock = !hadOsLock && (createDir || Files.isDirectory(stateDir))
        if (createDir) ensureStateDir()
        if (needsOsLock) lockState.acquireOsLockLocked()
        try { block() } finally {
            if (needsOsLock && lockState.activeHolds.isEmpty() && lockState.activeWriterHolds.isEmpty()) lockState.releaseOsLockLocked()
        }
    }

    private fun loadCatalogLocked(): CheckpointCatalog {
        if (!Files.isRegularFile(dbFile)) return CheckpointCatalog()
        val raw = Files.readString(dbFile, StandardCharsets.UTF_8)
        val catalog = checkpointJson.decodeFromString(CheckpointCatalog.serializer(), raw)
        if (catalog.schemaVersion != SCHEMA_VERSION) {
            throw IOException("Unsupported checkpoints.json schema version ${catalog.schemaVersion} (expected $SCHEMA_VERSION).")
        }
        return catalog
    }

    private fun saveCatalogLocked(catalog: CheckpointCatalog) {
        ensureStateDir()
        val bytes = checkpointJson.encodeToString(CheckpointCatalog.serializer(), catalog).toByteArray(StandardCharsets.UTF_8)
        writeAtomicPrivateFile(dbFile, bytes)
    }

    private fun writeAtomicPrivateFile(target: Path, bytes: ByteArray) {
        val tmp = target.parent.resolve(".${target.fileName}.${System.nanoTime()}.tmp")
        try {
            FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (err: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw err
        }
    }

    private fun validateRow(row: StoredCheckpointRow) {
        hexToBytes32(row.profileHex)
        if (row.threadId.isEmpty() || row.turnId.isEmpty()) throw IOException("Checkpoint threadId and turnId must be non-empty.")
        if (row.status !in VALID_STATUSES) throw IOException("Invalid checkpoint status '${row.status}'.")
        row.files.forEach(::validateFileEntry)
    }

    private fun validateFileEntry(f: StoredCheckpointFile) {
        if (f.path.isEmpty()) throw IOException("Checkpoint file path must be non-empty.")
        f.beforeSha?.let(::hexToBytes32)
        f.afterSha?.let(::hexToBytes32)
        val ok = when (f.action) {
            "added" -> f.beforeSha == null && f.beforeMode == null && f.afterSha != null
            "modified" -> f.beforeSha != null && f.afterSha != null
            "deleted" -> f.beforeSha != null && f.afterSha == null && f.afterMode == null
            else -> false
        }
        if (!ok) throw IOException("Invalid checkpoint file entry for '${f.path}' with action '${f.action}'.")
    }

    private fun toStoredFile(f: CheckpointFileEntry) = StoredCheckpointFile(
        path = f.path,
        action = f.action,
        beforeSha = f.beforeSha256?.lowercase(),
        afterSha = f.afterSha256?.lowercase(),
        beforeMode = f.beforePermissions,
        afterMode = f.afterPermissions,
        attributed = f.attributed,
    )

    private fun fromStoredFile(f: StoredCheckpointFile) = CheckpointFileEntry(
        path = f.path,
        action = f.action,
        beforeSha256 = f.beforeSha,
        afterSha256 = f.afterSha,
        beforePermissions = f.beforeMode,
        afterPermissions = f.afterMode,
        attributed = f.attributed,
    )

    private fun toCheckpoint(row: StoredCheckpointRow, files: List<CheckpointFileEntry>) = TurnCheckpoint(
        turnId = row.turnId,
        threadId = row.threadId,
        createdAtEpochMillis = row.createdAtMs,
        files = files,
        undone = row.status == STATUS_UNDONE,
        reversible = row.status == STATUS_READY,
        unreversibleReason = row.reason,
        workspaceId = workspaceId,
        workspaceSeq = row.seq,
    )

    private fun ensureStateDir() = ensureDirPrivate(stateDir)

    private fun ensureDirPrivate(dir: Path) {
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(dir)
            runCatching { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")) }
        }
    }

    @Serializable
    internal data class CheckpointCatalog(
        val schemaVersion: Int = SCHEMA_VERSION,
        val nextSeq: Long = 1L,
        val checkpoints: List<StoredCheckpointRow> = emptyList(),
    )

    @Serializable
    internal data class StoredCheckpointRow(
        val seq: Long,
        val profileHex: String,
        val threadId: String,
        val turnId: String,
        val createdAtMs: Long,
        val status: String,
        val reason: String? = null,
        val files: List<StoredCheckpointFile> = emptyList(),
    )

    @Serializable
    internal data class StoredCheckpointFile(
        val path: String,
        val action: String,
        val beforeSha: String? = null,
        val afterSha: String? = null,
        val beforeMode: String? = null,
        val afterMode: String? = null,
        val attributed: Boolean,
    )

    internal class ActiveTurnConflictException(message: String) : IOException(message)

    internal class WorkspaceLockState(private val lockFile: Path) {
        val mutex = ReentrantLock()
        val activeHolds = LinkedHashSet<TurnLockHold>()
        val activeWriterHolds = LinkedHashSet<AutoCloseable>()
        private var channel: FileChannel? = null
        private var fileLock: FileLock? = null

        fun hasOsLock(): Boolean = fileLock != null

        fun acquireOsLockLocked(nonBlocking: Boolean = false) {
            if (fileLock != null) return
            val ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            try {
                val lock = if (nonBlocking) {
                    ch.tryLock() ?: throw ActiveTurnConflictException("Another process holds the workspace checkpoint lock.")
                } else {
                    ch.lock()
                }
                fileLock = lock; channel = ch
            } catch (err: Throwable) { runCatching { ch.close() }; throw err }
        }

        fun releaseOsLockLocked() {
            runCatching { fileLock?.release() }; runCatching { channel?.close() }; fileLock = null; channel = null
        }
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val STATUS_READY = "READY"
        const val STATUS_UNDOING = "UNDOING"
        const val STATUS_UNDONE = "UNDONE"
        const val STATUS_BLOCKED = "BLOCKED"
        private val VALID_STATUSES = setOf(STATUS_READY, STATUS_UNDOING, STATUS_UNDONE, STATUS_BLOCKED)
        private val checkpointJson = Json { ignoreUnknownKeys = false; encodeDefaults = true }
        private val lockPool = ConcurrentHashMap<Path, WorkspaceLockState>()

        fun defaultBothyHome(envLookup: (String) -> String? = System::getenv): Path =
            envLookup("BOTHY_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home", "."), ".bothy")
        internal fun canonicalOrNormalized(path: Path): Path = runCatching { path.toRealPath().normalize() }.getOrElse { path.toAbsolutePath().normalize() }
        fun sha256Bytes(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(sha256Bytes(bytes))
        fun profileDigest(canonicalProfileRoot: Path): ByteArray = sha256Bytes(canonicalProfileRoot.toAbsolutePath().normalize().toString().toByteArray(StandardCharsets.UTF_8))
        fun workspaceDigest(canonicalWorkspaceRoot: Path): String = sha256Hex(canonicalWorkspaceRoot.toAbsolutePath().normalize().toString().toByteArray(StandardCharsets.UTF_8)).take(32)
        fun hexToBytes32(hex: String): ByteArray = if (hex.length == 64) HexFormat.of().parseHex(hex) else throw IOException("Expected 64-char SHA-256 hex.")
        fun bytes32ToHex(bytes: ByteArray): String = if (bytes.size == 32) HexFormat.of().formatHex(bytes) else throw IOException("Expected 32-byte SHA-256 digest.")
    }
}
