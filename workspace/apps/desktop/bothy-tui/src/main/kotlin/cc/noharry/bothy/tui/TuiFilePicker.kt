package cc.noharry.bothy.tui

import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet

/** Active `@<query>` mention span under the composer cursor. */
internal data class AtMentionToken(
    val startIndex: Int,
    val endIndex: Int,
    val query: String,
)

/**
 * Fast cached workspace file scanner and subsequence fuzzy matcher powering Bothy's `@file`
 * autocomplete popup above the full-screen composer.
 */
internal class TuiFilePicker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class CacheSnapshot(
        val workspaceDir: String,
        val loadedAtMs: Long,
        val files: List<String>,
    )

    @Volatile
    private var cache: CacheSnapshot? = null

    fun invalidate() {
        cache = null
    }

    fun setFilesForTest(workspaceDir: String, files: List<String>) {
        cache = CacheSnapshot(workspaceDir, clockMs(), sortDefaultOrder(files))
    }

    fun refresh(workspaceDir: String): List<String> {
        if (workspaceDir.isBlank()) return emptyList()
        val root = runCatching { Path.of(workspaceDir) }.getOrNull() ?: return emptyList()
        val scanned = scanWorkspaceFiles(root)
        cache = CacheSnapshot(workspaceDir, clockMs(), scanned)
        return scanned
    }

    fun files(workspaceDir: String): List<String> {
        if (workspaceDir.isBlank()) return emptyList()
        val cur = cache
        val now = clockMs()
        if (cur != null && cur.workspaceDir == workspaceDir && now - cur.loadedAtMs < CACHE_TTL_MS) {
            return cur.files
        }
        return refresh(workspaceDir)
    }

    fun match(workspaceDir: String, query: String, limit: Int = 50): List<String> {
        val all = files(workspaceDir)
        if (all.isEmpty()) return emptyList()
        val needle = query.trim()
        if (needle.isEmpty()) return all.take(limit)
        return all.mapNotNull { path ->
            fuzzyScore(path, needle)?.let { score -> path to score }
        }.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.length }.thenBy { it.first.lowercase() })
            .take(limit)
            .map { it.first }
    }

    companion object {
        private const val CACHE_TTL_MS = 10_000L
        const val MAX_FILES = 5_000
        const val MAX_DEPTH = 12
        val IGNORED_DIRS = setOf(
            ".git", "build", ".gradle", "node_modules", "target",
            ".idea", ".venv", "__pycache__", ".kotlin", ".cxx", "out", "dist",
        )

        fun findAtMentionToken(inputText: String, cursorIndex: Int): AtMentionToken? {
            val safeCursor = cursorIndex.coerceIn(0, inputText.length)
            var i = safeCursor
            while (i > 0 && !inputText[i - 1].isWhitespace()) i--
            if (i >= safeCursor || inputText[i] != '@') return null
            if (i > 0 && !inputText[i - 1].isWhitespace()) return null
            return AtMentionToken(
                startIndex = i,
                endIndex = safeCursor,
                query = inputText.substring(i + 1, safeCursor),
            )
        }

        fun fuzzyScore(path: String, query: String): Int? {
            val q = query.trim()
            if (q.isEmpty()) return 0
            val fullScore = scoreSubsequence(path, q, basenameBoost = false) ?: return null
            val slash = path.lastIndexOf('/')
            if (slash < 0) return fullScore + 40
            val base = path.substring(slash + 1)
            val baseScore = scoreSubsequence(base, q, basenameBoost = true)
            return if (baseScore != null) maxOf(fullScore, baseScore + 60) else fullScore
        }

        fun scanWorkspaceFiles(root: Path, maxFiles: Int = MAX_FILES, maxDepth: Int = MAX_DEPTH): List<String> {
            if (!Files.isDirectory(root)) return emptyList()
            val collected = ArrayList<String>(256)
            val visitor = object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != root && dir.fileName?.toString() in IGNORED_DIRS) return FileVisitResult.SKIP_SUBTREE
                    return if (collected.size >= maxFiles) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) {
                        val rel = runCatching { root.relativize(file).toString().replace('\\', '/') }.getOrNull()
                        if (!rel.isNullOrBlank()) collected += rel
                    }
                    return if (collected.size >= maxFiles) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            }
            runCatching { Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption::class.java), maxDepth, visitor) }
            return sortDefaultOrder(collected)
        }

        private fun sortDefaultOrder(paths: List<String>): List<String> =
            paths.sortedWith(compareBy<String> { it.count { ch -> ch == '/' } }.thenBy { it.lowercase() })

        private fun scoreSubsequence(candidate: String, query: String, basenameBoost: Boolean): Int? {
            var score = 0
            var qi = 0
            var prevMatch = -2
            for (ci in candidate.indices) {
                if (qi >= query.length) break
                val ch = candidate[ci]
                if (!ch.equals(query[qi], ignoreCase = true)) continue
                score += 10
                if (ci == prevMatch + 1) score += 15
                if (ci == 0 || isWordBoundary(candidate[ci - 1], ch)) score += 12
                if (ch == query[qi]) score += 2
                prevMatch = ci
                qi++
            }
            if (qi < query.length) return null
            if (candidate.equals(query, ignoreCase = true)) score += 80
            else if (candidate.startsWith(query, ignoreCase = true)) score += 35
            if (basenameBoost) score += 15
            return score - candidate.length / 4
        }

        private fun isWordBoundary(prev: Char, curr: Char): Boolean =
            prev == '/' || prev == '_' || prev == '-' || prev == '.' || prev == ' ' || (prev.isLowerCase() && curr.isUpperCase())
    }
}
