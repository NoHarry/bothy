@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.kit.coding.ToolSchemaCheckResult
import cc.noharry.agent.kit.coding.ToolSchemaHints
import cc.noharry.agent.kit.workspace.VirtualWorkspaceAdapter
import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.kit.workspace.WorkspaceBasicToolOptions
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
import cc.noharry.bothy.desktop.tools.fs.DesktopExternalReadOnlyVfsSource
import cc.noharry.bothy.desktop.tools.fs.DesktopProjectVfsSource
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.FileSystems
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * First-party read-only Desktop workspace inspection [ToolProvider] (`list_dir`, `glob`, `read_file`, `grep`).
 *
 * Delegates canonical `list_dir`, `read_file`, and `grep` to pure-KMP [VirtualWorkspaceToolProvider] so Desktop/TUI
 * and Mobile stay behaviorally aligned, while layering Desktop-specific [DesktopProjectVfsSource], `glob`, and
 * [SubdirectoryInstructionsLoader].
 */
class DesktopWorkspaceToolProvider(
    pathGuard: WorkspacePathGuard,
    agentsFallbackMd: String,
    override val providerId: String = PROVIDER_ID,
    override val displayName: String = "Desktop Workspace",
    private val subdirectoryInstructions: SubdirectoryInstructionsLoader? = null,
    allowExternalReadOnly: Boolean = false,
    extraExternalProtectedRoots: Set<Path> = emptySet(),
) : ToolProvider {
    private val externalProtectedRoots: Set<Path> = pathGuard.allProtectedRoots + extraExternalProtectedRoots
    private val vfs = DesktopProjectVfsSource.createFileSystem(pathGuard).withOverlay(
        mounts = buildList {
            add(VfsMount("desktop-agents", "bothy://agents", VfsPath("/AGENTS.md"), VfsMountMode.READ_ONLY, 20))
            if (allowExternalReadOnly) {
                add(
                    VfsMount(
                        "desktop-host-ro",
                        DesktopExternalReadOnlyVfsSource.SOURCE_URI,
                        VfsPath(DesktopExternalReadOnlyVfsSource.HOST_MOUNT_PATH),
                        VfsMountMode.READ_ONLY,
                        5,
                    ),
                )
            }
        },
        sources = buildMap {
            put("bothy://agents", VfsMemorySource(mapOf("/AGENTS.md" to agentsFallbackMd)))
            if (allowExternalReadOnly) {
                put(DesktopExternalReadOnlyVfsSource.SOURCE_URI, DesktopExternalReadOnlyVfsSource(externalProtectedRoots))
            }
        },
    )
    private val workspace = VirtualWorkspaceAdapter(
        vfs,
        DesktopWorkspacePathResolver(pathGuard, allowExternalReadOnly, extraExternalProtectedRoots),
    )
    private val sharedBasicTools = VirtualWorkspaceToolProvider(
        adapterProvider = { workspace },
        providerId = providerId,
        displayName = displayName,
        enabledToolsProvider = { VirtualWorkspaceToolProvider.READ_ONLY_TOOL_NAMES },
        allowWrites = { false },
        options = WorkspaceBasicToolOptions(defaultGrepCaseSensitive = true),
        onAfterReadFile = { sessionId, path ->
            val extra = subdirectoryInstructions?.collectForPath(sessionId, path).orEmpty()
            if (extra.isEmpty()) {
                emptyMap()
            } else {
                mapOf(SubdirectoryInstructionsLoader.RESULT_FIELD to SubdirectoryInstructionsLoader.encodeJsonArray(extra))
            }
        },
    )

    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(4)

    override suspend fun listTools(): List<ToolDescriptor> {
        val shared = sharedBasicTools.listTools()
        val listDir = shared.first { it.name == TOOL_LIST_DIR }
        val rest = shared.filterNot { it.name == TOOL_LIST_DIR }
        return listOf(listDir, GLOB_DESCRIPTOR) + rest
    }

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult =
        when (toolName) {
            TOOL_GLOB -> handleGlob(argumentsJson)
            TOOL_LIST_DIR, TOOL_READ_FILE, TOOL_GREP -> sharedBasicTools.callTool(toolName, argumentsJson, context)
            else -> rejected("UNKNOWN_TOOL", "Unknown workspace tool '$toolName'.")
        }

    private suspend fun handleGlob(argumentsJson: String): ToolCallResult {
        val checked = ToolSchemaHints.validateAndCoerce(GLOB_DESCRIPTOR.inputSchemaJson, argumentsJson.ifBlank { "{}" })
        if (checked is ToolSchemaCheckResult.Invalid) return rejected(checked.code, checked.summary)
        val args = Json.parseToJsonElement((checked as ToolSchemaCheckResult.Valid).coercedArgumentsJson) as JsonObject
        val pattern = (args["pattern"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return rejected("INVALID_ARGUMENT", "Missing required 'pattern'.")
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        val maxResults = ((args["limit"] as? JsonPrimitive)?.intOrNull ?: 200).coerceIn(1, 1_000)
        val found = mutableListOf<String>()
        walkRelative("", found, maxResults) { rel -> matcher.matches(Path.of(rel)) || matcher.matches(Path.of(rel).fileName) }
        return ToolCallResult(
            success = true,
            resultJson = buildJsonObject {
                put("ok", true)
                put("pattern", pattern)
                put("matches", buildJsonArray { found.forEach { add(JsonPrimitive(it)) } })
            }.toString(),
            modelContent = if (found.isEmpty()) "(no matches for '$pattern')" else found.joinToString("\n"),
        )
    }

    private suspend fun walkRelative(relDir: String, out: MutableList<String>, limit: Int, match: (String) -> Boolean) {
        if (out.size >= limit) return
        val entries = (workspace.list(if (relDir.isEmpty()) "/workspace" else "/workspace/$relDir") as? VfsListResult.Entries)?.entries ?: return
        for (e in entries) {
            if (out.size >= limit) return
            val rel = if (relDir.isEmpty()) e.name else "$relDir/${e.name}"
            if (e.type == "dir") {
                if (e.name !in SKIP_DIRS) walkRelative(rel, out, limit, match)
            } else if (match(rel)) {
                out += rel
            }
        }
    }

    private fun rejected(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    companion object {
        const val PROVIDER_ID = "desktop_workspace"
        const val TOOL_LIST_DIR = VirtualWorkspaceToolProvider.TOOL_LIST_DIR
        const val TOOL_GLOB = "glob"
        const val TOOL_READ_FILE = VirtualWorkspaceToolProvider.TOOL_READ_FILE
        const val TOOL_GREP = VirtualWorkspaceToolProvider.TOOL_GREP
        private val SKIP_DIRS = setOf(
            ".git", ".gradle", "build", "node_modules", ".idea",
            "__pycache__", ".venv", "venv", ".pytest_cache", ".mypy_cache", ".ruff_cache",
            ".hypothesis", ".tox", ".nox", ".cache", "htmlcov", ".kotlin", ".next", ".turbo", "dist", "target",
        )
        private val GLOB_DESCRIPTOR = ToolDescriptor(
            TOOL_GLOB,
            "Find workspace files matching a glob pattern.",
            """{"type":"object","required":["pattern"],"properties":{"pattern":{"type":"string"},"limit":{"type":"integer"}}}""",
            effectKind = "READ_ONLY",
            annotations = ToolAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true),
        )
    }
}
