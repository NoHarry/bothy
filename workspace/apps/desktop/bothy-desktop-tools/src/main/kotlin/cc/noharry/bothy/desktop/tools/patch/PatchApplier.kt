@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.patch

import cc.noharry.agent.vfs.patch.BoundedDiffBuilder
import cc.noharry.agent.vfs.patch.HunkApplier
import cc.noharry.agent.vfs.patch.PatchOperation
import cc.noharry.bothy.desktop.tools.fs.FileVersion
import cc.noharry.bothy.desktop.tools.fs.ManagedFileMutation
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.fs.WorkspaceRollbackException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

data class FilePatchChange(
    val path: String,
    val action: String,
    val movedFrom: String? = null,
    val addedLines: Int,
    val removedLines: Int,
)

data class PatchApplyOutcome(
    val changes: List<FilePatchChange>,
    val diffPreview: String,
    val warnings: List<String> = emptyList(),
    val committedMutations: List<ManagedFileMutation> = emptyList(),
)

/** Thrown when a commit fails and rollback could not restore prior disk state cleanly. */
class PatchRollbackException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Transactional multi-file patch applier:
 * - Rejects duplicate/aliasing operations and parent/child file-vs-directory conflicts before mutating disk.
 * - Requires unique unambiguous hunk matches, supporting both `@@ <anchor>` and unified `@@ -a,b +c,d @@` headers.
 * - Preserves per-line CRLF/LF endings, trailing newline fidelity, and POSIX permissions (including executable bit).
 * - Commits with backup/rollback journal so mid-commit failures restore prior disk state (or raise [PatchRollbackException]).
 */
class PatchApplier(
    private val pathGuard: WorkspacePathGuard,
    private val maxDiffPreviewChars: Int = 8_192,
    private val maxTotalPatchBytes: Long = 16L * 1024L * 1024L,
    private val beforeCleanup: (Path) -> Unit = {},
    private val beforeMutation: (Path, Boolean) -> Unit = { _, _ -> },
    private val afterRename: (Path, Boolean) -> Unit = { _, _ -> },
) {
    private sealed interface PlannedOp {
        val target: Path
        data class WriteNew(
            override val target: Path,
            val bytes: ByteArray,
            val perms: Set<PosixFilePermission>? = null,
            val movedFrom: Path? = null,
        ) : PlannedOp
        data class ReplaceExisting(
            override val target: Path,
            val bytes: ByteArray,
            val perms: Set<PosixFilePermission>?,
            val original: FileVersion,
            val originalBytes: ByteArray,
            val originalPerms: Set<PosixFilePermission>?,
        ) : PlannedOp
        data class MoveOnly(
            val source: Path,
            override val target: Path,
            val original: FileVersion,
            val originalBytes: ByteArray,
            val originalPerms: Set<PosixFilePermission>?,
        ) : PlannedOp
        data class DeleteExisting(
            override val target: Path,
            val original: FileVersion,
            val originalBytes: ByteArray,
            val originalPerms: Set<PosixFilePermission>?,
        ) : PlannedOp
    }

    fun apply(rawPatch: String): PatchApplyOutcome {
        val parsed = ApplyPatchParser.parse(rawPatch)
        val ops = mutableListOf<PlannedOp>()
        val changes = mutableListOf<FilePatchChange>()
        val diff = BoundedDiffBuilder(maxDiffPreviewChars)
        var plannedBytes = 0L
        fun chargePlannedBytes(bytes: Int, displayPath: String) {
            plannedBytes += bytes.toLong()
            if (plannedBytes > maxTotalPatchBytes) {
                throw PatchException(
                    code = PatchErrorCodes.PATCH_TOO_LARGE,
                    message = "Total planned patch bytes exceed maximum ($maxTotalPatchBytes bytes) at '$displayPath'.",
                    path = displayPath,
                )
            }
        }
        val paths = parsed.operations.flatMap { op ->
            listOfNotNull(op.path, (op as? PatchOperation.UpdateFile)?.moveTo).map(pathGuard::parsePath)
        }
        val touched = paths.toSet()
        if (paths.size != touched.size) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_DUPLICATE_TARGET,
                message = "Duplicate or aliasing file paths in patch.",
                hint = "Combine edits to the same file into a single '*** Update File:' operation.",
            )
        }
        verifyNoParentChildConflicts(touched)

        for (op in parsed.operations) {
            when (op) {
                is PatchOperation.AddFile -> planAdd(op, ops, changes, diff, ::chargePlannedBytes)
                is PatchOperation.DeleteFile -> planDelete(op, ops, changes, diff, ::chargePlannedBytes)
                is PatchOperation.UpdateFile -> planUpdate(op, ops, changes, diff, ::chargePlannedBytes)
            }
        }
        val warnings = commitWithRollback(ops)
        val committedMutations = buildCommittedMutations(ops)
        return PatchApplyOutcome(changes, diff.build(), warnings, committedMutations)
    }

    private fun buildCommittedMutations(ops: List<PlannedOp>): List<ManagedFileMutation> = buildList {
        // P1-G: Emit paired source-delete BEFORE destination-write for update+move operations so every move
        // follows causal lifetime ordering (source lifetime closes before destination lifetime opens from it).
        val orderedOps = ArrayList<PlannedOp>(ops.size)
        var idx = 0
        while (idx < ops.size) {
            val cur = ops[idx]
            val next = ops.getOrNull(idx + 1)
            if (cur is PlannedOp.WriteNew && cur.movedFrom != null &&
                next is PlannedOp.DeleteExisting && next.target == cur.movedFrom
            ) {
                orderedOps += next
                orderedOps += cur
                idx += 2
            } else {
                orderedOps += cur
                idx += 1
            }
        }
        for (op in orderedOps) {
            when (op) {
                is PlannedOp.WriteNew -> {
                    val perms = op.perms?.let(PosixFilePermissions::toString)
                        ?: runCatching { pathGuard.permissions(op.target)?.let(PosixFilePermissions::toString) }.getOrNull()
                    add(
                        ManagedFileMutation(
                            path = pathGuard.relativeDisplay(op.target),
                            beforeExisted = false,
                            beforeSha256 = null,
                            beforePermissions = null,
                            beforeBytes = null,
                            afterExisted = true,
                            afterSha256 = sha256Hex(op.bytes),
                            afterPermissions = perms,
                            movedFromPath = op.movedFrom?.let(pathGuard::relativeDisplay),
                        ),
                    )
                }
                is PlannedOp.ReplaceExisting -> {
                    val afterPerms = op.perms?.let(PosixFilePermissions::toString)
                        ?: runCatching { pathGuard.permissions(op.target)?.let(PosixFilePermissions::toString) }.getOrNull()
                    add(
                        ManagedFileMutation(
                            path = pathGuard.relativeDisplay(op.target),
                            beforeExisted = true,
                            beforeSha256 = op.original.sha256,
                            beforePermissions = op.originalPerms?.let(PosixFilePermissions::toString),
                            beforeBytes = op.originalBytes,
                            afterExisted = true,
                            afterSha256 = sha256Hex(op.bytes),
                            afterPermissions = afterPerms,
                        ),
                    )
                }
                is PlannedOp.MoveOnly -> {
                    val origPerms = op.originalPerms?.let(PosixFilePermissions::toString)
                    add(
                        ManagedFileMutation(
                            path = pathGuard.relativeDisplay(op.source),
                            beforeExisted = true,
                            beforeSha256 = op.original.sha256,
                            beforePermissions = origPerms,
                            beforeBytes = op.originalBytes,
                            afterExisted = false,
                            afterSha256 = null,
                            afterPermissions = null,
                        ),
                    )
                    val dstPerms = runCatching { pathGuard.permissions(op.target)?.let(PosixFilePermissions::toString) }.getOrNull()
                        ?: origPerms
                    add(
                        ManagedFileMutation(
                            path = pathGuard.relativeDisplay(op.target),
                            beforeExisted = false,
                            beforeSha256 = null,
                            beforePermissions = null,
                            beforeBytes = null,
                            afterExisted = true,
                            afterSha256 = op.original.sha256,
                            afterPermissions = dstPerms,
                            movedFromPath = pathGuard.relativeDisplay(op.source),
                        ),
                    )
                }
                is PlannedOp.DeleteExisting -> {
                    add(
                        ManagedFileMutation(
                            path = pathGuard.relativeDisplay(op.target),
                            beforeExisted = true,
                            beforeSha256 = op.original.sha256,
                            beforePermissions = op.originalPerms?.let(PosixFilePermissions::toString),
                            beforeBytes = op.originalBytes,
                            afterExisted = false,
                            afterSha256 = null,
                            afterPermissions = null,
                        ),
                    )
                }
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun planAdd(
        op: PatchOperation.AddFile,
        ops: MutableList<PlannedOp>,
        changes: MutableList<FilePatchChange>,
        diff: BoundedDiffBuilder,
        chargePlannedBytes: (Int, String) -> Unit,
    ) {
        val target = pathGuard.resolveTargetPath(op.path)
        if (pathGuard.stat(target) != null) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TARGET_EXISTS,
                message = "Cannot add file that already exists: ${op.path}",
                path = op.path,
                hint = "Use '*** Update File: ${op.path}' to modify an existing file.",
            )
        }
        val content = if (op.lines.isEmpty()) "" else op.lines.joinToString("\n") + "\n"
        val contentBytes = content.toByteArray(StandardCharsets.UTF_8)
        if (contentBytes.size.toLong() > WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "Added file '${op.path}' exceeds maximum editable file size (${WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES} bytes).",
                path = op.path,
            )
        }
        chargePlannedBytes(contentBytes.size, op.path)
        val display = pathGuard.relativeDisplay(target)
        ops += PlannedOp.WriteNew(target, contentBytes)
        changes += FilePatchChange(display, "added", addedLines = op.lines.size, removedLines = 0)
        diff.appendAddDiff(display, op.lines)
    }

    private fun planDelete(
        op: PatchOperation.DeleteFile,
        ops: MutableList<PlannedOp>,
        changes: MutableList<FilePatchChange>,
        diff: BoundedDiffBuilder,
        chargePlannedBytes: (Int, String) -> Unit,
    ) {
        val target = pathGuard.resolveExistingFile(op.path)
        val (bytes, original) = snapshotBounded(target, op.path)
        chargePlannedBytes(bytes.size, op.path)
        val perms = pathGuard.permissions(target)
        val raw = HunkApplier.decodeUtf8Strict(bytes, op.path)
        val display = pathGuard.relativeDisplay(target)
        val removedCount = diff.countLinesAndAppendDeleteDiff(display, raw)
        ops += PlannedOp.DeleteExisting(target, original, bytes, perms)
        changes += FilePatchChange(display, "deleted", addedLines = 0, removedLines = removedCount)
    }

    private fun planUpdate(
        op: PatchOperation.UpdateFile,
        ops: MutableList<PlannedOp>,
        changes: MutableList<FilePatchChange>,
        diff: BoundedDiffBuilder,
        chargePlannedBytes: (Int, String) -> Unit,
    ) {
        val source = pathGuard.resolveExistingFile(op.path)
        val destination = op.moveTo?.let { pathGuard.resolveTargetPath(it) } ?: source
        if (destination != source && pathGuard.stat(destination) != null) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TARGET_EXISTS,
                message = "Move destination already exists: ${op.moveTo}",
                path = op.moveTo,
            )
        }
        val (bytes, original) = snapshotBounded(source, op.path)
        chargePlannedBytes(bytes.size, op.path)
        val perms = pathGuard.permissions(source)
        val srcDisp = pathGuard.relativeDisplay(source)
        val dstDisp = pathGuard.relativeDisplay(destination)
        if (op.hunks.isEmpty() && destination != source) {
            ops += PlannedOp.MoveOnly(source, destination, original, bytes, perms)
            changes += FilePatchChange(dstDisp, "moved", movedFrom = srcDisp, addedLines = 0, removedLines = 0)
            diff.appendUpdateDiff(srcDisp, dstDisp, emptyList())
            return
        }
        val raw = HunkApplier.decodeUtf8Strict(bytes, op.path)
        val applied = HunkApplier.applyHunks(raw, op.hunks, op.path, maxFileBytes = WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES)
        chargePlannedBytes(applied.bytes.size, op.path)
        if (destination == source) {
            ops += PlannedOp.ReplaceExisting(source, applied.bytes, perms, original, bytes, perms)
        } else {
            ops += PlannedOp.WriteNew(destination, applied.bytes, perms, movedFrom = source)
            ops += PlannedOp.DeleteExisting(source, original, bytes, perms)
        }
        changes += FilePatchChange(dstDisp, if (destination == source) "updated" else "moved", if (destination == source) null else srcDisp, applied.addedLines, applied.removedLines)
        diff.appendUpdateDiff(srcDisp, dstDisp, op.hunks)
    }

    private fun snapshotBounded(target: Path, displayPath: String) = try {
        pathGuard.snapshot(target, maxBytes = WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES)
    } catch (e: cc.noharry.bothy.desktop.tools.fs.WorkspacePathException) {
        if (e.code == cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes.PATH_TOO_LARGE) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "File '$displayPath' exceeds maximum editable file size (${WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES} bytes).",
                path = displayPath,
            )
        }
        throw e
    }

    private fun verifyNoParentChildConflicts(paths: Set<Path>) {
        for (file in paths) {
            var cursor = file.parent
            while (cursor != pathGuard.canonicalRoot) {
                if (cursor in paths) {
                    val disp = pathGuard.relativeDisplay(cursor)
                    throw PatchException(
                        code = PatchErrorCodes.PATCH_PARENT_CHILD_CONFLICT,
                        message = "File used as a directory: $disp",
                        path = disp,
                    )
                }
                cursor = cursor.parent
            }
        }
    }

    private class Journal(val dir: Path) {
        val files = linkedMapOf<Path, FileVersion>()
        val directories = mutableListOf<Pair<Path, Any?>>()
        val undo = mutableListOf<() -> Unit>()
        fun slot(): Path = dir.resolve("bak-" + undo.size)
    }

    private fun commitWithRollback(ops: List<PlannedOp>): List<String> {
        val journal = Journal(pathGuard.canonicalRoot.resolve(".bothy-patch-journal-" + UUID.randomUUID()))
        pathGuard.mkdir(journal.dir, privateDir = true)
        val warnings = mutableListOf<String>()
        var preserve = false
        try {
            ops.forEach { commitOne(it, journal) }
            journal.files.forEach { (path, version) -> pathGuard.verify(path, version) }
        } catch (failure: Throwable) {
            val rollback = rollbackJournal(journal)
            if (rollback != null || failure is PatchRollbackException || failure is WorkspaceRollbackException) {
                preserve = true
                if (rollback != null && failure !== rollback) failure.addSuppressed(rollback)
                throw PatchRollbackException("Rollback conflict. Backups preserved at " + journal.dir, failure)
            }
            throw failure
        } finally {
            if (!preserve) {
                try {
                    beforeCleanup(journal.dir)
                    journal.files.forEach { (path, version) ->
                        pathGuard.verify(path, version)
                        pathGuard.delete(path, expectedKey = version.key)
                    }
                    pathGuard.delete(journal.dir, directory = true)
                } catch (_: Exception) {
                    warnings += "Patch journal cleanup failed: " + journal.dir.fileName
                }
            }
        }
        return warnings
    }

    private fun commitOne(op: PlannedOp, journal: Journal) {
        val target = op.target
        val slot = journal.slot()
        when (op) {
            is PlannedOp.WriteNew -> {
                ensureParent(target.parent, journal)
                val staged = stage(slot, op.bytes, op.perms, journal)
                transfer(slot, target, staged)
                journal.files.remove(slot)
                journal.undo.add {
                    transfer(target, slot, staged, changed = target, rollback = true, sourceIsWorkspace = true)
                    journal.files[slot] = staged
                }
            }
            is PlannedOp.MoveOnly -> {
                ensureParent(target.parent, journal)
                transfer(op.source, target, op.original, sourceIsWorkspace = true)
                journal.undo.add { transfer(target, op.source, op.original, changed = target, rollback = true, sourceIsWorkspace = true) }
            }
            is PlannedOp.ReplaceExisting -> {
                val staged = stage(slot, op.bytes, op.perms, journal)
                transfer(slot, target, staged, op.original)
                journal.files[slot] = op.original
                journal.undo.add {
                    transfer(slot, target, op.original, staged, rollback = true)
                    journal.files[slot] = staged
                }
            }
            is PlannedOp.DeleteExisting -> {
                transfer(target, slot, op.original, changed = target, sourceIsWorkspace = true)
                journal.files[slot] = op.original
                journal.undo.add {
                    transfer(slot, target, op.original, rollback = true)
                    journal.files.remove(slot)
                }
            }
        }
    }

    private fun stage(slot: Path, bytes: ByteArray, perms: Set<PosixFilePermission>?, journal: Journal): FileVersion {
        val staged = FileVersion(pathGuard.create(slot, bytes, perms), bytes)
        journal.files[slot] = staged
        return staged
    }

    /** Validate both sides of the atomic rename, including the actual captured inode, in either direction. */
    private fun transfer(
        source: Path,
        target: Path,
        moving: FileVersion,
        displaced: FileVersion? = null,
        changed: Path = target,
        rollback: Boolean = false,
        sourceIsWorkspace: Boolean = false,
    ) {
        pathGuard.verify(source, moving)
        if (displaced != null) pathGuard.verify(target, displaced)
        // The race hook deliberately runs after the last digest check and before the kernel rename.
        beforeMutation(changed, rollback)
        pathGuard.move(source, target, displaced != null, moving.key, displaced?.key)
        afterRename(changed, rollback)
        try {
            if (displaced != null) pathGuard.verify(source, displaced)
            pathGuard.verify(target, moving)
        } catch (conflict: Throwable) {
            try {
                // Reverse ONLY if `target` still holds our moved inode:
                // - Journal-staged moves require exact key+digest match so post-rename user writes to `target` are never overwritten.
                // - Workspace-origin moves require inode key match so pre-rename same-inode user edits can be returned to `source`.
                val landed = pathGuard.snapshot(target).second
                val canReverseLanded = if (sourceIsWorkspace) landed.key == moving.key else landed == moving
                if (!canReverseLanded) {
                    throw PatchRollbackException(
                        "Patch conflict: target changed after rename; leaving workspace file untouched.",
                        conflict,
                    )
                }
                val captured = if (displaced == null) null else pathGuard.snapshot(source).second
                if (displaced != null && captured?.key != displaced.key) {
                    throw PatchRollbackException(
                        "Patch conflict: displaced backup identity changed; leaving workspace untouched.",
                        conflict,
                    )
                }
                pathGuard.move(target, source, captured != null, landed.key, captured?.key)
                if (captured != null) pathGuard.verify(target, captured)
                pathGuard.verify(source, landed)
            } catch (restore: PatchRollbackException) {
                throw restore
            } catch (restore: Throwable) {
                conflict.addSuppressed(restore)
                throw PatchRollbackException("Patch conflict restoring captured file.", conflict)
            }
            throw conflict
        }
    }

    private fun ensureParent(parent: Path, journal: Journal) {
        var cursor = pathGuard.canonicalRoot
        for (part in cursor.relativize(parent)) {
            if (part.toString().isEmpty()) continue
            cursor = cursor.resolve(part)
            val existing = pathGuard.stat(cursor)
            if (existing == null) {
                pathGuard.mkdir(cursor)
                val createdKey = pathGuard.stat(cursor)?.let { pathGuard.fileIdentity(cursor, it) }
                journal.directories.add(cursor to createdKey)
            } else if (!existing.isDirectory) {
                throw PatchException(
                    code = PatchErrorCodes.PATCH_PARENT_CHILD_CONFLICT,
                    message = "Parent path is not a directory: ${pathGuard.relativeDisplay(cursor)}",
                    path = pathGuard.relativeDisplay(cursor),
                )
            }
        }
    }

    private fun rollbackJournal(journal: Journal): Throwable? {
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) {
            try {
                action()
            } catch (e: Throwable) {
                if (failure == null) failure = e else if (failure !== e) failure.addSuppressed(e)
            }
        }
        journal.undo.asReversed().forEach(::attempt)
        journal.directories.sortedByDescending { it.first.nameCount }.forEach { (path, createdKey) ->
            attempt {
                beforeMutation(path, true)
                pathGuard.delete(path, directory = true, expectedKey = createdKey)
            }
        }
        return failure
    }

}
