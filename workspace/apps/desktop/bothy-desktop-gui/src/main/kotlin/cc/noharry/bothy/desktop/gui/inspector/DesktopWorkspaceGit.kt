package cc.noharry.bothy.desktop.gui.inspector

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val GIT_TIMEOUT_SECONDS = 10L
private const val UNTRACKED_DIFF_MAX_CHARS = 100_000

private data class GitCommandOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/** Reads current branch, ahead/behind counts, and uncommitted file changes for [root]. */
suspend fun readGitSummary(root: Path): GitWorkspaceSummary = withContext(Dispatchers.IO) {
    val normalizedRoot = root.toAbsolutePath().normalize()
    if (!Files.isDirectory(normalizedRoot)) {
        return@withContext GitWorkspaceSummary(isGitRepo = false, branch = "")
    }
    val topLevel = resolveGitTopLevel(normalizedRoot)
        ?: return@withContext GitWorkspaceSummary(isGitRepo = false, branch = "")
    val realRoot = runCatching { normalizedRoot.toRealPath() }.getOrDefault(normalizedRoot)
    if (topLevel != realRoot && isGitIgnoredDirectory(normalizedRoot)) {
        return@withContext GitWorkspaceSummary(isGitRepo = false, branch = "")
    }
    val statusArgs = buildList {
        addAll(listOf("-c", "core.quotepath=false", "status", "--porcelain=v1", "--branch", "--untracked-files=all"))
        if (topLevel != realRoot) addAll(listOf("--", "."))
    }
    val statusOut = runGitCommand(normalizedRoot, statusArgs)
    if (statusOut.exitCode != 0) {
        return@withContext GitWorkspaceSummary(isGitRepo = false, branch = "")
    }
    val parsed = parsePorcelainStatus(statusOut.stdout)
    val scopedChanges = relativizeChangesToRoot(parsed.changes, topLevel, realRoot)
    val branch = parsed.branch.ifBlank { resolveGitBranchFallback(normalizedRoot) }
    parsed.copy(isGitRepo = true, branch = branch, changes = scopedChanges)
}

private fun resolveGitTopLevel(root: Path): Path? {
    val out = runGitCommand(root, listOf("rev-parse", "--show-toplevel"))
    if (out.exitCode != 0 || out.stdout.isBlank()) return null
    val raw = Path.of(out.stdout.trim())
    return runCatching { raw.toRealPath() }.getOrDefault(raw.toAbsolutePath().normalize())
}

private fun isGitIgnoredDirectory(dir: Path): Boolean =
    runGitCommand(dir, listOf("check-ignore", "-q", ".")).exitCode == 0

private fun relativizeChangesToRoot(
    changes: List<GitFileChange>,
    topLevel: Path,
    realRoot: Path,
): List<GitFileChange> {
    if (topLevel == realRoot) return changes
    return changes.mapNotNull { change ->
        val abs = topLevel.resolve(change.path).normalize()
        if (!abs.startsWith(realRoot)) null else change.copy(path = realRoot.relativize(abs).toString().replace('\\', '/'))
    }
}

private fun resolveGitBranchFallback(root: Path): String {
    val abbrev = runGitCommand(root, listOf("rev-parse", "--abbrev-ref", "HEAD"))
    val abbrevText = abbrev.stdout.trim()
    if (abbrev.exitCode == 0 && abbrevText.isNotEmpty() && abbrevText != "HEAD") {
        return abbrevText
    }
    val symbolic = runGitCommand(root, listOf("symbolic-ref", "--short", "HEAD"))
    if (symbolic.exitCode == 0 && symbolic.stdout.isNotBlank()) {
        return symbolic.stdout.trim()
    }
    val shortSha = runGitCommand(root, listOf("rev-parse", "--short", "HEAD"))
    return if (shortSha.exitCode == 0 && shortSha.stdout.isNotBlank()) shortSha.stdout.trim() else "HEAD"
}

/**
 * Reads unified diff lines for [relativePath] against `HEAD`, falling back to showing
 * untracked or newly staged file lines as [DiffLineKind.ADDED].
 */
suspend fun readFileDiff(
    root: Path,
    relativePath: String,
): List<DiffLine> = withContext(Dispatchers.IO) {
    val normalizedRoot = root.toAbsolutePath().normalize()
    val target = resolveWorkspacePath(normalizedRoot, relativePath)
    val cleanRel = normalizedRoot.relativize(target).toString().replace('\\', '/')
    val headDiff = runGitCommand(
        normalizedRoot,
        listOf("-c", "core.quotepath=false", "diff", "--no-color", "HEAD", "--", cleanRel),
    )
    if (headDiff.exitCode == 0 && headDiff.stdout.isNotBlank()) {
        return@withContext parseUnifiedDiff(headDiff.stdout)
    }
    if (headDiff.exitCode != 0) {
        val indexDiff = runGitCommand(
            normalizedRoot,
            listOf("-c", "core.quotepath=false", "diff", "--no-color", "--cached", "--", cleanRel),
        )
        if (indexDiff.exitCode == 0 && indexDiff.stdout.isNotBlank()) {
            return@withContext parseUnifiedDiff(indexDiff.stdout)
        }
    }
    buildUntrackedDiffLines(normalizedRoot, cleanRel)
}

private suspend fun buildUntrackedDiffLines(root: Path, cleanRel: String): List<DiffLine> {
    val target = resolveWorkspacePath(root, cleanRel)
    if (!Files.exists(target) || Files.isDirectory(target)) return emptyList()
    val preview = readFilePreview(root, cleanRel, maxChars = UNTRACKED_DIFF_MAX_CHARS)
    if (preview.error != null) return emptyList()
    if (preview.isBinary) {
        return listOf(DiffLine(DiffLineKind.HEADER, "Binary file $cleanRel (${preview.sizeBytes} bytes)"))
    }
    return buildList {
        add(DiffLine(DiffLineKind.HEADER, "--- /dev/null"))
        add(DiffLine(DiffLineKind.HEADER, "+++ b/$cleanRel"))
        add(DiffLine(DiffLineKind.HUNK, "@@ -0,0 +1,${preview.lines.size} @@"))
        preview.lines.forEach { line -> add(DiffLine(DiffLineKind.ADDED, "+$line")) }
        if (preview.truncated) {
            add(DiffLine(DiffLineKind.HEADER, "... preview truncated (${preview.sizeBytes} bytes total)"))
        }
    }
}

/** Parses unified diff text into classified [DiffLine] entries. */
fun parseUnifiedDiff(diffText: String): List<DiffLine> {
    if (diffText.isEmpty()) return emptyList()
    return diffText
        .split('\n')
        .map { it.removeSuffix("\r") }
        .dropLastWhile { it.isEmpty() }
        .map { line -> DiffLine(kind = classifyDiffLine(line), text = line) }
}

private fun classifyDiffLine(line: String): DiffLineKind = when {
    line.startsWith("@@") -> DiffLineKind.HUNK
    isDiffHeaderLine(line) -> DiffLineKind.HEADER
    line.startsWith("+") -> DiffLineKind.ADDED
    line.startsWith("-") -> DiffLineKind.REMOVED
    else -> DiffLineKind.CONTEXT
}

private fun isDiffHeaderLine(line: String): Boolean =
    line.startsWith("diff --git ") ||
        line.startsWith("index ") ||
        line.startsWith("--- ") ||
        line.startsWith("+++ ") ||
        line.startsWith("new file ") ||
        line.startsWith("deleted file ") ||
        line.startsWith("old mode ") ||
        line.startsWith("new mode ") ||
        line.startsWith("rename from ") ||
        line.startsWith("rename to ") ||
        line.startsWith("similarity index ") ||
        line.startsWith("Binary files ") ||
        line.startsWith("\\ No newline")

/** Parses `git status --porcelain=v1 --branch` output into a [GitWorkspaceSummary]. */
internal fun parsePorcelainStatus(output: String): GitWorkspaceSummary {
    var branch = ""
    var ahead = 0
    var behind = 0
    val changes = mutableListOf<GitFileChange>()
    for (rawLine in output.lineSequence()) {
        val line = rawLine.removeSuffix("\r")
        if (line.isEmpty()) continue
        if (line.startsWith("## ")) {
            val header = parseBranchHeader(line.removePrefix("## "))
            branch = header.first
            ahead = header.second
            behind = header.third
            continue
        }
        parsePorcelainChangeLine(line)?.let(changes::add)
    }
    return GitWorkspaceSummary(
        isGitRepo = true,
        branch = branch,
        ahead = ahead,
        behind = behind,
        changes = changes,
    )
}

private val AHEAD_REGEX = Regex("""ahead\s+(\d+)""")
private val BEHIND_REGEX = Regex("""behind\s+(\d+)""")

private fun parseBranchHeader(header: String): Triple<String, Int, Int> {
    val trimmed = header.trim()
    val noCommitsPrefix = "No commits yet on "
    if (trimmed.startsWith(noCommitsPrefix)) {
        return Triple(trimmed.removePrefix(noCommitsPrefix).trim(), 0, 0)
    }
    val initialPrefix = "Initial commit on "
    if (trimmed.startsWith(initialPrefix)) {
        return Triple(trimmed.removePrefix(initialPrefix).trim(), 0, 0)
    }
    if (trimmed.startsWith("HEAD (no branch)")) {
        return Triple("HEAD", 0, 0)
    }
    val bracketIdx = trimmed.indexOf(" [")
    val branchPart = if (bracketIdx >= 0) trimmed.substring(0, bracketIdx) else trimmed
    val branchName = branchPart.substringBefore("...").trim()
    val trackingPart = if (bracketIdx >= 0) trimmed.substring(bracketIdx) else ""
    val ahead = AHEAD_REGEX.find(trackingPart)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    val behind = BEHIND_REGEX.find(trackingPart)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
    return Triple(branchName, ahead, behind)
}

private fun parsePorcelainChangeLine(line: String): GitFileChange? {
    if (line.length < 4 || line[2] != ' ') return null
    val indexStatus = line[0]
    val workTreeStatus = line[1]
    if (indexStatus == '!' && workTreeStatus == '!') return null
    val rawPath = line.substring(3)
    val resolvedPath = unquoteGitPath(rawPath.substringAfter(" -> ", rawPath))
    val untracked = indexStatus == '?' && workTreeStatus == '?'
    val staged = !untracked && indexStatus != ' '
    return GitFileChange(
        path = resolvedPath,
        indexStatus = indexStatus,
        workTreeStatus = workTreeStatus,
        staged = staged,
        untracked = untracked,
    )
}

private fun unquoteGitPath(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
        trimmed.substring(1, trimmed.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
    } else {
        trimmed
    }
}

private fun runGitCommand(root: Path, args: List<String>): GitCommandOutput {
    val command = listOf("git") + args
    val pb = ProcessBuilder(command).directory(root.toFile())
    val env = pb.environment()
    env.keys.filter { it.startsWith("GIT_") }.toList().forEach { env.remove(it) }
    env["LC_ALL"] = "C"
    val process = try {
        pb.start()
    } catch (error: Throwable) {
        return GitCommandOutput(exitCode = -1, stdout = "", stderr = error.message.orEmpty())
    }
    var stdoutText = ""
    var stderrText = ""
    val stdoutThread = Thread {
        stdoutText = runCatching { process.inputStream.readBytes().toString(Charsets.UTF_8) }.getOrDefault("")
    }.apply { isDaemon = true; start() }
    val stderrThread = Thread {
        stderrText = runCatching { process.errorStream.readBytes().toString(Charsets.UTF_8) }.getOrDefault("")
    }.apply { isDaemon = true; start() }
    val finished = process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    if (!finished) {
        process.destroyForcibly()
        stdoutThread.join(500)
        stderrThread.join(500)
        return GitCommandOutput(exitCode = -1, stdout = stdoutText, stderr = "git timed out")
    }
    stdoutThread.join(1000)
    stderrThread.join(1000)
    return GitCommandOutput(exitCode = process.exitValue(), stdout = stdoutText, stderr = stderrText)
}
