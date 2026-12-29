@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal data class LayeredInstructionFile(
    val displayLabel: String,
    val path: Path,
    val content: String,
)

internal data class ResolvedDesktopAgents(
    val globalAgentsPath: Path,
    val globalAgentsExists: Boolean,
    val workspaceAgentsPath: Path?,
    val instructionsText: String,
    val vfsFallbackAgentsMd: String,
    val groundingText: String = "",
    val layeredInstructionsText: String = "",
    val workspaceInstructionPaths: List<Path> = listOfNotNull(workspaceAgentsPath),
)

/**
 * Frontier layered instruction resolver:
 * - Global `~/.bothy/AGENTS.md` (with built-in fallback)
 * - Ancestor chain from Git repo root down to `$CWD` (inclusive; or `$CWD` alone outside Git)
 * - Checks `AGENTS.md`, `AGENT.md`, `CLAUDE.md` per directory with `Files.isSameFile` deduplication
 *   so symlinked `CLAUDE.md -> AGENTS.md` is never injected twice.
 */
internal object DesktopAgentsLoader {
    private const val MAX_INSTRUCTIONS_BYTES = 14_500
    private const val MAX_LAYERED_BLOCK_BYTES = 10_500
    private const val MAX_WORKSPACE_AGENTS_BYTES = 8_000
    private const val MAX_GLOBAL_AGENTS_BYTES = 5_500
    private const val MAX_SINGLE_FILE_READ_BYTES = 64 * 1024
    internal val INSTRUCTION_FILENAMES: List<String> = listOf("AGENTS.md", "AGENT.md", "CLAUDE.md")

    private fun coreRuntimeGrounding(
        ws: Path,
        patch: Boolean,
        shell: Boolean,
        webFetch: Boolean = false,
        webSearch: Boolean = false,
        enableAskUser: Boolean = true,
        enableSubagents: Boolean = true,
        enableSwarm: Boolean = true,
        headless: Boolean = false,
    ): String {
        val tools = buildList {
            add("workspace inspection (`list_dir`, `glob`, `read_file`, `grep`)")
            if (patch) add("file editing (`write_file`, `edit_file`, `apply_patch`)")
            if (shell) add("shell/process tools (`exec_command`, `write_stdin`, `poll_process`, `kill_process`, `list_processes`)")
            if (webFetch) add(if (webSearch) "web research (`web_fetch`, `web_search`)" else "web fetch (`web_fetch`)")
            if (enableAskUser) add("interactive clarification (`ask_user`)")
            add("task checklist (`update_todo`)")
            if (enableSubagents) add("subagent (`spawn_subagent`, `await_subagent`, `list_subagents`, `close_subagent`)")
            if (enableSwarm) add("swarm collaboration (`swarm_add`, `swarm_wait`, `post_message`, `read_board`, `swarm_status`, `swarm_close`)")
        }.joinToString(", ")
        return buildString {
            append("Core runtime rules:\n")
            append("- Workspace root: `$ws`.\n")
            append("- Available built-in tools: $tools. Advertise and rely only on tools available in this session.\n")
            append("- Paths accept project-relative paths, `/workspace/...`, or contained absolute paths.\n")
            append("- Batch independent tool calls: when multiple read/search/check calls do not depend on each other, issue them together in one response; wait for results before dependent actions.\n")
            append("- Prefer focused inspection: scope `grep` with `path`/`include`/`files_only`, read needed line ranges together, and keep shell output bounded.\n")
            if (shell) {
                append("- Long-running builds and tests: wait for completion via `exec_command` / `poll_process` (default `wait_mode=\"until_exit\"`); avoid short poll loops or shell `sleep` loops.\n")
            }
            if (headless) {
                append("- Task tracking: `update_todo` is optional in non-interactive runs; use it only when coordinating complex multi-phase work.\n")
            } else {
                append("- Live task tracking: for multi-step tasks (3+ steps), use `update_todo` to maintain a concise ordered checklist, keeping at most one item `in_progress` and marking completed steps promptly.\n")
            }
            if (enableSubagents) {
                append("- Proactive delegation: use `spawn_subagent` (batching independent calls in one turn) for parallel codebase research, independent multi-file subtasks, or independent review so the main context stays focused. Use `await_subagent` only for `spawn_subagent` children (never for `swarm_add` members).\n")
            }
            if (enableSwarm) {
                append("- Swarm mode (`/swarm`): act as coordinator (`@coordinator`). Decompose the task immediately on Turn 1 and spawn 2+ focused parallel members via `swarm_add` with non-overlapping ownership, wait cleanly with `swarm_wait` (never shell `sleep` loops), inspect updates via `read_board`, synthesize results, and `swarm_close` finished members. Always honor explicit user constraints (e.g. if the user asks to skip tests, do not run tests).\n")
            }
            append("- Act and converge on evidence: once core requirements are clear, build or edit a minimal working candidate early and let real tests or differential checks guide any deeper investigation—avoid speculative dives into unrelated internals. For optimization tasks, stop iterating once measured gains plateau or fall within noise.\n")
            append("- Verify changes proportionally and stop when sufficient: for code edits, run targeted checks/tests when appropriate; for simple file operations, confirming the state directly is sufficient. Once the relevant evidence passes with no material uncertainty, conclude rather than running redundant follow-up checks; investigate further when a check fails or real uncertainty remains. Never claim checks or tests passed without running them.")
        }
    }

    fun defaultGlobalAgentsMd(enablePatchTool: Boolean = true, enableShellTools: Boolean = true): String {
        val fileTools = if (enablePatchTool) "`list_dir`, `glob`, `read_file`, `grep`, `write_file`, `edit_file`, `apply_patch`" else "`list_dir`, `glob`, `read_file`, `grep`"
        val shellLine = if (enableShellTools) "\n- **Local shell**: run commands via `exec_command` subject to active approval policy." else ""
        return """
            # Bothy Desktop — Default Global Instructions
            You are **Bothy Desktop**, a local coding assistant running in the user's current workspace.
            - **Workspace files**: $fileTools.$shellLine
            - Reply in the user's language, inspect files before editing, report only verified tool/test outcomes, and ask before destructive actions.
        """.trimIndent()
    }

    fun resolve(
        configFile: Path,
        workspaceDir: Path,
        explicitSystemPrompt: String?,
        enablePatchTool: Boolean = true,
        enableShellTools: Boolean = true,
        nativeWebFetchEnabled: Boolean = false,
        webSearchEnabled: Boolean = false,
        enableAskUser: Boolean = true,
        enableSubagents: Boolean = true,
        enableSwarm: Boolean = true,
        headless: Boolean = false,
    ): ResolvedDesktopAgents = resolve(
        configFile,
        WorkspacePathGuard(workspaceDir),
        explicitSystemPrompt,
        enablePatchTool,
        enableShellTools,
        nativeWebFetchEnabled,
        webSearchEnabled,
        enableAskUser,
        enableSubagents,
        enableSwarm,
        headless,
    )

    fun resolve(
        configFile: Path,
        pathGuard: WorkspacePathGuard,
        explicitSystemPrompt: String?,
        enablePatchTool: Boolean = true,
        enableShellTools: Boolean = true,
        nativeWebFetchEnabled: Boolean = false,
        webSearchEnabled: Boolean = false,
        enableAskUser: Boolean = true,
        enableSubagents: Boolean = true,
        enableSwarm: Boolean = true,
        headless: Boolean = false,
    ): ResolvedDesktopAgents {
        val globalPath = globalAgentsPath(configFile)
        val globalOnDisk = readOptionalGlobalAgents(globalPath)
        val effectiveGlobal = globalOnDisk ?: defaultGlobalAgentsMd(enablePatchTool, enableShellTools)
        val wsFiles = readWorkspaceInstructionChain(pathGuard, globalPath)
        val grounding = coreRuntimeGrounding(
            pathGuard.canonicalRoot,
            enablePatchTool,
            enableShellTools,
            nativeWebFetchEnabled,
            webSearchEnabled,
            enableAskUser = enableAskUser,
            enableSubagents = enableSubagents,
            enableSwarm = enableSwarm,
            headless = headless,
        )
        val layered = composeLayeredBlock(effectiveGlobal, wsFiles, MAX_LAYERED_BLOCK_BYTES)
        val full = explicitSystemPrompt?.takeIf { it.isNotBlank() }
            ?: composeFullInstructions(grounding, effectiveGlobal, wsFiles)
        val vfsFallback = wsFiles.lastOrNull { it.path.parent == pathGuard.canonicalRoot }?.content
            ?: wsFiles.lastOrNull()?.content
            ?: effectiveGlobal
        return ResolvedDesktopAgents(
            globalAgentsPath = globalPath,
            globalAgentsExists = globalOnDisk != null,
            workspaceAgentsPath = wsFiles.lastOrNull()?.path,
            instructionsText = full,
            vfsFallbackAgentsMd = vfsFallback,
            groundingText = grounding,
            layeredInstructionsText = layered,
            workspaceInstructionPaths = wsFiles.map { it.path },
        )
    }

    fun resolveLayeredBlock(
        configFile: Path,
        pathGuard: WorkspacePathGuard,
        enablePatchTool: Boolean = true,
        enableShellTools: Boolean = true,
    ): String {
        val globalPath = globalAgentsPath(configFile)
        val effectiveGlobal = readOptionalGlobalAgents(globalPath) ?: defaultGlobalAgentsMd(enablePatchTool, enableShellTools)
        val wsFiles = readWorkspaceInstructionChain(pathGuard, globalPath)
        return composeLayeredBlock(effectiveGlobal, wsFiles, MAX_LAYERED_BLOCK_BYTES)
    }

    fun planModeInstructions(): String = DesktopPlanMode.instructions()

    internal fun readWorkspaceInstructionChain(
        pathGuard: WorkspacePathGuard,
        globalPath: Path,
    ): List<LayeredInstructionFile> {
        val cwd = pathGuard.canonicalRoot
        val dirs = DesktopSkillsLoader.ancestorDirsCwdToGitRoot(cwd).asReversed()
        val containmentRoot = dirs.firstOrNull() ?: cwd
        val seenPaths = mutableListOf<Path>()
        if (Files.exists(globalPath)) seenPaths.add(globalPath)
        val out = mutableListOf<LayeredInstructionFile>()
        for (dir in dirs) {
            val relPrefix = if (dir == cwd) "" else cwd.relativize(dir).toString().replace('\\', '/') + "/"
            for (fileName in INSTRUCTION_FILENAMES) {
                val loaded = readDeduplicatedFile(dir.resolve(fileName), "$relPrefix$fileName", containmentRoot, seenPaths)
                if (loaded != null) out += loaded
            }
        }
        return out
    }

    private fun readDeduplicatedFile(
        candidate: Path,
        displayLabel: String,
        containmentRoot: Path,
        seenPaths: MutableList<Path>,
    ): LayeredInstructionFile? {
        if (!Files.isRegularFile(candidate)) return null
        if (seenPaths.any { prev -> runCatching { Files.isSameFile(candidate, prev) }.getOrDefault(false) }) return null
        val real = runCatching { candidate.toRealPath().normalize() }.getOrNull() ?: return null
        if (!Files.isRegularFile(real) || !real.startsWith(containmentRoot)) return null
        if (seenPaths.any { prev -> runCatching { Files.isSameFile(real, prev) }.getOrDefault(false) }) return null
        val content = readBoundedAgentsFile(real) ?: return null
        seenPaths.add(real)
        return LayeredInstructionFile(displayLabel = displayLabel, path = candidate, content = content)
    }

    private fun readBoundedAgentsFile(realFile: Path): String? = runCatching {
        if (Files.size(realFile) > MAX_SINGLE_FILE_READ_BYTES) return@runCatching null
        DesktopConfigLoader.readTextStripBom(realFile).trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun globalAgentsPath(configFile: Path): Path =
        (configFile.toAbsolutePath().normalize().parent ?: Path.of(".").toAbsolutePath().normalize())
            .resolve("AGENTS.md")
            .normalize()

    private fun readOptionalGlobalAgents(globalPath: Path): String? =
        if (Files.isRegularFile(globalPath)) {
            runCatching { DesktopConfigLoader.readTextStripBom(globalPath).trim().takeIf { it.isNotEmpty() } }.getOrNull()
        } else {
            null
        }

    private fun composeFullInstructions(
        grounding: String,
        globalAgents: String,
        wsFiles: List<LayeredInstructionFile>,
    ): String {
        val remaining = (MAX_INSTRUCTIONS_BYTES - grounding.utf8Size() - 64).coerceAtLeast(1024)
        val layered = composeLayeredBlock(globalAgents, wsFiles, remaining)
        return truncateUtf8("$grounding\n\n$layered", MAX_INSTRUCTIONS_BYTES, "\n[... truncated]")
    }

    private fun composeLayeredBlock(
        globalAgents: String,
        wsFiles: List<LayeredInstructionFile>,
        maxBytes: Int,
    ): String {
        val parts = mutableListOf<String>()
        if (wsFiles.isEmpty()) {
            parts += "Global instructions (~/.bothy/AGENTS.md):\n" + truncateUtf8(globalAgents, (maxBytes - 96).coerceAtLeast(256), "\n[... truncated]")
        } else {
            parts += "Global instructions (~/.bothy/AGENTS.md):\n" + truncateUtf8(globalAgents, minOf(MAX_GLOBAL_AGENTS_BYTES, maxBytes / 2), "\n[... truncated]")
            parts += formatWorkspaceSections(wsFiles, minOf(MAX_WORKSPACE_AGENTS_BYTES, maxBytes))
        }
        return truncateUtf8(parts.joinToString("\n\n"), maxBytes, "\n[... truncated]")
    }

    private fun formatWorkspaceSections(wsFiles: List<LayeredInstructionFile>, maxBytes: Int): String {
        if (wsFiles.size == 1 && wsFiles[0].displayLabel == "AGENTS.md") {
            return "Workspace instructions (AGENTS.md — takes precedence):\n" +
                truncateUtf8(wsFiles[0].content, maxBytes, "\n[... truncated]")
        }
        val perFileBudget = (maxBytes / wsFiles.size.coerceAtLeast(1)).coerceAtLeast(512)
        val combined = wsFiles.joinToString("\n\n") { file ->
            "Workspace instructions (${file.displayLabel} — takes precedence over parent/global):\n" +
                truncateUtf8(file.content, perFileBudget, "\n[... truncated]")
        }
        return truncateUtf8(combined, maxBytes, "\n[... truncated]")
    }

    private fun String.utf8Size(): Int = toByteArray(StandardCharsets.UTF_8).size

    private fun truncateUtf8(text: String, maxBytes: Int, suffix: String): String {
        if (maxBytes <= 0) return ""
        if (text.utf8Size() <= maxBytes) return text
        val budget = (maxBytes - suffix.utf8Size()).coerceAtLeast(0)
        val out = StringBuilder(); var used = 0; var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i); val len = Character.charCount(cp)
            val b = when { cp <= 0x7F -> 1; cp <= 0x7FF -> 2; cp <= 0xFFFF -> 3; else -> 4 }
            if (used + b > budget) break
            out.append(text, i, i + len); used += b; i += len
        }
        return out.toString().trimEnd() + suffix
    }

    private val PROFILE_NAME_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

    fun loadMarkdownProfilePair(bothyHome: Path, pathGuard: WorkspacePathGuard, profileName: String): Pair<String?, String?> {
        val safe = profileName.trim().lowercase().takeIf(PROFILE_NAME_REGEX::matches) ?: return null to null
        val userDir = bothyHome.resolve("agents").normalize()
        val userMd = if (Files.isDirectory(userDir)) runCatching {
            val dir = userDir.toRealPath().normalize(); val file = dir.resolve("$safe.md").normalize()
            if (Files.isRegularFile(file) && file.toRealPath().normalize().startsWith(dir)) DesktopConfigLoader.readTextStripBom(file).trim().takeIf(String::isNotEmpty) else null
        }.getOrNull() else null
        val projectMd = pathGuard.readRegularFileTextOrNull(".bothy/agents/$safe.md")?.removePrefix("\uFEFF")?.trim()?.takeIf(String::isNotEmpty)
        return userMd to projectMd
    }

    @OptIn(ExperimentalAgentRuntimeApi::class)
    fun resolveAgentProfile(
        bothyHome: Path, pathGuard: WorkspacePathGuard, basePreset: AgentPreset,
        hostCeiling: AgentHostProfileCeiling, profileName: String = basePreset.name.lowercase(),
    ): AgentProfilePolicy {
        val named = loadMarkdownProfilePair(bothyHome, pathGuard, profileName)
        val base = loadMarkdownProfilePair(bothyHome, pathGuard, basePreset.name.lowercase())
        return AgentProfileLoader.resolveProfile(basePreset, named.first ?: base.first, named.second ?: base.second, hostCeiling)
    }
}

/**
 * Per-session cached Stage-1 `AGENTS.md`/`AGENT.md`/`CLAUDE.md` contributor:
 * - Freezes the resolved layered instruction block on first turn of a session (byte-identical KV cache prefix).
 * - Automatically reads fresh disk changes for every new session on a long-lived broker.
 */
internal class DesktopAgentsManager(
    private val configFile: Path,
    private val pathGuard: WorkspacePathGuard,
    private val explicitSystemPrompt: String?,
    private val enablePatchTool: Boolean = true,
    private val enableShellTools: Boolean = true,
) {
    private val sessionBlocks = ConcurrentHashMap<String, String>()

    fun asContextContributor(): ContextContributor = ContextContributor { request ->
        if (!explicitSystemPrompt.isNullOrBlank()) return@ContextContributor null
        val block = sessionBlocks.computeIfAbsent(request.sessionId.value) {
            DesktopAgentsLoader.resolveLayeredBlock(configFile, pathGuard, enablePatchTool, enableShellTools)
        }
        val clipped = block.take(minOf(MAX_CONTRIBUTOR_CHARS, request.maxChars))
        if (clipped.isBlank()) null else ContextContribution(namespace = "desktop-agents", systemBlocks = listOf(clipped))
    }

    fun clearSessionTree(treeId: String) {
        if (treeId.isBlank()) return
        sessionBlocks.remove(treeId)
        val prefix = "$treeId:"
        sessionBlocks.keys.removeIf { it.startsWith(prefix) }
    }

    fun clearAll() {
        sessionBlocks.clear()
    }

    private companion object {
        const val MAX_CONTRIBUTOR_CHARS = 10_500
    }
}
