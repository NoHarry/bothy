package cc.noharry.bothy.desktop.tools.fs

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Types
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Minimal single-SQLite workspace checkpoint store (`checkpoints.db`, `user_version = 1`).
 * 3 tables (`checkpoints`, `checkpoint_blobs`, `checkpoint_files`) + 1 workspace OS lock (`checkpoints.lock`).
 */
internal class WorkspaceCheckpointStore(canonicalWorkspaceRoot: Path, bothyHome: Path = defaultBothyHome()) {
    val workspaceId: String = workspaceDigest(canonicalWorkspaceRoot)
    val stateDir: Path = canonicalOrNormalized(bothyHome).resolve("state").resolve("workspaces").resolve(workspaceId)
    val dbFile: Path = stateDir.resolve("checkpoints.db")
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
    ): TurnCheckpoint = withTx { conn ->
        conn.prepareStatement("INSERT INTO checkpoint_blobs(sha256, data) VALUES (?, ?) ON CONFLICT(sha256) DO NOTHING").use { ps ->
            for ((shaHex, bytes) in preimages) {
                val shaBytes = hexToBytes32(shaHex)
                if (!sha256Bytes(bytes).contentEquals(shaBytes)) throw IOException("Preimage SHA-256 mismatch for $shaHex.")
                ps.setBytes(1, shaBytes); ps.setBytes(2, bytes); ps.executeUpdate()
            }
        }
        val seq = insertCheckpointRow(conn, profile, threadId, turnId, createdAtMs, STATUS_READY, null)
        conn.prepareStatement(
            "INSERT INTO checkpoint_files(seq, path, action, before_sha, after_sha, before_mode, after_mode, attributed) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        ).use { ps ->
            for (f in files) {
                ps.setLong(1, seq); ps.setString(2, f.path); ps.setString(3, f.action)
                setOptBlob(ps, 4, f.beforeSha256?.let(::hexToBytes32)); setOptBlob(ps, 5, f.afterSha256?.let(::hexToBytes32))
                setOptText(ps, 6, f.beforePermissions); setOptText(ps, 7, f.afterPermissions)
                ps.setInt(8, if (f.attributed) 1 else 0); ps.executeUpdate()
            }
        }
        TurnCheckpoint(turnId, threadId, createdAtMs, files, undone = false, reversible = true, workspaceId = workspaceId, workspaceSeq = seq)
    }

    fun recordBlocked(profile: ByteArray, threadId: String, turnId: String, reason: String) = withTx { conn ->
        conn.prepareStatement(
            "INSERT INTO checkpoints(profile, thread_id, turn_id, created_at_ms, status, reason) VALUES (?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(profile, turn_id) DO UPDATE SET status = excluded.status, reason = excluded.reason",
        ).use { ps ->
            ps.setBytes(1, profile); ps.setString(2, threadId); ps.setString(3, turnId)
            ps.setLong(4, System.currentTimeMillis()); ps.setString(5, STATUS_BLOCKED); setOptText(ps, 6, reason); ps.executeUpdate()
        }
    }

    fun listCheckpoints(profile: ByteArray, threadId: String? = null, limit: Int = 200): List<TurnCheckpoint> {
        if (!Files.isRegularFile(dbFile)) return emptyList()
        val safeLimit = limit.coerceIn(1, 10_000)
        return withTx { conn ->
            val sql = if (threadId == null) {
                "SELECT seq, thread_id, turn_id, created_at_ms, status, reason FROM checkpoints WHERE profile = ? AND status != 'BLOCKED' ORDER BY seq DESC LIMIT ?"
            } else {
                "SELECT seq, thread_id, turn_id, created_at_ms, status, reason FROM checkpoints WHERE profile = ? AND thread_id = ? AND status != 'BLOCKED' ORDER BY seq DESC LIMIT ?"
            }
            val headers = buildList {
                conn.prepareStatement(sql).use { ps ->
                    ps.setBytes(1, profile)
                    if (threadId != null) { ps.setString(2, threadId); ps.setInt(3, safeLimit) } else ps.setInt(2, safeLimit)
                    ps.executeQuery().use { rs -> while (rs.next()) add(readHeader(rs)) }
                }
            }
            headers.map { h -> toCheckpoint(h, loadFiles(conn, h.seq)) }
        }
    }

    fun loadUndoCandidate(profile: ByteArray, threadId: String?, turnId: String?, maxFileBytes: Long, maxTotalBytes: Long): LoadedUndoCandidate? {
        if (!Files.isRegularFile(dbFile)) return null
        return withTx { conn ->
            val header = selectUndoHeader(conn, profile, threadId, turnId) ?: return@withTx null
            findBlockingLaterRow(conn, profile, header.seq)?.let { reason ->
                return@withTx LoadedUndoCandidate(toCheckpoint(header, emptyList()), STATUS_BLOCKED, reason, emptyMap(), 0L, emptyList())
            }
            if (header.status != STATUS_READY) {
                return@withTx LoadedUndoCandidate(toCheckpoint(header, emptyList()), header.status, header.reason ?: "checkpoint status is ${header.status}", emptyMap(), 0L, emptyList())
            }
            val files = loadFiles(conn, header.seq)
            val preimages = LinkedHashMap<String, ByteArray>()
            val conflicts = mutableListOf<String>()
            var totalBytes = 0L
            conn.prepareStatement("SELECT length(data), data FROM checkpoint_blobs WHERE sha256 = ?").use { ps ->
                for (entry in files) {
                    val sha = entry.beforeSha256 ?: continue
                    if (sha in preimages) continue
                    val shaBytes = hexToBytes32(sha)
                    ps.setBytes(1, shaBytes)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) {
                            conflicts += "${entry.path} (pre-turn blob missing or corrupted)"
                        } else {
                            val size = rs.getLong(1); val data = rs.getBytes(2)
                            when {
                                size < 0L || size > maxFileBytes -> conflicts += "${entry.path} (pre-turn blob exceeds size limit)"
                                totalBytes + size > maxTotalBytes -> conflicts += "${entry.path} (undo memory budget exceeded)"
                                data == null || data.size.toLong() != size || !sha256Bytes(data).contentEquals(shaBytes) ->
                                    conflicts += "${entry.path} (pre-turn blob missing or corrupted)"
                                else -> { totalBytes += size; preimages[sha] = data }
                            }
                        }
                    }
                }
            }
            LoadedUndoCandidate(toCheckpoint(header, files), header.status, header.reason, preimages, totalBytes, conflicts)
        }
    }

    fun transitionStatus(seq: Long, expectedFrom: String, targetTo: String, reason: String? = null): Boolean = withTx { conn ->
        conn.prepareStatement("UPDATE checkpoints SET status = ?, reason = ? WHERE seq = ? AND status = ?").use { ps ->
            ps.setString(1, targetTo); setOptText(ps, 2, reason); ps.setLong(3, seq); ps.setString(4, expectedFrom)
            ps.executeUpdate() == 1
        }
    }

    fun purgeThread(profile: ByteArray, threadId: String) {
        if (!Files.isRegularFile(dbFile)) return
        withTx { conn ->
            conn.prepareStatement("DELETE FROM checkpoints WHERE profile = ? AND thread_id = ?").use { ps ->
                ps.setBytes(1, profile); ps.setString(2, threadId); ps.executeUpdate()
            }
            conn.prepareStatement("DELETE FROM checkpoint_blobs WHERE NOT EXISTS (SELECT 1 FROM checkpoint_files f WHERE f.before_sha = checkpoint_blobs.sha256)").use { it.executeUpdate() }
        }
    }

    internal fun querySqliteVersion(): String = withTx { conn ->
        conn.createStatement().use { st -> st.executeQuery("SELECT sqlite_version()").use { rs -> if (rs.next()) rs.getString(1) else "" } }
    }

    private fun selectUndoHeader(conn: Connection, profile: ByteArray, threadId: String?, turnId: String?): RowHeader? {
        val where = when {
            !turnId.isNullOrBlank() && threadId != null -> "profile = ? AND turn_id = ? AND thread_id = ? AND status != 'UNDONE' LIMIT 1"
            !turnId.isNullOrBlank() -> "profile = ? AND turn_id = ? AND status != 'UNDONE' LIMIT 1"
            threadId != null -> "profile = ? AND thread_id = ? AND status != 'UNDONE' ORDER BY seq DESC LIMIT 1"
            else -> "profile = ? AND status != 'UNDONE' ORDER BY seq DESC LIMIT 1"
        }
        return conn.prepareStatement("SELECT seq, thread_id, turn_id, created_at_ms, status, reason FROM checkpoints WHERE $where").use { ps ->
            ps.setBytes(1, profile)
            when {
                !turnId.isNullOrBlank() && threadId != null -> { ps.setString(2, turnId); ps.setString(3, threadId) }
                !turnId.isNullOrBlank() -> ps.setString(2, turnId)
                threadId != null -> ps.setString(2, threadId)
            }
            ps.executeQuery().use { rs -> if (rs.next()) readHeader(rs) else null }
        }
    }

    private fun findBlockingLaterRow(conn: Connection, profile: ByteArray, seq: Long): String? =
        conn.prepareStatement("SELECT status, reason FROM checkpoints WHERE profile = ? AND seq > ? AND status IN ('BLOCKED', 'UNDOING') ORDER BY seq DESC LIMIT 1").use { ps ->
            ps.setBytes(1, profile); ps.setLong(2, seq)
            ps.executeQuery().use { rs -> if (rs.next()) rs.getString(2) ?: "later checkpoint has status ${rs.getString(1)}" else null }
        }

    private fun insertCheckpointRow(conn: Connection, profile: ByteArray, threadId: String, turnId: String, createdAtMs: Long, status: String, reason: String?): Long {
        conn.prepareStatement("INSERT INTO checkpoints(profile, thread_id, turn_id, created_at_ms, status, reason) VALUES (?, ?, ?, ?, ?, ?)").use { ps ->
            ps.setBytes(1, profile); ps.setString(2, threadId); ps.setString(3, turnId); ps.setLong(4, createdAtMs); ps.setString(5, status); setOptText(ps, 6, reason); ps.executeUpdate()
        }
        return conn.createStatement().use { st -> st.executeQuery("SELECT last_insert_rowid()").use { rs -> if (rs.next()) rs.getLong(1) else throw IOException("No checkpoint seq.") } }
    }

    private fun loadFiles(conn: Connection, seq: Long): List<CheckpointFileEntry> = buildList {
        conn.prepareStatement("SELECT path, action, before_sha, after_sha, before_mode, after_mode, attributed FROM checkpoint_files WHERE seq = ? ORDER BY path ASC").use { ps ->
            ps.setLong(1, seq)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    add(CheckpointFileEntry(rs.getString(1), rs.getString(2), rs.getBytes(3)?.let(::bytes32ToHex), rs.getBytes(4)?.let(::bytes32ToHex), rs.getString(5), rs.getString(6), rs.getInt(7) == 1))
                }
            }
        }
    }

    private fun readHeader(rs: java.sql.ResultSet) = RowHeader(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6))
    private fun toCheckpoint(h: RowHeader, files: List<CheckpointFileEntry>) =
        TurnCheckpoint(h.turnId, h.threadId, h.createdAtMs, files, undone = h.status == STATUS_UNDONE, reversible = h.status == STATUS_READY, unreversibleReason = h.reason, workspaceId = workspaceId, workspaceSeq = h.seq)

    private fun <T> withTx(block: (Connection) -> T): T {
        ensureStateDir()
        DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath().normalize()}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("PRAGMA journal_mode = WAL"); st.execute("PRAGMA synchronous = FULL"); st.execute("PRAGMA foreign_keys = ON")
                st.execute("PRAGMA busy_timeout = 5000"); st.execute("PRAGMA secure_delete = ON"); st.execute("BEGIN IMMEDIATE")
            }
            try {
                ensureSchema(conn)
                return block(conn).also { conn.createStatement().use { it.execute("COMMIT") } }
            } catch (err: Throwable) {
                runCatching { conn.createStatement().use { it.execute("ROLLBACK") } }
                throw err
            }
        }
    }

    private fun ensureSchema(conn: Connection) {
        conn.createStatement().use { st ->
            val uv = st.executeQuery("PRAGMA user_version").use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            if (uv == SCHEMA_VERSION) return
            if (uv != 0) throw IOException("Unsupported checkpoints.db schema version $uv (expected $SCHEMA_VERSION).")
            st.execute(DDL_CHECKPOINTS); st.execute(DDL_CHECKPOINTS_IDX); st.execute(DDL_BLOBS); st.execute(DDL_FILES); st.execute(DDL_FILES_BLOB_IDX)
            st.execute("PRAGMA user_version = $SCHEMA_VERSION")
        }
    }

    private fun ensureStateDir() {
        if (!Files.isDirectory(stateDir)) {
            Files.createDirectories(stateDir)
            runCatching { Files.setPosixFilePermissions(stateDir, PosixFilePermissions.fromString("rwx------")) }
        }
    }

    private fun setOptBlob(ps: PreparedStatement, index: Int, value: ByteArray?) = if (value == null) ps.setNull(index, Types.BLOB) else ps.setBytes(index, value)
    private fun setOptText(ps: PreparedStatement, index: Int, value: String?) = if (value == null) ps.setNull(index, Types.VARCHAR) else ps.setString(index, value)

    private data class RowHeader(val seq: Long, val threadId: String, val turnId: String, val createdAtMs: Long, val status: String, val reason: String?)
    internal class ActiveTurnConflictException(message: String) : IOException(message)

    internal class WorkspaceLockState(private val lockFile: Path) {
        val mutex = ReentrantLock()
        val activeHolds = LinkedHashSet<TurnLockHold>()
        val activeWriterHolds = LinkedHashSet<AutoCloseable>()
        private var channel: FileChannel? = null
        private var fileLock: FileLock? = null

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
        private val lockPool = ConcurrentHashMap<Path, WorkspaceLockState>()

        private val DDL_CHECKPOINTS = """
            CREATE TABLE IF NOT EXISTS checkpoints(
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                profile BLOB NOT NULL CHECK(length(profile) = 32),
                thread_id TEXT NOT NULL CHECK(length(thread_id) > 0),
                turn_id TEXT NOT NULL CHECK(length(turn_id) > 0),
                created_at_ms INTEGER NOT NULL,
                status TEXT NOT NULL CHECK(status IN ('READY', 'UNDOING', 'UNDONE', 'BLOCKED')),
                reason TEXT,
                UNIQUE(profile, turn_id)
            ) STRICT
        """.trimIndent()
        private const val DDL_CHECKPOINTS_IDX = "CREATE INDEX IF NOT EXISTS cp_profile_thread ON checkpoints(profile, thread_id, seq DESC)"
        private val DDL_BLOBS = "CREATE TABLE IF NOT EXISTS checkpoint_blobs(sha256 BLOB PRIMARY KEY CHECK(length(sha256) = 32), data BLOB NOT NULL) STRICT, WITHOUT ROWID"
        private val DDL_FILES = """
            CREATE TABLE IF NOT EXISTS checkpoint_files(
                seq INTEGER NOT NULL REFERENCES checkpoints(seq) ON DELETE CASCADE,
                path TEXT NOT NULL CHECK(length(path) > 0),
                action TEXT NOT NULL CHECK(action IN ('added', 'modified', 'deleted')),
                before_sha BLOB REFERENCES checkpoint_blobs(sha256),
                after_sha BLOB CHECK(after_sha IS NULL OR length(after_sha) = 32),
                before_mode TEXT, after_mode TEXT,
                attributed INTEGER NOT NULL CHECK(attributed IN (0, 1)),
                PRIMARY KEY(seq, path),
                CHECK((action = 'added' AND before_sha IS NULL AND before_mode IS NULL AND after_sha IS NOT NULL)
                   OR (action = 'modified' AND before_sha IS NOT NULL AND after_sha IS NOT NULL)
                   OR (action = 'deleted' AND before_sha IS NOT NULL AND after_sha IS NULL AND after_mode IS NULL))
            ) STRICT, WITHOUT ROWID
        """.trimIndent()
        private const val DDL_FILES_BLOB_IDX = "CREATE INDEX IF NOT EXISTS cp_file_blobs ON checkpoint_files(before_sha)"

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
