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
            TOOL_READ_FILE -> handleReadFile(args)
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

    private suspend fun handleReadFile(args: JsonObject): ToolCallResult {
        val path = args.str("path") ?: return rejected("PATH_EMPTY", "Missing required 'path' parameter.")
        val startLine = (args.int("start_line") ?: 1).coerceAtLeast(1)
        val limit = (args.int("limit") ?: 250).coerceIn(1, 2_000)
        return when (val res = workspace.read(path, offset = 0L, maxBytes = 256 * 1024)) {
            is VfsReadResult.Found -> {
                val lines = res.text.split('\n')
                val from = (startLine - 1).coerceAtMost(lines.size)
                val to = (from + limit).coerceAtMost(lines.size)
                val numbered = (from until to).joinToString("\n") { i -> "${i + 1}: ${lines[i]}" }
                okJson(buildJsonObject {
                    put("ok", true); put("path", path); put("start_line", startLine); put("end_line", to)
                    put("total_lines", lines.size); put("truncated", to < lines.size || res.bytesRead.toLong() < res.totalBytes)
                    put("content", numbered)
                })
            }
            VfsReadResult.NotFound -> rejected("PATH_NOT_FOUND", "File '$path' not found.")
            VfsReadResult.InvalidPath -> rejected("PATH_INVALID", "Invalid file path '$path'.")
            VfsReadResult.ReadDenied -> rejected("READ_DENIED", "Read denied for '$path'.")
            VfsReadResult.BinaryUnsupported -> rejected("BINARY_FILE", "Binary file cannot be read as UTF-8 text.")
            is VfsReadResult.Error -> rejected(res.code, res.message)
        }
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
        val opts = VfsSearchOptions(
            include = args.str("include"), exclude = args.str("exclude"),
            ignoreCase = !(args.bool("case_sensitive") ?: true),
            contextLines = (args.int("context_lines") ?: 0).coerceIn(0, 10),
            filesOnly = args.bool("files_only") ?: false,
        )
        return when (val res = workspace.search(args.str("path"), query, opts, (args.int("limit") ?: 100).coerceIn(1, 500))) {
            is VfsSearchResult.Matches -> okJson(buildJsonObject {
                put("ok", true)
                put("matches", buildJsonArray {
                    res.matches.forEach { m -> add(buildJsonObject { put("path", m.path); put("line", m.line); put("preview", m.preview) }) }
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

    companion object {
        const val PROVIDER_ID = "desktop_workspace"
        const val TOOL_LIST_DIR = "list_dir"
        const val TOOL_GLOB = "glob"
        const val TOOL_READ_FILE = "read_file"
        const val TOOL_GREP = "grep"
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
