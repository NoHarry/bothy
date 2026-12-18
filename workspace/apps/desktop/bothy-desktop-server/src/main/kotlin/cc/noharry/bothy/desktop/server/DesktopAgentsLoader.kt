package cc.noharry.bothy.desktop.server

import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

internal data class ResolvedDesktopAgents(
    val globalAgentsPath: Path,
    val globalAgentsExists: Boolean,
    val workspaceAgentsPath: Path?,
    val instructionsText: String,
    val vfsFallbackAgentsMd: String,
)

/**
 * Codex-style layered `AGENTS.md` resolver loading `~/.bothy/AGENTS.md` (with built-in fallback)
 * plus `<workspace>/AGENTS.md` through [WorkspacePathGuard] (workspace rules take precedence).
 */
internal object DesktopAgentsLoader {
    private const val MAX_INSTRUCTIONS_BYTES = 14_500
    private const val MAX_WORKSPACE_AGENTS_BYTES = 8_000
    private const val MAX_GLOBAL_AGENTS_BYTES = 5_500

    private fun coreRuntimeGrounding(ws: Path, patch: Boolean, shell: Boolean): String {
        val tools = buildList {
            add("workspace inspection (`list_dir`, `glob`, `read_file`, `grep`)")
            if (patch) add("file editing (`write_file`, `edit_file`, `apply_patch`)")
            if (shell) add("shell/process tools (`exec_command`, `write_stdin`, `poll_process`, `kill_process`, `list_processes`)")
        }.joinToString(", ")
        return buildString {
            append("Core runtime rules:\n")
            append("- Workspace root: `$ws`.\n")
            append("- Available built-in tools: $tools. Advertise and rely only on tools available in this session.\n")
            append("- Paths accept project-relative paths, `/workspace/...`, or contained absolute paths.\n")
            append("- Before finishing, verify every requirement and artifact by running concrete checks/tests against the final workspace state.")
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
    ): ResolvedDesktopAgents = resolve(configFile, WorkspacePathGuard(workspaceDir), explicitSystemPrompt, enablePatchTool, enableShellTools, nativeWebFetchEnabled)

    fun resolve(
        configFile: Path,
        pathGuard: WorkspacePathGuard,
        explicitSystemPrompt: String?,
        enablePatchTool: Boolean = true,
        enableShellTools: Boolean = true,
        nativeWebFetchEnabled: Boolean = false,
    ): ResolvedDesktopAgents {
        val globalPath = (configFile.toAbsolutePath().normalize().parent ?: Path.of(".").toAbsolutePath().normalize()).resolve("AGENTS.md").normalize()
        val globalOnDisk = if (Files.isRegularFile(globalPath)) runCatching { DesktopConfigLoader.readTextStripBom(globalPath).trim().takeIf { it.isNotEmpty() } }.getOrNull() else null
        val effectiveGlobal = globalOnDisk ?: defaultGlobalAgentsMd(enablePatchTool, enableShellTools)
        val (wsPath, wsContent) = readWorkspaceAgents(pathGuard, globalPath)
        val grounding = coreRuntimeGrounding(pathGuard.canonicalRoot, enablePatchTool, enableShellTools)
        val instructions = explicitSystemPrompt?.takeIf { it.isNotBlank() } ?: composeLayered(grounding, effectiveGlobal, wsContent)
        return ResolvedDesktopAgents(globalPath, globalOnDisk != null, wsPath, instructions, wsContent ?: effectiveGlobal)
    }

    private fun readWorkspaceAgents(pathGuard: WorkspacePathGuard, globalPath: Path): Pair<Path?, String?> {
        val candidate = pathGuard.canonicalRoot.resolve("AGENTS.md")
        if (runCatching { Files.exists(globalPath) && Files.exists(candidate) && Files.isSameFile(candidate, globalPath) }.getOrDefault(false)) return null to null
        val content = pathGuard.readRegularFileTextOrNull("AGENTS.md")?.removePrefix("\uFEFF")?.trim()?.takeIf { it.isNotEmpty() } ?: return null to null
        return candidate to content
    }

    private fun composeLayered(grounding: String, globalAgents: String, workspaceAgents: String?): String {
        val parts = mutableListOf(grounding)
        if (workspaceAgents == null) {
            parts += "Global instructions (~/.bothy/AGENTS.md):\n" + truncateUtf8(globalAgents, MAX_INSTRUCTIONS_BYTES - grounding.utf8Size() - 128, "\n[... truncated]")
        } else {
            parts += "Global instructions (~/.bothy/AGENTS.md):\n" + truncateUtf8(globalAgents, MAX_GLOBAL_AGENTS_BYTES, "\n[... truncated]")
            parts += "Workspace instructions (AGENTS.md — takes precedence):\n" + truncateUtf8(workspaceAgents, MAX_WORKSPACE_AGENTS_BYTES, "\n[... truncated]")
        }
        return truncateUtf8(parts.joinToString("\n\n"), MAX_INSTRUCTIONS_BYTES, "\n[... truncated]")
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
