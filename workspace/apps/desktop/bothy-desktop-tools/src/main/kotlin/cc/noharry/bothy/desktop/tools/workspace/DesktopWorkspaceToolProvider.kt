@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.kit.coding.ToolSchemaCheckResult
import cc.noharry.agent.kit.coding.ToolSchemaHints
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.vfs.VfsListResult
import cc.noharry.agent.vfs.VfsMemorySource
import cc.noharry.agent.vfs.VfsMount
import cc.noharry.agent.vfs.VfsMountMode
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsReadResult
import cc.noharry.agent.vfs.VfsSearchOptions
import cc.noharry.agent.vfs.VfsSearchResult
import cc.noharry.bothy.desktop.tools.fs.DesktopProjectVfsSource
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.FileSystems
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * First-party read-only workspace inspection [ToolProvider] (`list_dir`, `glob`, `read_file`, `grep`)
 * backed by [DesktopProjectVfsSource], [VirtualWorkspaceAdapter], and [ToolSchemaHints].
 */
class DesktopWorkspaceToolProvider(
    pathGuard: WorkspacePathGuard,
    agentsFallbackMd: String,
    override val providerId: String = PROVIDER_ID,
    override val displayName: String = "Desktop Workspace",
    private val subdirectoryInstructions: SubdirectoryInstructionsLoader? = null,
) : ToolProvider {
    private val vfs = DesktopProjectVfsSource.createFileSystem(pathGuard).withOverlay(
        mounts = listOf(VfsMount("desktop-agents", "bothy://agents", VfsPath("/AGENTS.md"), VfsMountMode.READ_ONLY, 20)),
        sources = mapOf("bothy://agents" to VfsMemorySource(mapOf("/AGENTS.md" to agentsFallbackMd))),
    )
    private val workspace = VirtualWorkspaceAdapter(vfs, DesktopWorkspacePathResolver(pathGuard))

    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(4)
    override suspend fun listTools(): List<ToolDescriptor> = DESCRIPTORS

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val desc = DESCRIPTORS.firstOrNull { it.name == toolName } ?: return rejected("UNKNOWN_TOOL", "Unknown workspace tool '$toolName'.")
        val checked = ToolSchemaHints.validateAndCoerce(desc.inputSchemaJson, argumentsJson.ifBlank { "{}" })
        if (checked is ToolSchemaCheckResult.Invalid) return rejected(checked.code, checked.summary)
        val args = Json.parseToJsonElement((checked as ToolSchemaCheckResult.Valid).coercedArgumentsJson) as JsonObject
        return when (toolName) {
            TOOL_LIST_DIR -> handleListDir(args)
            TOOL_GLOB -> handleGlob(args)
            TOOL_READ_FILE -> handleReadFile(args, context.sessionId)
            TOOL_GREP -> handleGrep(args)
            else -> rejected("UNKNOWN_TOOL", "Unknown workspace tool '$toolName'.")
        }
    }

    private suspend fun handleListDir(args: JsonObject): ToolCallResult = when (val res = workspace.list(args.str("path"))) {
        is VfsListResult.Entries -> okJson(buildJsonObject {
            put("ok", true)
            put("entries", buildJsonArray {
                res.entries.forEach { e -> add(buildJsonObject { put("name", e.name); put("type", e.type); e.sizeBytes?.let { put("size_bytes", it) } }) }
            })
        })
        VfsListResult.NotFound -> rejected("PATH_NOT_FOUND", "Directory not found.")
        VfsListResult.InvalidPath -> rejected("PATH_INVALID", "Invalid directory path.")
        is VfsListResult.Error -> rejected(res.code, res.message)
    }

    private suspend fun handleReadFile(args: JsonObject, sessionId: String): ToolCallResult {
        val path = args.str("path") ?: return rejected("PATH_EMPTY", "Missing required 'path' parameter.")
        val startLine = (args.int("start_line") ?: 1).coerceAtLeast(1)
        val limit = (args.int("limit") ?: 250).coerceIn(1, 2_000)
        return when (val streamed = streamFileLines(path, startLine, limit)) {
            is StreamedReadOutcome.Error -> streamed.result
            is StreamedReadOutcome.Success -> {
                val extra = subdirectoryInstructions?.collectForPath(sessionId, path).orEmpty()
                okJson(buildJsonObject {
                    put("ok", true); put("path", path); put("start_line", startLine); put("end_line", streamed.endLine)
                    put("total_lines", streamed.totalLines); put("truncated", streamed.truncated)
                    streamed.revision?.let { put("revision", it) }
                    put("content", streamed.content)
                    if (extra.isNotEmpty()) {
                        put(SubdirectoryInstructionsLoader.RESULT_FIELD, SubdirectoryInstructionsLoader.encodeJsonArray(extra))
                    }
                })
            }
        }
    }

    private suspend fun streamFileLines(path: String, startLine: Int, limit: Int): StreamedReadOutcome {
        val collector = LineSliceCollector(startLine, limit)
        var offset = 0L
        var revision: String? = null
        var revisionCaptured = false
        var scanTruncated = false
        while (true) {
            when (val res = workspace.read(path, offset = offset, maxBytes = READ_CHUNK_BYTES)) {
                is VfsReadResult.Found -> {
                    if (!revisionCaptured) {
                        revision = res.revision
                        revisionCaptured = true
                    } else if (revision != res.revision) {
                        revision = null
                    }
                    if (res.text.isNotEmpty()) collector.appendChunk(res.text)
                    offset += res.bytesRead.toLong()
                    if (res.bytesRead <= 0 || offset >= res.totalBytes) break
                    if (offset >= MAX_READ_SCAN_BYTES) { scanTruncated = true; break }
                }
                VfsReadResult.NotFound -> return StreamedReadOutcome.Error(rejected("PATH_NOT_FOUND", "File '$path' not found."))
                VfsReadResult.InvalidPath -> return StreamedReadOutcome.Error(rejected("PATH_INVALID", "Invalid file path '$path'."))
                VfsReadResult.ReadDenied -> return StreamedReadOutcome.Error(rejected("READ_DENIED", "Read denied for '$path'."))
                VfsReadResult.BinaryUnsupported -> return StreamedReadOutcome.Error(rejected("BINARY_FILE", "Binary file cannot be read as UTF-8 text."))
                is VfsReadResult.Error -> return StreamedReadOutcome.Error(rejected(res.code, res.message))
            }
        }
        collector.finishEof()
        return collector.toSuccess(revision, scanTruncated)
    }

    private suspend fun handleGlob(args: JsonObject): ToolCallResult {
        val pattern = args.str("pattern") ?: return rejected("INVALID_ARGUMENT", "Missing required 'pattern'.")
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        val maxResults = (args.int("limit") ?: 200).coerceIn(1, 1_000)
        val found = mutableListOf<String>()
        walkRelative("", found, maxResults) { rel -> matcher.matches(Path.of(rel)) || matcher.matches(Path.of(rel).fileName) }
        return okJson(buildJsonObject { put("ok", true); put("pattern", pattern); put("matches", buildJsonArray { found.forEach { add(JsonPrimitive(it)) } }) })
    }

    private suspend fun walkRelative(relDir: String, out: MutableList<String>, limit: Int, match: (String) -> Boolean) {
        if (out.size >= limit) return
        val entries = (workspace.list(if (relDir.isEmpty()) "/workspace" else "/workspace/$relDir") as? VfsListResult.Entries)?.entries ?: return
        for (e in entries) {
            if (out.size >= limit) return
            val rel = if (relDir.isEmpty()) e.name else "$relDir/${e.name}"
            if (e.type == "dir") { if (e.name !in SKIP_DIRS) walkRelative(rel, out, limit, match) } else if (match(rel)) out += rel
        }
    }

    private suspend fun handleGrep(args: JsonObject): ToolCallResult {
        val query = args.str("pattern") ?: args.str("query") ?: return rejected("INVALID_ARGUMENT", "Missing required 'pattern'.")
        val contextLines = (args.int("context_lines") ?: 0).coerceIn(0, 10)
        val opts = VfsSearchOptions(
            include = args.str("include"), exclude = args.str("exclude"),
            ignoreCase = !(args.bool("case_sensitive") ?: true),
            contextLines = contextLines,
            filesOnly = args.bool("files_only") ?: false,
        )
        return when (val res = workspace.search(args.str("path"), query, opts, (args.int("limit") ?: 100).coerceIn(1, 500))) {
            is VfsSearchResult.Matches -> okJson(buildJsonObject {
                put("ok", true)
                put("matches", buildJsonArray {
                    res.matches.forEach { m ->
                        add(buildJsonObject {
                            put("path", m.path); put("line", m.line); put("preview", m.preview)
                            if (contextLines > 0) {
                                put("context_before", buildJsonArray { m.contextBefore.forEach { add(JsonPrimitive(it)) } })
                                put("context_after", buildJsonArray { m.contextAfter.forEach { add(JsonPrimitive(it)) } })
                            }
                        })
                    }
                })
            })
            VfsSearchResult.NotFound -> rejected("PATH_NOT_FOUND", "Search path not found.")
            VfsSearchResult.InvalidPath -> rejected("PATH_INVALID", "Invalid search path.")
            VfsSearchResult.InvalidPattern -> rejected("INVALID_PATTERN", "Invalid search pattern.")
            VfsSearchResult.BudgetExceeded -> rejected("SEARCH_BUDGET_EXCEEDED", "Search scan budget exceeded.")
            is VfsSearchResult.Error -> rejected(res.code, res.message)
        }
    }

    private fun okJson(obj: JsonObject): ToolCallResult = ToolCallResult(success = true, resultJson = obj.toString())
    private fun rejected(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull

    private sealed interface StreamedReadOutcome {
        data class Success(
            val content: String,
            val endLine: Int,
            val totalLines: Int,
            val truncated: Boolean,
            val revision: String?,
        ) : StreamedReadOutcome
        data class Error(val result: ToolCallResult) : StreamedReadOutcome
    }

    private class LineSliceCollector(private val startLine: Int, limit: Int) {
        private val endLineExclusive = startLine.toLong() + limit.toLong()
        private val selected = mutableListOf<String>()
        private val currentLine = StringBuilder()
        private var currentLineNo = 1L
        private var hasCharsInLine = false
        private var selectedChars = 0
        private var contentTruncated = false
        private var totalLines = 0

        fun appendChunk(text: String) {
            var i = 0
            while (i < text.length) {
                val nl = text.indexOf('\n', i)
                if (nl < 0) { appendSegment(text, i, text.length); return }
                appendSegment(text, i, nl)
                finishLine()
                i = nl + 1
            }
        }

        fun finishEof() { if (hasCharsInLine) finishLine() }

        fun toSuccess(revision: String?, scanTruncated: Boolean): StreamedReadOutcome.Success {
            val endLine = if (selected.isEmpty()) minOf(startLine - 1, totalLines) else startLine + selected.size - 1
            val truncated = contentTruncated || scanTruncated || endLine < totalLines
            return StreamedReadOutcome.Success(selected.joinToString("\n"), endLine, totalLines, truncated, revision)
        }

        private fun appendSegment(text: String, start: Int, end: Int) {
            if (end <= start) return
            hasCharsInLine = true
            if (currentLineNo !in startLine.toLong() until endLineExclusive || contentTruncated) return
            val remaining = MAX_READ_CONTENT_CHARS - selectedChars - currentLine.length
            if (remaining <= 0) { contentTruncated = true; return }
            val take = minOf(end - start, remaining)
            currentLine.append(text, start, start + take)
            if (take < end - start) contentTruncated = true
        }

        private fun finishLine() {
            totalLines += 1
            if (currentLineNo in startLine.toLong() until endLineExclusive) {
                if (currentLine.isNotEmpty() && currentLine[currentLine.length - 1] == '\r') {
                    currentLine.setLength(currentLine.length - 1)
                }
                if (!contentTruncated || currentLine.isNotEmpty() || selected.isEmpty()) {
                    val numbered = "$currentLineNo: $currentLine"
                    selected += numbered
                    selectedChars += numbered.length + 1
                }
            }
            currentLine.setLength(0)
            hasCharsInLine = false
            currentLineNo += 1L
        }
    }

    companion object {
        const val PROVIDER_ID = "desktop_workspace"
        const val TOOL_LIST_DIR = "list_dir"
        const val TOOL_GLOB = "glob"
        const val TOOL_READ_FILE = "read_file"
        const val TOOL_GREP = "grep"
        private const val READ_CHUNK_BYTES = 256 * 1024
        private const val MAX_READ_CONTENT_CHARS = 256 * 1024
        private const val MAX_READ_SCAN_BYTES = 16L * 1024L * 1024L
        private val SKIP_DIRS = setOf(".git", ".gradle", "build", "node_modules", ".idea")
        private val RO_ANNOTATIONS = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)
        private val DESCRIPTORS = listOf(
            ToolDescriptor(TOOL_LIST_DIR, "List workspace directory entries.", """{"type":"object","properties":{"path":{"type":"string"}}}""", annotations = RO_ANNOTATIONS),
            ToolDescriptor(TOOL_GLOB, "Find workspace files matching a glob pattern.", """{"type":"object","required":["pattern"],"properties":{"pattern":{"type":"string"},"limit":{"type":"integer"}}}""", annotations = RO_ANNOTATIONS),
            ToolDescriptor(TOOL_READ_FILE, "Read a workspace file with line numbers.", """{"type":"object","required":["path"],"properties":{"path":{"type":"string"},"start_line":{"type":"integer"},"limit":{"type":"integer"}}}""", annotations = RO_ANNOTATIONS),
            ToolDescriptor(TOOL_GREP, "Search text or regex matches across workspace files.", """{"type":"object","properties":{"pattern":{"type":"string"},"query":{"type":"string"},"path":{"type":"string"},"case_sensitive":{"type":"boolean"},"include":{"type":"string"},"exclude":{"type":"string"},"context_lines":{"type":"integer"},"files_only":{"type":"boolean"},"limit":{"type":"integer"}}}""", annotations = RO_ANNOTATIONS),
        )
    }
}
