@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.patch

import cc.noharry.agent.vfs.patch.HunkApplier
import cc.noharry.agent.vfs.patch.TextEditPlanner
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathException
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

data class FileEditOutcome(
    val path: String,
    val action: String,
    val bytes: Int,
    val lines: Int,
    val replacements: Int,
    val addedLines: Int,
    val removedLines: Int,
    val revision: String,
    val diffPreview: String,
    val beforeExisted: Boolean = false,
    val beforeSha256: String? = null,
    val beforePermissions: String? = null,
    val beforeBytes: ByteArray? = null,
    val afterSha256: String = "",
    val afterPermissions: String? = null,
)

/**
 * Guarded Desktop `write_file` and `edit_file` adapter over [WorkspacePathGuard] delegating all
 * UTF-8 validation, bounded matching/replacement, and diff previewing to KMP [TextEditPlanner].
 */
internal class WorkspaceFileEditor(
    private val pathGuard: WorkspacePathGuard,
    private val maxDiffPreviewChars: Int = 6_144,
) {
    fun writeFile(rawPath: String, content: String, expectedRevision: String? = null): FileEditOutcome {
        val target = pathGuard.resolveTargetPath(rawPath)
        val display = pathGuard.relativeDisplay(target)
        val newBytes = content.toByteArray(StandardCharsets.UTF_8)
        val existingAttrs = pathGuard.stat(target)
        if (existingAttrs != null && !existingAttrs.isRegularFile) {
            throw WorkspacePathException(code = WorkspacePathCodes.PATH_NOT_FILE, message = "Target '$rawPath' exists and is not a regular file.")
        }
        if (newBytes.size.toLong() > WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES ||
            (existingAttrs != null && existingAttrs.size() > WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES)
        ) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "File '$display' exceeds maximum editable file size (${WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES} bytes).",
                path = display,
            )
        }
        val oldText: String?
        val action: String
        val beforeExisted: Boolean
        val beforeSha: String?
        val beforePermsStr: String?
        val beforeBytesVal: ByteArray?
        if (existingAttrs == null) {
            if (!expectedRevision.isNullOrBlank()) {
                throw PatchException(
                    code = PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION,
                    message = "File '$display' does not exist, cannot match expected_revision '$expectedRevision'.",
                    path = display,
                )
            }
            ensureParentDirectories(target)
            stagedCreate(target, newBytes)
            oldText = null; action = "created"; beforeExisted = false; beforeSha = null; beforePermsStr = null; beforeBytesVal = null
        } else {
            val (oldBytes, version) = snapshotEditable(target, display)
            verifyExpectedRevision(display, existingAttrs.lastModifiedTime().toMillis(), oldBytes, version.sha256, expectedRevision)
            val perms = pathGuard.permissions(target)
            atomicReplaceVerified(target, newBytes, perms, version.key, version.sha256)
            oldText = HunkApplier.decodeUtf8BestEffort(oldBytes)
            action = "updated"; beforeExisted = true; beforeSha = version.sha256
            beforePermsStr = perms?.let(PosixFilePermissions::toString); beforeBytesVal = oldBytes
        }
        val newLines = TextEditPlanner.countLines(content)
        val oldLines = oldText?.let(TextEditPlanner::countLines) ?: 0
        val diff = runCatching { TextEditPlanner.buildSimpleDiff(display, oldText, content, maxDiffPreviewChars) }.getOrDefault("")
        val updatedMtime = runCatching { pathGuard.stat(target)?.lastModifiedTime()?.toMillis() }.getOrNull()
        val afterSha = sha256Hex(newBytes)
        val afterPerms = beforePermsStr ?: runCatching { pathGuard.permissions(target)?.let(PosixFilePermissions::toString) }.getOrNull()
        return FileEditOutcome(
            path = display, action = action, bytes = newBytes.size, lines = newLines, replacements = 1,
            addedLines = if (oldText == null) newLines else maxOf(0, newLines - oldLines),
            removedLines = if (oldText == null) 0 else maxOf(0, oldLines - newLines),
            revision = formatRevision(updatedMtime, newBytes.size.toLong(), afterSha),
            diffPreview = diff, beforeExisted = beforeExisted, beforeSha256 = beforeSha,
            beforePermissions = beforePermsStr, beforeBytes = beforeBytesVal, afterSha256 = afterSha, afterPermissions = afterPerms,
        )
    }

    fun editFile(
        rawPath: String,
        oldString: String,
        newString: String,
        replaceAll: Boolean = false,
        expectedRevision: String? = null,
    ): FileEditOutcome {
        TextEditPlanner.validateInputs(oldString, newString, rawPath, WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES)
        val target = pathGuard.resolveExistingFile(rawPath)
        val display = pathGuard.relativeDisplay(target)
        val existingAttrs = checkNotNull(pathGuard.stat(target))
        if (existingAttrs.size() > WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "File '$display' exceeds maximum editable file size (${WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES} bytes).",
                path = display,
            )
        }
        val (oldBytes, version) = snapshotEditable(target, display)
        verifyExpectedRevision(display, existingAttrs.lastModifiedTime().toMillis(), oldBytes, version.sha256, expectedRevision)
        val originalText = HunkApplier.decodeUtf8Strict(oldBytes, display, rejectBinaryNul = true)
        val planned = TextEditPlanner.planEdit(
            originalText = originalText, oldString = oldString, newString = newString, path = display,
            replaceAll = replaceAll, maxFileBytes = WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES, maxDiffPreviewChars = maxDiffPreviewChars,
        )
        val perms = pathGuard.permissions(target)
        atomicReplaceVerified(target, planned.updatedBytes, perms, version.key, version.sha256)
        val updatedMtime = runCatching { pathGuard.stat(target)?.lastModifiedTime()?.toMillis() }.getOrNull()
        val afterSha = sha256Hex(planned.updatedBytes)
        val afterPerms = perms?.let(PosixFilePermissions::toString)
            ?: runCatching { pathGuard.permissions(target)?.let(PosixFilePermissions::toString) }.getOrNull()
        return FileEditOutcome(
            path = display, action = "updated", bytes = planned.updatedBytes.size, lines = planned.totalLines,
            replacements = planned.replacements, addedLines = planned.addedLines, removedLines = planned.removedLines,
            revision = formatRevision(updatedMtime, planned.updatedBytes.size.toLong(), afterSha),
            diffPreview = planned.diffPreview, beforeExisted = true, beforeSha256 = version.sha256,
            beforePermissions = perms?.let(PosixFilePermissions::toString), beforeBytes = oldBytes,
            afterSha256 = afterSha, afterPermissions = afterPerms,
        )
    }

    private fun stagedCreate(target: Path, newBytes: ByteArray) {
        val temp = target.resolveSibling(".bothy-swap-${UUID.randomUUID()}")
        val tempKey = pathGuard.create(temp, newBytes, permissions = null)
        try {
            pathGuard.move(source = temp, destination = target, replace = false, expectedKey = tempKey)
        } catch (t: Throwable) {
            runCatching { pathGuard.delete(temp, expectedKey = tempKey) }
            throw t
        }
    }

    private fun atomicReplaceVerified(
        target: Path,
        newBytes: ByteArray,
        perms: Set<PosixFilePermission>?,
        expectedDestKey: Any,
        expectedOriginalSha256: String,
    ) {
        val publishedSha = sha256Hex(newBytes)
        val temp = target.resolveSibling(".bothy-swap-${UUID.randomUUID()}")
        val tempKey = pathGuard.create(temp, newBytes, perms)
        try {
            pathGuard.move(source = temp, destination = target, replace = true, expectedKey = tempKey, destinationKey = expectedDestKey)
        } catch (t: Throwable) {
            runCatching { pathGuard.delete(temp, expectedKey = tempKey) }
            throw t
        }
        val displacedSha = runCatching { sha256Hex(pathGuard.read(temp)) }.getOrNull()
        if (displacedSha != expectedOriginalSha256) {
            val swapBackErr = runCatching {
                pathGuard.move(temp, target, replace = true, expectedKey = expectedDestKey, destinationKey = tempKey)
            }.exceptionOrNull()
            if (swapBackErr != null) {
                throw cc.noharry.bothy.desktop.tools.fs.WorkspaceRollbackException(
                    "File '${pathGuard.relativeDisplay(target)}' was modified concurrently during edit AND rollback failed: ${swapBackErr.message}",
                    swapBackErr,
                )
            }
            val rolledBackTempSha = runCatching { sha256Hex(pathGuard.read(temp)) }.getOrNull()
            if (rolledBackTempSha != publishedSha) {
                val conflictTarget = target.resolveSibling("${target.fileName}.bothy-conflict-${UUID.randomUUID().toString().take(8)}")
                val preserved = runCatching {
                    pathGuard.move(temp, conflictTarget, replace = false, expectedKey = tempKey)
                    pathGuard.relativeDisplay(conflictTarget)
                }.getOrElse { pathGuard.relativeDisplay(temp) }
                throw cc.noharry.bothy.desktop.tools.fs.WorkspaceRollbackException(
                    "File '${pathGuard.relativeDisplay(target)}' received an intervening concurrent edit during rollback; preserved concurrent content at '$preserved'.",
                )
            }
            runCatching { pathGuard.delete(temp, expectedKey = tempKey) }
            throw PatchException(
                code = PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION,
                message = "File '${pathGuard.relativeDisplay(target)}' was modified concurrently during edit; rolled back safely.",
                path = pathGuard.relativeDisplay(target),
                hint = "Re-read the file with read_file and retry the edit.",
            )
        }
        runCatching { pathGuard.delete(temp, expectedKey = expectedDestKey) }
    }

    private fun ensureParentDirectories(target: Path) {
        val missing = mutableListOf<Path>()
        var cur = target.parent
        while (cur != null && cur != pathGuard.canonicalRoot) {
            if (pathGuard.stat(cur) != null) break
            missing.add(cur); cur = cur.parent
        }
        for (dir in missing.asReversed()) if (pathGuard.stat(dir) == null) pathGuard.mkdir(dir)
    }

    private fun verifyExpectedRevision(display: String, mtimeMillis: Long, bytes: ByteArray, sha256: String, expectedRevision: String?) {
        val expected = expectedRevision?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val fullRev = formatRevision(mtimeMillis, bytes.size.toLong(), sha256)
        if (!cc.noharry.bothy.desktop.tools.fs.WorkspaceRevisionCodec.matches(expected, mtimeMillis, bytes.size.toLong(), sha256)) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION,
                message = "File '$display' changed since expected_revision '$expected' (current '$fullRev').",
                path = display,
                hint = "Re-read '$display' with read_file and retry with updated content.",
            )
        }
    }

    private fun snapshotEditable(target: Path, display: String) = try {
        pathGuard.snapshot(target, maxBytes = WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES)
    } catch (e: WorkspacePathException) {
        if (e.code == WorkspacePathCodes.PATH_TOO_LARGE) {
            throw PatchException(
                code = PatchErrorCodes.PATCH_TOO_LARGE,
                message = "File '$display' exceeds maximum editable file size (${WorkspacePathGuard.MAX_EDITABLE_FILE_BYTES} bytes).",
                path = display,
            )
        }
        throw e
    }

    private fun sha256Hex(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun formatRevision(mtimeMillis: Long?, sizeBytes: Long, sha256: String): String =
        cc.noharry.bothy.desktop.tools.fs.WorkspaceRevisionCodec.format(mtimeMillis, sizeBytes, sha256)

    companion object {
        const val EDIT_TARGET_NOT_FOUND = PatchErrorCodes.EDIT_TARGET_NOT_FOUND
        const val EDIT_AMBIGUOUS_MATCH = PatchErrorCodes.EDIT_AMBIGUOUS_MATCH
    }
}
