package cc.noharry.bothy.desktop.tools.process

import cc.noharry.bothy.desktop.tools.fs.QuickFileStat
import cc.noharry.bothy.desktop.tools.fs.WorkspaceMutationDiff
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path

/**
 * Lightweight bounded quick-index scanner used by [DesktopProcessManager] in headless mode
 * (when interactive `WorkspaceCheckpointManager` is disabled) so shell file mutations are
 * still detected and reported via `mutated_files` / `mutatedPaths`.
 */
internal object HeadlessQuickIndex {
    private const val MAX_TRACKED_FILES = 3_000
    private val SKIPPED_DIRS = setOf(".git", "node_modules", ".gradle", "__pycache__", ".venv", "venv")

    fun capture(
        pathGuard: WorkspacePathGuard,
        excludedRoots: Set<Path> = emptySet(),
    ): Pair<Map<String, QuickFileStat>, Boolean> {
        val out = LinkedHashMap<String, QuickFileStat>()
        var complete = true
        val stack = ArrayDeque<Pair<Path, String>>()
        stack.addLast(pathGuard.canonicalRoot to "")
        while (stack.isNotEmpty()) {
            val (dir, relDir) = stack.removeLast()
            val listing = pathGuard.listDirectoryChecked(dir)
            if (listing == null) {
                complete = false
                continue
            }
            if (!listing.complete) complete = false
            for (entry in listing.entries) {
                val child = dir.resolve(entry.name)
                if (pathGuard.isProtectedPath(child) || excludedRoots.any { child.startsWith(it) }) continue
                val rel = if (relDir.isEmpty()) entry.name else "$relDir/${entry.name}"
                if (entry.isDirectory) {
                    if (entry.name !in SKIPPED_DIRS) stack.addLast(child to rel)
                } else {
                    if (out.size >= MAX_TRACKED_FILES) return out to false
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
    ): WorkspaceMutationDiff {
        val (after, afterComplete) = capture(pathGuard, excludedRoots)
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
