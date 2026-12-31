package cc.noharry.bothy.desktop.tools.fs

import com.sun.jna.Platform
import java.io.IOException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class QuickFileStat(val size: Long, val mtimeMillis: Long, val permissions: String? = null)
data class GuardedDirectoryListing(val entries: List<GuardedEntry>, val complete: Boolean)

data class WorkspaceMutationDiff(
    val mutated: Boolean,
    val added: List<String> = emptyList(),
    val modified: List<String> = emptyList(),
    val deleted: List<String> = emptyList(),
    val complete: Boolean = true,
) {
    val allPaths: List<String> get() = (added + modified + deleted).distinct().sorted()
}

data class ManagedFileMutation(
    val path: String,
    val beforeExisted: Boolean,
    val beforeSha256: String?,
    val beforePermissions: String? = null,
    val beforeBytes: ByteArray? = null,
    val afterExisted: Boolean,
    val afterSha256: String?,
    val afterPermissions: String? = null,
    val movedFromPath: String? = null,
    val opSeq: Long = 0L,
) {
    override fun equals(other: Any?): Boolean = this === other || (other is ManagedFileMutation &&
        path == other.path && beforeExisted == other.beforeExisted && beforeSha256 == other.beforeSha256 &&
        beforePermissions == other.beforePermissions && (beforeBytes?.contentEquals(other.beforeBytes ?: return false) ?: (other.beforeBytes == null)) &&
        afterExisted == other.afterExisted && afterSha256 == other.afterSha256 && afterPermissions == other.afterPermissions &&
        movedFromPath == other.movedFromPath && opSeq == other.opSeq)

    override fun hashCode(): Int = listOf(path, beforeExisted, beforeSha256, beforePermissions, beforeBytes?.contentHashCode(), afterExisted, afterSha256, afterPermissions, movedFromPath, opSeq).hashCode()
}

data class CheckpointFileEntry(
    val path: String,
    val action: String, // "added" | "modified" | "deleted"
    val beforeSha256: String?,
    val afterSha256: String?,
    val beforePermissions: String? = null,
    val afterPermissions: String? = null,
    val attributed: Boolean = true,
)

data class TurnCheckpoint(
    val turnId: String,
    val threadId: String,
    val createdAtEpochMillis: Long,
    val files: List<CheckpointFileEntry>,
    val undone: Boolean = false,
    val reversible: Boolean = true,
    val unreversibleReason: String? = null,
    val workspaceId: String? = null,
    val workspaceGeneration: String? = null,
    val workspaceSeq: Long? = null,
)

data class TurnUndoResult(
    val ok: Boolean,
    val turnId: String?,
    val restoredFiles: List<String> = emptyList(),
    val deletedFiles: List<String> = emptyList(),
    val conflicts: List<String> = emptyList(),
    val unattributedPaths: List<String> = emptyList(),
    val confirmationToken: String? = null,
    val message: String = "",
)

class CheckpointCommitException(message: String, cause: Throwable) : IOException(message, cause)

/**
 * Minimal single-SQLite workspace checkpoint & undo coordinator over [WorkspacePathGuard].
 * Preserves preimage deduplication, conflict detection, unattributed-edit confirmation, crash-safe
 * `UNDOING` / `BLOCKED` barriers, and guarded rollback inside <= 900 total LOC.
 */
class WorkspaceCheckpointManager(
    private val pathGuard: WorkspacePathGuard,
    private val checkpointRoot: Path,
    private val maxTrackedFiles: Int = 3_000,
    private val maxFileBytes: Long = WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES,
    private val maxTotalTurnSnapshotBytes: Long = 32L * 1024L * 1024L,
    private val maxTotalStreamHashBytes: Long = 32L * 1024L * 1024L,
    private val excludedRoots: Set<Path> = emptySet(),
    private val hasExternalActiveProcesses: () -> Boolean = { false },
    val ownerId: String = UUID.randomUUID().toString(),
    val bothyHome: Path = WorkspaceCheckpointStore.defaultBothyHome(),
) {
    internal val store = WorkspaceCheckpointStore(pathGuard.canonicalRoot, bothyHome)
    private val profileBytes: ByteArray = WorkspaceCheckpointStore.profileDigest(canonicalOrNormalized(checkpointRoot))
    private class CooldownDeadline(val untilNanos: Long)

    private val activeBaselines = ConcurrentHashMap<String, TurnBaseline>()
    private val closed = AtomicBoolean(false)
    private val quickIndexDegraded = AtomicReference<CooldownDeadline?>(null)

    init {
        val normStore = canonicalOrNormalized(checkpointRoot)
        if (pathGuard.canonicalRoot == normStore || pathGuard.canonicalRoot.startsWith(normStore)) {
            throw IllegalArgumentException("Workspace root '${pathGuard.canonicalRoot}' must not overlap checkpoint storage '$checkpointRoot'.")
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeBaselines.values.toList().forEach { it.releaseLock() }
        activeBaselines.clear()
    }

    fun recordManagedMutation(threadId: String, mutation: ManagedFileMutation) {
        val baseline = activeBaselines[threadId]
        if (baseline != null) baseline.recordManaged(mutation) else if (activeBaselines.isNotEmpty()) store.markExternalMutation()
    }
    fun recordManagedMutation(baseline: TurnBaseline, mutation: ManagedFileMutation) { baseline.recordManaged(mutation) }
    fun recordShellActivity(threadId: String? = null) {
        val exact = threadId?.let { activeBaselines[it] }
        when {
            exact != null -> exact.recordShell()
            activeBaselines.isNotEmpty() -> activeBaselines.values.forEach { it.recordShell() }
            else -> store.markExternalMutation()
        }
    }
    fun recordUnattributedActivity(threadId: String? = null) = recordShellActivity(threadId)

    internal fun captureQuickIndexWithCooldown(
        maxDurationMillis: Long = DEFAULT_QUICK_INDEX_DURATION_MILLIS,
        cooldownMillis: Long = QUICK_INDEX_COOLDOWN_MILLIS,
        clockNanos: () -> Long = System::nanoTime,
    ): Pair<Map<String, QuickFileStat>, Boolean>? {
        val now = clockNanos()
        val active = quickIndexDegraded.get()
        if (active != null && now - active.untilNanos < 0L) return null
        val captured = captureQuickIndex(maxDurationMillis, clockNanos)
        if (!captured.second) {
            if (cooldownMillis > 0L) quickIndexDegraded.set(CooldownDeadline(clockNanos() + TimeUnit.MILLISECONDS.toNanos(cooldownMillis)))
            return null
        }
        if (active != null) quickIndexDegraded.compareAndSet(active, null)
        return captured
    }

    fun captureQuickIndex(
        maxDurationMillis: Long = DEFAULT_QUICK_INDEX_DURATION_MILLIS,
        clockNanos: () -> Long = System::nanoTime,
    ): Pair<Map<String, QuickFileStat>, Boolean> {
        val result = LinkedHashMap<String, QuickFileStat>(); var truncated = false; var permOk = true; val isWin = Platform.isWindows()
        val walkOk = walkWorkspace(maxDurationMillis = maxDurationMillis, clockNanos = clockNanos) { rel, path, entry ->
            if (result.size >= maxTrackedFiles) { truncated = true; return@walkWorkspace false }
            val perms = if (isWin) null else runCatching { pathGuard.permissions(path)?.let(PosixFilePermissions::toString) }.getOrNull()
            if (!isWin && perms == null) permOk = false
            result[rel] = QuickFileStat(entry.sizeBytes ?: 0L, entry.modifiedAtMillis ?: 0L, perms); true
        }
        return result to (walkOk && !truncated && permOk)
    }

    fun diffQuickIndex(
        before: Map<String, QuickFileStat>,
        beforeComplete: Boolean = true,
        maxDurationMillis: Long = DEFAULT_QUICK_INDEX_DURATION_MILLIS,
        cooldownMillis: Long = QUICK_INDEX_COOLDOWN_MILLIS,
        clockNanos: () -> Long = System::nanoTime,
    ): WorkspaceMutationDiff {
        val (after, afterComplete) = captureQuickIndex(maxDurationMillis, clockNanos)
        if (!afterComplete && cooldownMillis > 0L) quickIndexDegraded.set(CooldownDeadline(clockNanos() + TimeUnit.MILLISECONDS.toNanos(cooldownMillis)))
        val added = mutableListOf<String>(); val modified = mutableListOf<String>(); val deleted = mutableListOf<String>()
        for ((p, stat) in after) {
            val prev = before[p]
            if (prev == null) { if (beforeComplete) added += p }
            else if (prev.size != stat.size || prev.mtimeMillis != stat.mtimeMillis || prev.permissions != stat.permissions) modified += p
        }
        if (afterComplete) before.keys.filter { it !in after }.forEach { deleted += it }
        return WorkspaceMutationDiff(added.isNotEmpty() || modified.isNotEmpty() || deleted.isNotEmpty(), added.sorted(), modified.sorted(), deleted.sorted(), beforeComplete && afterComplete)
    }

    @JvmOverloads
    fun beginTurn(threadId: String, turnId: String, readOnly: Boolean = false): TurnBaseline {
        ensureOpen()
        val hold = store.acquireTurnHold(readOnly = readOnly)
        val baseline = TurnBaseline(turnId, threadId, hold, readOnly = readOnly)
        if (readOnly) return baseline
        if (hasExternalActiveProcesses()) { hold.sawWriterOverlap = true; hold.overlapped = true }
        activeBaselines[threadId]?.let { prev -> prev.lockHold.overlapped = true; hold.overlapped = true }
        activeBaselines[threadId] = baseline
        try {
            captureBaseline(baseline); return baseline
        } catch (err: Throwable) {
            activeBaselines.remove(threadId, baseline); baseline.releaseLock(); throw err
        }
    }

    fun commitTurn(baseline: TurnBaseline, turnIdOverride: String? = null): TurnCheckpoint? {
        val effectiveTurnId = turnIdOverride?.takeIf { it.isNotBlank() } ?: baseline.turnId
        try {
            ensureOpen()
            if (baseline.readOnly) return null
            val hasLocalMutations = baseline.shellOrUnattributed || baseline.managedMutations.isNotEmpty()
            if (baseline.lockHold.isOverlappedForCommit(hasLocalMutations) || hasExternalActiveProcesses()) {
                if (hasLocalMutations) store.recordBlocked(profileBytes, baseline.threadId, effectiveTurnId, "overlapped-concurrent-turn-or-process")
                return null
            }
            val (entries, preimages, blockedReason) = computeDiff(baseline)
            if (blockedReason != null) { store.recordBlocked(profileBytes, baseline.threadId, effectiveTurnId, blockedReason); return null }
            if (entries.isEmpty() || (!hasLocalMutations && entries.none { it.attributed })) return null
            if (baseline.lockHold.isOverlappedForCommit(hasLocalMutations = true) || hasExternalActiveProcesses()) {
                store.recordBlocked(profileBytes, baseline.threadId, effectiveTurnId, "overlapped-concurrent-turn-or-process"); return null
            }
            return store.recordReady(profileBytes, baseline.threadId, effectiveTurnId, System.currentTimeMillis(), entries, preimages)
        } catch (err: Throwable) {
            if (!closed.get()) runCatching { store.recordBlocked(profileBytes, baseline.threadId, effectiveTurnId, "checkpoint-commit-failed") }
            if (err is CheckpointCommitException) throw err
            throw CheckpointCommitException("Checkpoint commit failed: ${err.message}", err)
        } finally {
            activeBaselines.remove(baseline.threadId, baseline); baseline.releaseLock()
        }
    }

    fun recordCommitFailureBarrier(threadId: String, turnId: String, reason: String = "checkpoint-commit-failed") {
        if (closed.get()) return
        runCatching { store.withExclusiveLock(allowDuringActiveTurn = true) { store.recordBlocked(profileBytes, threadId, turnId.ifBlank { "blocked-${UUID.randomUUID()}" }, reason) } }
    }

    fun listCheckpoints(threadId: String? = null, limit: Int = 200): List<TurnCheckpoint> {
        ensureOpen()
        return store.withExclusiveLock(allowDuringActiveTurn = true) { store.listCheckpoints(profileBytes, threadId, limit) }
    }

    fun purgeThreadCheckpoints(threadId: String) {
        ensureOpen()
        store.withExclusiveLock(allowDuringActiveTurn = true) { store.purgeThread(profileBytes, threadId) }
    }

    fun undoTurn(
        threadId: String? = null,
        turnId: String? = null,
        confirmedUnattributedPaths: Set<String> = emptySet(),
        confirmedCheckpointToken: String? = null,
        validateTarget: (TurnCheckpoint) -> String? = { null },
    ): TurnUndoResult = try {
        ensureOpen()
        store.withExclusiveLock(allowDuringActiveTurn = false) {
            if (hasExternalActiveProcesses()) return@withExclusiveLock TurnUndoResult(false, turnId, message = "Cannot undo while background shell process is active.")
            val loaded = store.loadUndoCandidate(profileBytes, threadId, turnId, maxFileBytes, maxTotalTurnSnapshotBytes * 2L)
                ?: return@withExclusiveLock TurnUndoResult(false, turnId, message = "No reversible workspace checkpoint found.")
            if (loaded.status != WorkspaceCheckpointStore.STATUS_READY) {
                return@withExclusiveLock TurnUndoResult(false, loaded.checkpoint.turnId, conflicts = listOf(loaded.blockedReason ?: "checkpoint blocked"), message = "Refused undo: ${loaded.blockedReason ?: loaded.status}")
            }
            validateTarget(loaded.checkpoint)?.let { reason ->
                return@withExclusiveLock TurnUndoResult(false, loaded.checkpoint.turnId, conflicts = listOf(reason), message = "Refused undo: $reason")
            }
            executeUndo(loaded.checkpoint, loaded.preimages, loaded.preimageBytes, loaded.blobConflicts, turnId, confirmedUnattributedPaths, confirmedCheckpointToken)
        }
    } catch (_: WorkspaceCheckpointStore.ActiveTurnConflictException) {
        TurnUndoResult(false, turnId, message = "Cannot undo while another turn or process is active on this workspace.")
    } catch (err: Throwable) {
        TurnUndoResult(false, turnId, conflicts = listOf("checkpoint store unavailable"), message = "Refused undo: ${err.message}")
    }

    internal fun checkpointConfirmationToken(target: TurnCheckpoint): String? = target.workspaceSeq?.let { "$it:${target.turnId}" }

    private fun executeUndo(
        target: TurnCheckpoint,
        preimages: Map<String, ByteArray>,
        initialBytes: Long,
        initialConflicts: List<String>,
        requestedTurnId: String?,
        confirmedPaths: Set<String>,
        confirmedToken: String?,
    ): TurnUndoResult {
        val token = checkpointConfirmationToken(target)
        val unattributed = target.files.filter { !it.attributed }.map { it.path }.sorted()
        if (confirmedPaths.isNotEmpty() && (requestedTurnId != target.turnId || token == null || confirmedToken != token)) {
            return TurnUndoResult(false, target.turnId, unattributedPaths = unattributed, confirmationToken = token, conflicts = listOf("unattributed undo confirmation must pin exact turnId and confirmationToken"), message = "Refused undo for turn ${target.turnId}: confirmation requires exact turnId and confirmationToken.")
        }
        val unconfirmed = unattributed.filter { it !in confirmedPaths }
        if (unconfirmed.isNotEmpty()) {
            return TurnUndoResult(false, target.turnId, unattributedPaths = unconfirmed, confirmationToken = token, conflicts = unconfirmed.map { "$it (unattributed/shell change requires explicit confirmation)" }, message = "Refused automatic undo for turn ${target.turnId}: ${unconfirmed.size} unattributed path(s) require confirmation.")
        }
        val (ops, conflicts) = validateUndoWorkspace(target, preimages, initialBytes, initialConflicts)
        if (conflicts.isNotEmpty()) return TurnUndoResult(false, target.turnId, conflicts = conflicts, message = "Refused unsafe undo: ${conflicts.size} conflict(s) detected.")
        val seq = checkNotNull(target.workspaceSeq)
        if (!store.transitionStatus(seq, WorkspaceCheckpointStore.STATUS_READY, WorkspaceCheckpointStore.STATUS_UNDOING)) {
            return TurnUndoResult(false, target.turnId, message = "Checkpoint ${target.turnId} is no longer ready to undo.")
        }
        val applied = mutableListOf<Pair<UndoOp, Any?>>(); val restored = mutableListOf<String>(); val deleted = mutableListOf<String>(); val dirs = LinkedHashSet<Path>()
        try {
            applyUndoOps(ops, applied, restored, deleted, dirs)
            dirs.forEach { pathGuard.fsyncDirectory(it) }
            store.transitionStatus(seq, WorkspaceCheckpointStore.STATUS_UNDOING, WorkspaceCheckpointStore.STATUS_UNDONE)
            return TurnUndoResult(true, target.turnId, restored.sorted(), deleted.sorted(), message = "Undid turn ${target.turnId}.")
        } catch (err: Throwable) {
            val rolledBack = rollbackApplied(applied, dirs)
            val cleanRecovery = err !is WorkspaceRollbackException && rolledBack
            runCatching {
                if (cleanRecovery) store.transitionStatus(seq, WorkspaceCheckpointStore.STATUS_UNDOING, WorkspaceCheckpointStore.STATUS_READY)
                else store.transitionStatus(seq, WorkspaceCheckpointStore.STATUS_UNDOING, WorkspaceCheckpointStore.STATUS_BLOCKED, "incomplete-undo-rollback")
            }
            return TurnUndoResult(false, target.turnId, conflicts = listOf(err.message ?: "undo failed"), message = if (cleanRecovery) "Undo aborted and rolled back cleanly: ${err.message}" else "Undo failed with incomplete rollback: ${err.message}")
        }
    }

    private fun captureBaseline(baseline: TurnBaseline) {
        var readBudget = 0L; var hashBudget = 0L; var truncated = false; val isWin = Platform.isWindows()
        val walkOk = walkWorkspace { rel, path, entry ->
            if (baseline.entries.size >= maxTrackedFiles) { truncated = true; return@walkWorkspace false }
            val perms = runCatching { pathGuard.permissions(path)?.let(PosixFilePermissions::toString) }.getOrNull()
            if (!isWin && perms == null) { baseline.entries[rel] = BaselineEntry.Uncaptured(null, null); return@walkWorkspace true }
            val size = entry.sizeBytes ?: run { baseline.entries[rel] = BaselineEntry.Uncaptured(null, perms); return@walkWorkspace true }
            val rem = (maxTotalTurnSnapshotBytes - readBudget).coerceAtLeast(0L)
            if (size > maxFileBytes || size > rem) {
                val hr = runCatching { pathGuard.streamSha256(path, (maxTotalStreamHashBytes - hashBudget).coerceAtLeast(0L)) }.getOrNull()
                if (hr != null) hashBudget += hr.bytesRead
                baseline.entries[rel] = BaselineEntry.Uncaptured(hr?.sha256, perms); return@walkWorkspace true
            }
            val bytes = runCatching { pathGuard.read(path, maxBytes = minOf(maxFileBytes, rem)) }.getOrNull()
            if (bytes == null || readBudget + bytes.size > maxTotalTurnSnapshotBytes) { baseline.entries[rel] = BaselineEntry.Uncaptured(null, perms); return@walkWorkspace true }
            readBudget += bytes.size
            baseline.entries[rel] = BaselineEntry.Captured(WorkspaceCheckpointStore.sha256Hex(bytes), perms, bytes); true
        }
        baseline.complete = walkOk && !truncated
    }

    private data class DiffOutcome(val entries: List<CheckpointFileEntry>, val preimages: Map<String, ByteArray>, val blockedReason: String?)

    private fun computeDiff(baseline: TurnBaseline): DiffOutcome {
        if (!baseline.complete) return DiffOutcome(emptyList(), emptyMap(), "incomplete-baseline-scan")
        val after = LinkedHashMap<String, Pair<String, String?>>(); val isWin = Platform.isWindows(); var truncated = false; var scanError: String? = null; var hashBudget = 0L
        val walkOk = walkWorkspace { rel, path, entry ->
            if (after.size >= maxTrackedFiles) { truncated = true; return@walkWorkspace false }
            val perms = runCatching { pathGuard.permissions(path)?.let(PosixFilePermissions::toString) }.getOrNull()
            if (!isWin && perms == null) { scanError = "permissions-unavailable:$rel"; return@walkWorkspace false }
            val size = entry.sizeBytes ?: run { scanError = "missing-size:$rel"; return@walkWorkspace false }
            val prev = baseline.entries[rel]
            if (size > maxFileBytes) {
                val hr = runCatching { pathGuard.streamSha256(path, (maxTotalStreamHashBytes - hashBudget).coerceAtLeast(0L)) }.getOrNull()
                if (hr != null) hashBudget += hr.bytesRead
                if (prev !is BaselineEntry.Uncaptured || hr?.sha256 == null || prev.sha256 != hr.sha256 || prev.perms != perms) { scanError = "uncaptured-oversized-mutation:$rel"; return@walkWorkspace false }
                after[rel] = hr.sha256 to perms; return@walkWorkspace true
            }
            val bytes = runCatching { pathGuard.read(path, maxBytes = maxFileBytes) }.getOrNull() ?: run { scanError = "unreadable-post-turn-file:$rel"; return@walkWorkspace false }
            after[rel] = WorkspaceCheckpointStore.sha256Hex(bytes) to perms; true
        }
        if (scanError != null) return DiffOutcome(emptyList(), emptyMap(), scanError)
        if (!walkOk || truncated) return DiffOutcome(emptyList(), emptyMap(), "incomplete-post-turn-scan")
        val entries = mutableListOf<CheckpointFileEntry>(); val preimages = LinkedHashMap<String, ByteArray>()
        for ((rel, post) in after) {
            val (sha, perms) = post
            when (val prev = baseline.entries[rel]) {
                null -> entries += CheckpointFileEntry(rel, "added", null, sha, null, perms, isAttributed(baseline, rel, null, true, sha, perms))
                is BaselineEntry.Uncaptured -> if (prev.sha256 == null || prev.sha256 != sha || prev.perms != perms) return DiffOutcome(emptyList(), emptyMap(), "modified-uncaptured-file:$rel")
                is BaselineEntry.Captured -> if (prev.sha256 != sha || prev.perms != perms) {
                    entries += CheckpointFileEntry(rel, "modified", prev.sha256, sha, prev.perms, perms, isAttributed(baseline, rel, prev, true, sha, perms))
                    preimages.putIfAbsent(prev.sha256, prev.bytes)
                }
            }
        }
        for ((rel, prev) in baseline.entries) {
            if (rel in after) continue
            when (prev) {
                is BaselineEntry.Uncaptured -> return DiffOutcome(emptyList(), emptyMap(), "deleted-uncaptured-file:$rel")
                is BaselineEntry.Captured -> {
                    entries += CheckpointFileEntry(rel, "deleted", prev.sha256, null, prev.perms, null, isAttributed(baseline, rel, prev, false, null, null))
                    preimages.putIfAbsent(prev.sha256, prev.bytes)
                }
            }
        }
        return DiffOutcome(entries.sortedBy { it.path }, preimages, null)
    }

    private fun isAttributed(baseline: TurnBaseline, rel: String, prev: BaselineEntry.Captured?, afterExisted: Boolean, afterSha: String?, afterPerms: String?): Boolean {
        val chain = baseline.managedMutations[rel]?.takeIf { it.isNotEmpty() } ?: return false
        val isWin = Platform.isWindows()
        var expExisted = prev != null; var expSha = prev?.sha256; var expPerms = prev?.perms
        for (m in chain) {
            if (m.beforeExisted != expExisted || m.beforeSha256 != expSha || (!isWin && m.beforePermissions != expPerms)) return false
            expExisted = m.afterExisted; expSha = m.afterSha256; expPerms = m.afterPermissions
        }
        return expExisted == afterExisted && expSha == afterSha && (isWin || expPerms == afterPerms)
    }

    private fun validateUndoWorkspace(target: TurnCheckpoint, preimages: Map<String, ByteArray>, initialBytes: Long, initialConflicts: List<String>): Pair<List<UndoOp>, List<String>> {
        val conflicts = initialConflicts.toMutableList(); val ops = mutableListOf<UndoOp>()
        val maxUndoBytes = maxTotalTurnSnapshotBytes * 2L; var totalBytes = initialBytes; val isWin = Platform.isWindows()
        for (entry in target.files) {
            val resolved = runCatching { pathGuard.parsePath(entry.path) }.getOrNull() ?: run { conflicts += "${entry.path} (invalid path)"; continue }
            if (isExcluded(resolved)) { conflicts += "${entry.path} (excluded path)"; continue }
            val before = entry.beforeSha256?.let(preimages::get)
            val beforePerms = entry.beforePermissions?.let { runCatching { PosixFilePermissions.fromString(it) }.getOrNull() }
            if (entry.action == "deleted") {
                when {
                    pathGuard.stat(resolved) != null -> conflicts += "${entry.path} (recreated outside checkpoint)"
                    before == null -> conflicts += "${entry.path} (pre-turn blob missing)"
                    !isWin && beforePerms == null -> conflicts += "${entry.path} (missing POSIX pre-turn permissions)"
                    else -> ops += UndoOp(entry, resolved, null, null, null, before, beforePerms)
                }
                continue
            }
            val snap = runCatching { pathGuard.snapshot(resolved, maxBytes = maxFileBytes) }.getOrNull()
            val curPerms = runCatching { pathGuard.permissions(resolved) }.getOrNull()
            val curPermsStr = curPerms?.let(PosixFilePermissions::toString)
            when {
                snap == null -> conflicts += "${entry.path} (expected file missing or oversized)"
                snap.second.sha256 != entry.afterSha256 -> conflicts += "${entry.path} (modified outside checkpoint)"
                !isWin && entry.afterPermissions != null && curPermsStr != entry.afterPermissions -> conflicts += "${entry.path} (permissions modified outside checkpoint)"
                entry.action == "modified" && before == null -> conflicts += "${entry.path} (pre-turn blob missing)"
                entry.action == "modified" && !isWin && beforePerms == null -> conflicts += "${entry.path} (missing POSIX pre-turn permissions)"
                totalBytes + snap.first.size > maxUndoBytes -> conflicts += "${entry.path} (undo memory budget exceeded)"
                else -> {
                    totalBytes += snap.first.size
                    ops += UndoOp(entry, resolved, snap.second.key, snap.first, curPerms, if (entry.action == "modified") before else null, if (entry.action == "modified") beforePerms else null)
                }
            }
        }
        return ops to conflicts
    }

    private fun applyUndoOps(ops: List<UndoOp>, applied: MutableList<Pair<UndoOp, Any?>>, restored: MutableList<String>, deleted: MutableList<String>, dirs: MutableSet<Path>) {
        for (op in ops) {
            op.path.parent?.let { dirs.add(it) }
            when (op.entry.action) {
                "added" -> { pathGuard.delete(op.path, expectedKey = op.currentKey); applied += op to null; deleted += op.entry.path }
                "modified" -> {
                    val tmp = op.path.resolveSibling(".bothy-undo-${UUID.randomUUID()}")
                    val tmpKey = pathGuard.create(tmp, checkNotNull(op.beforeBytes), op.beforePerms, fsync = true)
                    try { pathGuard.move(tmp, op.path, replace = true, expectedKey = tmpKey, destinationKey = op.currentKey) } finally { runCatching { pathGuard.delete(tmp) } }
                    applied += op to tmpKey; restored += op.entry.path
                }
                "deleted" -> {
                    dirs += ensureParents(op.path); val createdKey = atomicCreateNew(op.path, checkNotNull(op.beforeBytes), op.beforePerms); applied += op to createdKey; restored += op.entry.path
                }
            }
        }
    }

    private fun atomicCreateNew(target: Path, bytes: ByteArray, perms: Set<PosixFilePermission>?): Any {
        val tmp = target.resolveSibling(".bothy-new-${UUID.randomUUID()}")
        val tmpKey = pathGuard.create(tmp, bytes, perms, fsync = true)
        try { pathGuard.move(tmp, target, replace = false, expectedKey = tmpKey); return tmpKey } catch (err: Throwable) { runCatching { pathGuard.delete(tmp) }; throw err }
    }

    private fun rollbackApplied(applied: List<Pair<UndoOp, Any?>>, dirs: Set<Path>): Boolean {
        var allOk = true
        for ((op, appliedKey) in applied.asReversed()) {
            val ok = runCatching {
                when (op.entry.action) {
                    "added" -> atomicCreateNew(op.path, checkNotNull(op.currentBytes), op.currentPerms)
                    "modified" -> {
                        val tmp = op.path.resolveSibling(".bothy-rb-${UUID.randomUUID()}")
                        val tmpKey = pathGuard.create(tmp, checkNotNull(op.currentBytes), op.currentPerms, fsync = true)
                        try { pathGuard.move(tmp, op.path, replace = true, expectedKey = tmpKey, destinationKey = appliedKey) } finally { runCatching { pathGuard.delete(tmp) } }
                    }
                    "deleted" -> pathGuard.delete(op.path, expectedKey = appliedKey)
                }
            }.isSuccess
            if (!ok) allOk = false
        }
        dirs.forEach { if (runCatching { pathGuard.fsyncDirectory(it) }.isFailure) allOk = false }
        return allOk
    }

    private fun ensureParents(target: Path): List<Path> {
        val missing = ArrayList<Path>(); var cur: Path? = target.parent
        while (cur != null && cur != pathGuard.canonicalRoot && cur.startsWith(pathGuard.canonicalRoot) && pathGuard.stat(cur) == null) { missing.add(cur); cur = cur.parent }
        val created = ArrayList<Path>()
        for (dir in missing.asReversed()) { pathGuard.mkdir(dir); created.add(dir); dir.parent?.let { created.add(it) } }
        return created
    }

    private fun walkWorkspace(
        maxDurationMillis: Long = 0L,
        clockNanos: () -> Long = System::nanoTime,
        onFile: (relativePath: String, absolutePath: Path, entry: GuardedEntry) -> Boolean,
    ): Boolean {
        val excludedPaths = computeExcludedPaths()
        val startNanos = clockNanos()
        val budgetNanos = if (maxDurationMillis > 0L) TimeUnit.MILLISECONDS.toNanos(maxDurationMillis) else Long.MAX_VALUE
        var seen = 0
        var allOk = true; val stack = ArrayDeque<Path>().apply { add(pathGuard.canonicalRoot) }
        while (stack.isNotEmpty()) {
            if (budgetNanos != Long.MAX_VALUE && clockNanos() - startNanos >= budgetNanos) return false
            val dir = stack.removeLast()
            val listing = runCatching { pathGuard.listDirectoryChecked(dir) }.getOrNull() ?: run { allOk = false; continue }
            if (!listing.complete) allOk = false
            for (entry in listing.entries) {
                if (budgetNanos != Long.MAX_VALUE && (++seen and 63) == 0 && clockNanos() - startNanos >= budgetNanos) return false
                if (entry.isDirectory && entry.name.lowercase(Locale.ROOT) in SKIPPED_DIRS) continue
                val child = dir.resolve(entry.name)
                if (isExcluded(child, excludedPaths)) continue
                if (entry.isDirectory) stack.add(child)
                else if (!onFile(pathGuard.relativeDisplay(child), child, entry)) return false
            }
        }
        return allOk
    }

    private fun computeExcludedPaths(): Set<Path> = buildSet {
        add(canonicalOrNormalized(checkpointRoot)); add(store.stateDir.toAbsolutePath().normalize())
        add(bothyHome.toAbsolutePath().normalize().resolve("run")); add(canonicalOrNormalized(bothyHome).resolve("run"))
        excludedRoots.forEach { add(canonicalOrNormalized(it)) }
    }.filterTo(HashSet()) { it.startsWith(pathGuard.canonicalRoot) && it != pathGuard.canonicalRoot }

    private fun isExcluded(path: Path, precomputed: Set<Path> = computeExcludedPaths()): Boolean {
        val norm = path.toAbsolutePath().normalize()
        if (pathGuard.isProtectedPath(norm)) return true
        return precomputed.any { norm == it || norm.startsWith(it) }
    }

    private fun ensureOpen() { if (closed.get()) throw IOException("WorkspaceCheckpointManager is closed.") }

    internal sealed interface BaselineEntry {
        class Captured(val sha256: String, val perms: String?, val bytes: ByteArray) : BaselineEntry
        class Uncaptured(val sha256: String?, val perms: String?) : BaselineEntry
    }

    private data class UndoOp(
        val entry: CheckpointFileEntry, val path: Path, val currentKey: Any?, val currentBytes: ByteArray?,
        val currentPerms: Set<PosixFilePermission>?, val beforeBytes: ByteArray?, val beforePerms: Set<PosixFilePermission>?,
    )

    class TurnBaseline internal constructor(
        val turnId: String,
        val threadId: String,
        internal val lockHold: WorkspaceCheckpointStore.TurnLockHold,
        val readOnly: Boolean = false,
    ) {
        internal val entries = LinkedHashMap<String, BaselineEntry>()
        internal val managedMutations = ConcurrentHashMap<String, MutableList<ManagedFileMutation>>()
        @Volatile internal var complete: Boolean = true
        @Volatile internal var shellOrUnattributed: Boolean = false
        internal fun recordManaged(mutation: ManagedFileMutation) {
            managedMutations.computeIfAbsent(mutation.path) { mutableListOf() }.add(mutation)
            lockHold.markMutated()
        }
        internal fun recordShell() {
            shellOrUnattributed = true
            lockHold.markMutated()
        }
        internal fun releaseLock() = lockHold.release()
    }

    companion object {
        internal const val DEFAULT_QUICK_INDEX_DURATION_MILLIS = 300L
        internal const val QUICK_INDEX_COOLDOWN_MILLIS = 60_000L
        private val SKIPPED_DIRS = setOf(
            ".git", ".hg", ".svn", "node_modules", "build", "target", "dist", "out",
            ".gradle", ".idea", ".vscode", ".cxx", ".dart_tool", ".build", ".kotlin",
            ".turbo", ".next", ".parcel-cache", ".vite", ".cache",
            "__pycache__", ".venv", "venv", ".pytest_cache", ".mypy_cache", ".ruff_cache",
            "deriveddata", "pods", ".terraform", "bazel-out", "bazel-bin",
            "cmake-build-debug", "cmake-build-release",
        )

        fun protectedStorageRoots(canonicalWorkspaceRoot: Path, lexicalStorageDir: Path, canonicalStorageDir: Path, bothyHome: Path = WorkspaceCheckpointStore.defaultBothyHome()): Set<Path> = buildSet {
            add(lexicalStorageDir.toAbsolutePath().normalize()); add(canonicalStorageDir.toAbsolutePath().normalize())
            val wsId = WorkspaceCheckpointStore.workspaceDigest(canonicalWorkspaceRoot)
            for (home in setOf(bothyHome.toAbsolutePath().normalize(), canonicalOrNormalized(bothyHome))) {
                add(home.resolve("state").resolve("workspaces").resolve(wsId)); add(home.resolve("run"))
            }
        }

        fun defaultBothyHome(envLookup: (String) -> String? = System::getenv): Path = WorkspaceCheckpointStore.defaultBothyHome(envLookup)

        @JvmOverloads
        fun acquireWorkspaceTurnHold(
            canonicalWorkspaceRoot: Path,
            bothyHome: Path = WorkspaceCheckpointStore.defaultBothyHome(),
            readOnly: Boolean = false,
        ): AutoCloseable {
            val hold = WorkspaceCheckpointStore(canonicalWorkspaceRoot, bothyHome).acquireTurnHold(readOnly = readOnly)
            return AutoCloseable { hold.release() }
        }

        fun acquireProcessWriterHold(canonicalWorkspaceRoot: Path, bothyHome: Path = WorkspaceCheckpointStore.defaultBothyHome()): AutoCloseable =
            WorkspaceCheckpointStore(canonicalWorkspaceRoot, bothyHome).acquireProcessWriterHold()

        fun checkpointDbPath(canonicalWorkspaceRoot: Path, bothyHome: Path = WorkspaceCheckpointStore.defaultBothyHome()): Path =
            WorkspaceCheckpointStore(canonicalWorkspaceRoot, bothyHome).dbFile

        internal fun canonicalOrNormalized(path: Path): Path = runCatching { path.toRealPath().normalize() }.getOrElse { path.toAbsolutePath().normalize() }
    }
}
