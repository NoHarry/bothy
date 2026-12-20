package cc.noharry.bothy.desktop.tools.worktree

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class CheckoutInspection(
    val headSha: String,
    val currentBranch: String?,
    val dirtyPaths: List<String>,
)

internal object GitWorktreeSupport {
    private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun canonicalPath(path: Path): Path {
        val normalized = path.toAbsolutePath().normalize()
        var existing: Path? = normalized
        val tail = ArrayDeque<Path>()
        while (existing != null && !Files.exists(existing)) {
            tail.addFirst(existing.fileName)
            existing = existing.parent
        }
        var resolved = existing?.let { runCatching { it.toRealPath() }.getOrDefault(it) } ?: normalized
        tail.forEach { segment -> resolved = resolved.resolve(segment) }
        return resolved.normalize()
    }

    fun pathsOverlap(a: Path, b: Path): Boolean = a.startsWith(b) || b.startsWith(a)

    fun validateIdentifier(label: String, value: String) {
        if (!SAFE_ID_REGEX.matches(value) || value.contains("..")) {
            throw WorktreeException(
                code = WorktreeErrorCodes.INVALID_IDENTIFIER,
                message = "Invalid $label: '$value' (must match [A-Za-z0-9][A-Za-z0-9._-]{0,63} without '..')",
            )
        }
    }

    fun buildRepoId(canonicalPrimary: Path): String {
        val base = (canonicalPrimary.fileName?.toString() ?: "repo")
            .replace(Regex("[^A-Za-z0-9_-]"), "-")
            .trim('-')
            .take(24)
            .ifBlank { "repo" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalPrimary.toString().toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(12)
        return "$base-$digest"
    }

    fun findMetadataFiles(
        scanRoot: Path,
        metaFileName: String,
        maxDepth: Int,
        excludedParentDir: String,
    ): List<Path> {
        if (!Files.isDirectory(scanRoot)) return emptyList()
        return Files.walk(scanRoot, maxDepth).use { stream ->
            stream.filter { path ->
                Files.isRegularFile(path) &&
                    path.fileName.toString() == metaFileName &&
                    scanRoot.relativize(path).nameCount == maxDepth &&
                    path.parent?.fileName?.toString() != excludedParentDir
            }.toList()
        }
    }

    fun readMetadata(metaFile: Path): WorktreeMetadata =
        json.decodeFromString(WorktreeMetadata.serializer(), Files.readString(metaFile, StandardCharsets.UTF_8))

    fun writeMetadataAtomically(metaFile: Path, metadata: WorktreeMetadata) {
        Files.createDirectories(metaFile.parent)
        val tmpFile = metaFile.resolveSibling("${metaFile.fileName}.tmp")
        Files.writeString(tmpFile, json.encodeToString(metadata) + "\n", StandardCharsets.UTF_8)
        runCatching { Files.move(tmpFile, metaFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            .onFailure { Files.move(tmpFile, metaFile, StandardCopyOption.REPLACE_EXISTING) }
    }

    fun inspectCheckoutStrict(checkoutDir: Path): CheckoutInspection {
        if (!Files.isDirectory(checkoutDir)) {
            throw WorktreeException(WorktreeErrorCodes.WORKTREE_NOT_FOUND, "Worktree checkout missing: $checkoutDir")
        }
        val expectedRoot = canonicalPath(checkoutDir)
        val topOut = GitWorktreeProcess.runRequired(checkoutDir, "rev-parse", "--show-toplevel").trim()
        if (topOut.isBlank() || canonicalPath(Path.of(topOut)) != expectedRoot) {
            throw WorktreeException(
                WorktreeErrorCodes.GIT_COMMAND_FAILED,
                "Worktree checkout is not a valid git top-level directory: $checkoutDir",
            )
        }
        val headSha = GitWorktreeProcess.runRequired(checkoutDir, "rev-parse", "--verify", "HEAD").trim()
        if (headSha.isBlank()) {
            throw WorktreeException(WorktreeErrorCodes.GIT_COMMAND_FAILED, "Unable to resolve HEAD SHA for $checkoutDir")
        }
        val sym = GitWorktreeProcess.run(checkoutDir, "symbolic-ref", "--quiet", "--short", "HEAD")
        val branch = when (sym.exitCode) {
            0 -> sym.stdout.trim().ifBlank { null }
            1 -> null
            else -> throw WorktreeException(
                WorktreeErrorCodes.GIT_COMMAND_FAILED,
                "git symbolic-ref failed (exit=${sym.exitCode}): ${sym.stderr.trim()}",
            )
        }
        return CheckoutInspection(
            headSha = headSha,
            currentBranch = branch,
            dirtyPaths = listPorcelainPathsStrict(checkoutDir),
        )
    }

    fun isWorktreeLocked(primaryRoot: Path, checkoutDir: Path): Boolean {
        val target = canonicalPath(checkoutDir)
        val stdout = GitWorktreeProcess.runRequired(primaryRoot, "worktree", "list", "--porcelain")
        var currentMatch = false
        for (line in stdout.lineSequence()) {
            if (line.isBlank()) {
                currentMatch = false
            } else if (line.startsWith("worktree ")) {
                currentMatch = canonicalPath(Path.of(line.removePrefix("worktree ").trim())) == target
            } else if (currentMatch && (line == "locked" || line.startsWith("locked "))) {
                return true
            }
        }
        return false
    }

    fun isAncestorStrict(repoDir: Path, ancestorSha: String, descendantRef: String): Boolean {
        val result = GitWorktreeProcess.run(repoDir, "merge-base", "--is-ancestor", ancestorSha, descendantRef)
        return when (result.exitCode) {
            0 -> true
            1 -> false
            else -> {
                val detail = result.stderr.trim().ifBlank { result.stdout.trim() }
                throw WorktreeException(
                    WorktreeErrorCodes.GIT_COMMAND_FAILED,
                    "git merge-base --is-ancestor $ancestorSha $descendantRef failed (exit=${result.exitCode}): $detail",
                )
            }
        }
    }

    fun listPorcelainPathsStrict(repoDir: Path): List<String> =
        parsePorcelainPaths(GitWorktreeProcess.runRequired(repoDir, "status", "--porcelain=v1", "-uall"))

    fun collectChangedFilesStrict(checkoutDir: Path, baseSha: String): List<String> {
        val committed = GitWorktreeProcess.runRequired(checkoutDir, "diff", "--name-only", baseSha)
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
        val working = listPorcelainPathsStrict(checkoutDir).asSequence()
        return (committed + working).distinct().sorted().toList()
    }

    fun buildCombinedDiffStrict(checkoutDir: Path, baseSha: String): String {
        val sb = StringBuilder()
        val trackedDiff = GitWorktreeProcess.runRequired(checkoutDir, "diff", baseSha)
        if (trackedDiff.isNotEmpty()) sb.append(trackedDiff)
        val untracked = GitWorktreeProcess.runRequired(checkoutDir, "ls-files", "--others", "--exclude-standard")
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.sorted().toList()
        untracked.forEach { relPath ->
            val res = GitWorktreeProcess.run(checkoutDir, "diff", "--no-index", "--", "/dev/null", relPath)
            if (res.exitCode != 0 && res.exitCode != 1) {
                throw WorktreeException(WorktreeErrorCodes.GIT_COMMAND_FAILED, "git diff --no-index failed: ${res.stderr.trim()}")
            }
            if (res.stdout.isNotEmpty()) {
                if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                sb.append(res.stdout)
            }
        }
        return sb.toString()
    }

    fun truncateUtf8(text: String, maxBytes: Int): Pair<String, Boolean> {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return text to false
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, StandardCharsets.UTF_8) to true
    }

    private fun parsePorcelainPaths(stdout: String): List<String> =
        stdout.lineSequence()
            .filter { it.length >= 4 }
            .map { line ->
                val raw = line.substring(3).trim()
                val renamed = raw.substringAfter(" -> ", raw)
                renamed.removeSurrounding("\"")
            }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
}
