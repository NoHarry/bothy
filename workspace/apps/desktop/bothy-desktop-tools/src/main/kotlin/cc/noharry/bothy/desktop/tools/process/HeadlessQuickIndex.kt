package cc.noharry.bothy.desktop.tools.process

import cc.noharry.bothy.desktop.tools.fs.QuickFileStat
import cc.noharry.bothy.desktop.tools.fs.WorkspaceMutationDiff
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lightweight bounded quick-index scanner used by [DesktopProcessManager] in headless mode
 * (when interactive `WorkspaceCheckpointManager` is disabled) so shell file mutations are
 * still detected and reported via `mutated_files` / `mutatedPaths`.
 */
internal object HeadlessQuickIndex {
    internal const val MAX_TRACKED_FILES = 12_000
    internal const val DEFAULT_MAX_SCAN_DURATION_MILLIS = 300L
    internal const val DEGRADED_COOLDOWN_MILLIS = 60_000L
    private val degradedUntilNanos = ConcurrentHashMap<Path, Long>()
    private val SKIPPED_DIRS = setOf(
        ".git", ".hg", ".svn", "node_modules", ".gradle", "__pycache__", ".venv", "venv",
        ".pytest_cache", ".mypy_cache", ".ruff_cache", ".hypothesis", ".tox", ".nox",
        "htmlcov", ".cache", ".kotlin", ".turbo", ".next", ".parcel-cache",
        ".vite", ".eslintcache", ".nyc_output",
        "build", "target", "dist", "out", ".idea", ".vscode", ".cxx", ".dart_tool",
        ".build", "deriveddata", "pods", ".terraform", "bazel-out", "bazel-bin",
        "cmake-build-debug", "cmake-build-release",
    )
    private val EPHEMERAL_FILE_NAMES = setOf(".coverage", ".ds_store", "coverage.xml")
    private val EPHEMERAL_SUFFIXES = listOf(".pyc", ".pyo", ".class")

    internal fun clearCooldownForTests() {
        degradedUntilNanos.clear()
    }

    fun isEphemeralPath(rawPath: String): Boolean {
        val normalized = rawPath.trim().replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return true
        val lower = normalized.lowercase().removePrefix("./")
        if (lower == "scratch" || lower.startsWith("scratch/") || lower.startsWith(".bothy/scratch/")) return true
        val segments = lower.split('/').filter { it.isNotEmpty() }
        if (segments.any { it in SKIPPED_DIRS }) return true
        if (lower.startsWith("node_modules/.cache/") || "/node_modules/.cache/" in lower) return true
        if (lower.startsWith(".next/cache/") || "/.next/cache/" in lower) return true
        if (lower.startsWith("target/debug/incremental/") || "/target/debug/incremental/" in lower) return true
        val fileName = segments.lastOrNull().orEmpty()
        if (fileName in EPHEMERAL_FILE_NAMES || fileName.startsWith(".coverage.")) return true
        return EPHEMERAL_SUFFIXES.any { fileName.endsWith(it) }
    }

    /** Detects an unquoted top-level shell pipeline (`|`, not `||`) outside `$(...)` and backticks. */
    fun hasTopLevelPipe(command: String): Boolean {
        var single = false
        var double = false
        var backtick = false
        var subDepth = 0
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                single -> if (c == '\'') single = false
                double -> {
                    if (c == '\\' && i + 1 < command.length) { i += 2; continue }
                    if (c == '"') double = false
                }
                backtick -> {
                    if (c == '\\' && i + 1 < command.length) { i += 2; continue }
                    if (c == '`') backtick = false
                }
                c == '\\' && i + 1 < command.length -> { i += 2; continue }
                c == '\'' -> single = true
                c == '"' -> double = true
                c == '`' -> backtick = true
                c == '$' && i + 1 < command.length && command[i + 1] == '(' -> { subDepth += 1; i += 2; continue }
                c == '(' && subDepth > 0 -> subDepth += 1
                c == ')' && subDepth > 0 -> subDepth -= 1
                c == '#' && subDepth == 0 && (i == 0 || command[i - 1].isWhitespace()) -> break
                c == '|' && subDepth == 0 -> {
                    if (i + 1 < command.length && command[i + 1] == '|') {
                        i += 2; continue
                    }
                    return true
                }
            }
            i += 1
        }
        return false
    }

    fun captureWithCooldown(
        pathGuard: WorkspacePathGuard,
        excludedRoots: Set<Path> = emptySet(),
        maxDurationMillis: Long = DEFAULT_MAX_SCAN_DURATION_MILLIS,
        maxTrackedFiles: Int = MAX_TRACKED_FILES,
        cooldownMillis: Long = DEGRADED_COOLDOWN_MILLIS,
        clockNanos: () -> Long = System::nanoTime,
    ): Pair<Map<String, QuickFileStat>, Boolean>? {
        val now = clockNanos()
        val until = degradedUntilNanos[pathGuard.canonicalRoot]
        if (until != null && now - until < 0L) return null
        val captured = capture(pathGuard, excludedRoots, maxDurationMillis, maxTrackedFiles, clockNanos)
        if (!captured.second) {
            if (cooldownMillis > 0L) {
                degradedUntilNanos[pathGuard.canonicalRoot] = clockNanos() + TimeUnit.MILLISECONDS.toNanos(cooldownMillis)
            }
            return null
        }
        if (until != null) degradedUntilNanos.remove(pathGuard.canonicalRoot, until)
        return captured
    }

    fun capture(
        pathGuard: WorkspacePathGuard,
        excludedRoots: Set<Path> = emptySet(),
        maxDurationMillis: Long = DEFAULT_MAX_SCAN_DURATION_MILLIS,
        maxTrackedFiles: Int = MAX_TRACKED_FILES,
        clockNanos: () -> Long = System::nanoTime,
    ): Pair<Map<String, QuickFileStat>, Boolean> {
        val out = LinkedHashMap<String, QuickFileStat>()
        var complete = true
        val startNanos = clockNanos()
        val budgetNanos = if (maxDurationMillis > 0L) TimeUnit.MILLISECONDS.toNanos(maxDurationMillis) else Long.MAX_VALUE
        var seen = 0
        val stack = ArrayDeque<Pair<Path, String>>()
        stack.addLast(pathGuard.canonicalRoot to "")
        while (stack.isNotEmpty()) {
            if (budgetNanos != Long.MAX_VALUE && clockNanos() - startNanos >= budgetNanos) return out to false
            val (dir, relDir) = stack.removeLast()
            val listing = pathGuard.listDirectoryChecked(dir)
            if (listing == null) {
                complete = false
                continue
            }
            if (!listing.complete) complete = false
            for (entry in listing.entries) {
                if (budgetNanos != Long.MAX_VALUE && (++seen and 63) == 0 && clockNanos() - startNanos >= budgetNanos) {
                    return out to false
                }
                if (entry.isDirectory && entry.name.lowercase(Locale.ROOT) in SKIPPED_DIRS) continue
                val child = dir.resolve(entry.name)
                if (pathGuard.isProtectedPath(child) || excludedRoots.any { child.startsWith(it) }) continue
                val rel = if (relDir.isEmpty()) entry.name else "$relDir/${entry.name}"
                if (entry.isDirectory) {
                    stack.addLast(child to rel)
                } else {
                    if (isEphemeralPath(rel)) continue
                    if (out.size >= maxTrackedFiles) return out to false
                    out[rel] = QuickFileStat(entry.sizeBytes ?: 0L, entry.modifiedAtMillis ?: 0L, null)
                }
            }
        }
        return out to complete
    }

    fun diff(
        before: Map<String, QuickFileStat>,
        beforeComplete: Boolean,
        pathGuard: WorkspacePathGuard,
        excludedRoots: Set<Path> = emptySet(),
        maxDurationMillis: Long = DEFAULT_MAX_SCAN_DURATION_MILLIS,
        maxTrackedFiles: Int = MAX_TRACKED_FILES,
        cooldownMillis: Long = DEGRADED_COOLDOWN_MILLIS,
        clockNanos: () -> Long = System::nanoTime,
    ): WorkspaceMutationDiff {
        val (after, afterComplete) = capture(pathGuard, excludedRoots, maxDurationMillis, maxTrackedFiles, clockNanos)
        if (!afterComplete && cooldownMillis > 0L) {
            degradedUntilNanos[pathGuard.canonicalRoot] = clockNanos() + TimeUnit.MILLISECONDS.toNanos(cooldownMillis)
        }
        val added = mutableListOf<String>()
        val modified = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        for ((p, stat) in after) {
            val prev = before[p]
            if (prev == null) {
                if (beforeComplete) added += p
            } else if (prev.size != stat.size || prev.mtimeMillis != stat.mtimeMillis) {
                modified += p
            }
        }
        if (afterComplete) before.keys.filter { it !in after }.forEach { deleted += it }
        val mutated = added.isNotEmpty() || modified.isNotEmpty() || deleted.isNotEmpty()
        return WorkspaceMutationDiff(mutated, added.sorted(), modified.sorted(), deleted.sorted(), beforeComplete && afterComplete)
    }
}
