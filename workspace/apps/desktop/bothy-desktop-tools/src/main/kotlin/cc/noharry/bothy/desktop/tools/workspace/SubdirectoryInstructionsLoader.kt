package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One lazily-discovered nested directory instruction file attached to a tool result. */
data class SubdirectoryInstruction(
    val path: String,
    val content: String,
)

/**
 * Stage-2 on-demand subdirectory instruction loader (`AGENTS.md`, `AGENT.md`, `CLAUDE.md`)
 * walking intermediate directories below [WorkspacePathGuard.canonicalRoot] for accessed file paths.
 *
 * Deduplicates injected files per `sessionId` using canonical real paths and `Files.isSameFile`,
 * enforces 4 KiB per-file and 8 KiB per-call UTF-8 caps, and never mutates the system prompt prefix.
 */
class SubdirectoryInstructionsLoader(
    private val pathGuard: WorkspacePathGuard,
) {
    private val seenBySession = ConcurrentHashMap<String, MutableSet<Path>>()

    fun collectForPath(sessionId: String, rawOrRelativePath: String): List<SubdirectoryInstruction> =
        collectForPaths(sessionId, listOf(rawOrRelativePath))

    fun collectForPaths(sessionId: String, rawOrRelativePaths: Collection<String>): List<SubdirectoryInstruction> {
        if (sessionId.isBlank() || rawOrRelativePaths.isEmpty()) return emptyList()
        val dirs = collectIntermediateDirs(rawOrRelativePaths)
        if (dirs.isEmpty()) return emptyList()
        val seen = seenBySession.computeIfAbsent(sessionId) { ConcurrentHashMap.newKeySet() }
        return collectUnseenFromDirs(dirs, seen)
    }

    fun clearSession(sessionId: String) {
        if (sessionId.isBlank()) return
        seenBySession.remove(sessionId)
        val prefix = "$sessionId:"
        seenBySession.keys.removeIf { it.startsWith(prefix) }
    }

    fun clearAll() {
        seenBySession.clear()
    }

    private fun collectIntermediateDirs(rawPaths: Collection<String>): List<Path> {
        val ordered = LinkedHashSet<Path>()
        val root = pathGuard.canonicalRoot
        for (raw in rawPaths) {
            val resolved = runCatching { pathGuard.parsePath(raw) }.getOrNull() ?: continue
            val parent = resolved.parent ?: continue
            if (parent == root || !parent.startsWith(root)) continue
            var cursor = root
            for (segment in root.relativize(parent)) {
                val seg = segment.toString()
                if (seg.isEmpty()) continue
                cursor = cursor.resolve(seg)
                ordered.add(cursor)
            }
        }
        return ordered.toList()
    }

    private fun collectUnseenFromDirs(dirs: List<Path>, seen: MutableSet<Path>): List<SubdirectoryInstruction> {
        val out = mutableListOf<SubdirectoryInstruction>()
        var remainingBytes = MAX_CALL_BYTES
        for (dir in dirs) {
            if (remainingBytes <= 0) break
            val realDir = verifiedContainedDir(dir) ?: continue
            for (name in INSTRUCTION_FILENAMES) {
                if (remainingBytes <= 0) break
                val item = readUnseenInstruction(dir.resolve(name), realDir, seen, remainingBytes) ?: continue
                out += item
                remainingBytes -= item.content.utf8Bytes()
            }
        }
        return out
    }

    private fun verifiedContainedDir(dir: Path): Path? {
        if (!Files.isDirectory(dir)) return null
        val realDir = runCatching { dir.toRealPath().normalize() }.getOrNull() ?: return null
        if (!realDir.startsWith(pathGuard.canonicalRoot) || pathGuard.isProtectedPath(realDir)) return null
        return realDir
    }

    private fun readUnseenInstruction(
        candidate: Path,
        realDir: Path,
        seen: MutableSet<Path>,
        remainingBytes: Int,
    ): SubdirectoryInstruction? {
        if (!Files.isRegularFile(candidate)) return null
        val realFile = runCatching { candidate.toRealPath().normalize() }.getOrNull() ?: return null
        if (!Files.isRegularFile(realFile)) return null
        if (!realFile.startsWith(pathGuard.canonicalRoot) || !realFile.startsWith(realDir.root)) return null
        if (pathGuard.isProtectedPath(realFile) || isAlreadySeen(realFile, seen)) return null
        val raw = readBoundedUtf8Text(realFile) ?: return null
        val budget = minOf(MAX_FILE_BYTES, remainingBytes)
        val clipped = truncateUtf8(raw, budget, TRUNCATION_SUFFIX)
        if (clipped.isEmpty()) return null
        if (!seen.add(realFile)) return null
        return SubdirectoryInstruction(path = pathGuard.relativeDisplay(candidate), content = clipped)
    }

    private fun isAlreadySeen(realFile: Path, seen: Set<Path>): Boolean =
        realFile in seen || seen.any { prev -> runCatching { Files.isSameFile(realFile, prev) }.getOrDefault(false) }

    private fun readBoundedUtf8Text(realFile: Path): String? = runCatching {
        val size = Files.size(realFile)
        if (size <= 0L) return@runCatching null
        val bytes = Files.newInputStream(realFile).use { input ->
            val maxRead = minOf(size, MAX_READ_BYTES.toLong()).toInt()
            val buf = ByteArray(maxRead)
            var offset = 0
            while (offset < maxRead) {
                val n = input.read(buf, offset, maxRead - offset)
                if (n <= 0) break
                offset += n
            }
            if (offset == buf.size) buf else buf.copyOf(offset)
        }
        String(bytes, StandardCharsets.UTF_8).removePrefix("\uFEFF").trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun String.utf8Bytes(): Int = toByteArray(StandardCharsets.UTF_8).size

    private fun truncateUtf8(text: String, maxBytes: Int, suffix: String): String {
        if (maxBytes <= 0) return ""
        if (text.utf8Bytes() <= maxBytes) return text
        val suffixBytes = suffix.utf8Bytes()
        if (maxBytes <= suffixBytes) return ""
        val budget = maxBytes - suffixBytes
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val len = Character.charCount(cp)
            val b = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (used + b > budget) break
            out.append(text, i, i + len)
            used += b
            i += len
        }
        return out.toString().trimEnd() + suffix
    }

    companion object {
        const val RESULT_FIELD: String = "directory_instructions"
        const val MAX_FILE_BYTES: Int = 4 * 1024
        const val MAX_CALL_BYTES: Int = 8 * 1024
        private const val MAX_READ_BYTES: Int = 64 * 1024
        private const val TRUNCATION_SUFFIX: String = "\n[... truncated]"
        val INSTRUCTION_FILENAMES: List<String> = listOf("AGENTS.md", "AGENT.md", "CLAUDE.md")

        fun encodeJsonArray(items: List<SubdirectoryInstruction>): JsonArray = buildJsonArray {
            items.forEach { item ->
                add(
                    buildJsonObject {
                        put("path", item.path)
                        put("content", item.content)
                    },
                )
            }
        }
    }
}
