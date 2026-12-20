package cc.noharry.bothy.tui

import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto

/** Shared canonical slash-command catalogs for full-screen `/` popup and line-mode command palette. */
internal object TuiSlashCommands {
    val FULL_SCREEN: List<Pair<String, String>> = listOf(
        "/connect" to "Connect provider, endpoint, API key & fetch models",
        "/models" to "Switch model or fetch live models from endpoint",
        "/reasoning" to "Adjust thinking / reasoning effort (off..max)",
        "/endpoint" to "Switch wire protocol endpoint",
        "/config" to "View, edit, or reload config.json",
        "/status" to "Show model, effort, context & session info",
        "/skills" to "List discovered workspace and global skills",
        "/reload-skills" to "Reload skills from disk and refresh autocomplete",
        "/swarm" to "Launch a multi-agent swarm task (/swarm <task>)",
        "/worktrees" to "List active git worktrees (/worktree diff|merge|discard)",
        "/worktree" to "Inspect, merge, or discard a managed worktree",
        "/new" to "Start a fresh session",
        "/fork" to "Fork current session into a new branch (/fork [title])",
        "/plan" to "Toggle read-only Plan Mode (/plan [on|off])",
        "/tasks" to "List or kill background shell processes (/tasks [kill <id>])",
        "/compact" to "Compact conversation context (/compact [instructions])",
        "/steer" to "Steer the currently running turn (/steer <message>)",
        "/sessions" to "List saved sessions",
        "/resume" to "Resume a saved session",
        "/undo" to "Revert workspace files from a turn checkpoint",
        "/checkpoints" to "List workspace checkpoints",
        "/approval" to "Change tool approval mode",
        "/usage" to "Show token & cache telemetry",
        "/clear" to "Clear conversation view",
        "/help" to "Show command reference",
        "/exit" to "Quit Bothy",
    )

    val INTERACTIVE: List<Pair<String, String>> = listOf(
        "/connect" to "Connect provider, endpoint, API key & model",
        "/models" to "Switch active model",
        "/reasoning" to "Adjust thinking / reasoning effort",
        "/endpoint" to "Switch wire protocol endpoint",
        "/config" to "View, edit, or reload config.json",
        "/status" to "Show model readiness & session info",
        "/skills" to "List discovered workspace and global skills",
        "/reload-skills" to "Reload skills from disk and refresh autocomplete",
        "/swarm" to "Run a task in Swarm mode (/swarm <task>) or show Swarm Board",
        "/worktrees" to "List active git worktrees",
        "/worktree" to "Diff, merge, or discard a git worktree",
        "/new" to "Start a fresh session",
        "/sessions" to "List saved sessions",
        "/resume" to "Resume a saved session",
        "/undo" to "Revert workspace files from a turn checkpoint",
        "/checkpoints" to "List workspace checkpoints",
        "/approval" to "Change tool approval mode",
        "/usage" to "Show token & cache telemetry",
        "/clear" to "Clear screen & redraw header",
        "/help" to "Show command reference",
        "/exit" to "Quit Bothy",
    )

    private val RESERVED_ALIASES: Set<String> = setOf(
        "/quit", "/model", "/effort", "/thinking", "/api", "/protocol", "/agent", "/agents", "/task",
    )

    private val INSERT_DRAFT_COMMANDS: Set<String> = setOf(
        "/swarm", "/steer", "/worktree",
    )

    fun insertsDraftOnSelect(
        command: String,
        skills: List<DesktopSkillItemDto> = emptyList(),
        builtInCommands: List<Pair<String, String>> = FULL_SCREEN,
    ): Boolean {
        val normalized = command.trim().lowercase()
        if (normalized in INSERT_DRAFT_COMMANDS) return true
        return resolveSkillCommand(normalized, skills, builtInCommands) != null
    }

    fun mergeWithSkills(
        base: List<Pair<String, String>>,
        skills: List<DesktopSkillItemDto>,
    ): List<Pair<String, String>> {
        if (skills.isEmpty()) return base
        val reserved = base.mapTo(HashSet()) { it.first.lowercase() } + RESERVED_ALIASES
        val dynamic = skills.mapNotNull { skill ->
            val cmd = "/${skill.name.trim()}"
            if (skill.name.isBlank() || cmd.lowercase() in reserved) null
            else cmd to "[${skill.scope}] ${skill.description}"
        }
        return base + dynamic
    }

    fun resolveSkillCommand(
        rawCommand: String,
        skills: List<DesktopSkillItemDto>,
        builtInCommands: List<Pair<String, String>> = FULL_SCREEN,
    ): DesktopSkillItemDto? {
        val cmd = rawCommand.trim().lowercase()
        if (!cmd.startsWith("/") || cmd.length <= 1) return null
        val reserved = builtInCommands.mapTo(HashSet()) { it.first.lowercase() } + RESERVED_ALIASES
        if (cmd in reserved) return null
        val needle = cmd.removePrefix("/")
        return skills.firstOrNull { it.name.equals(needle, ignoreCase = true) }
    }

    fun buildSkillInvocationPrompt(skillName: String, args: String): String {
        val cleanName = skillName.trim()
        val cleanArgs = args.trim()
        return if (cleanArgs.isEmpty()) {
            "Use the `$cleanName` skill now. Immediately call `read_skill` with `{\"name\":\"$cleanName\"}` and follow its instructions."
        } else {
            "Use the `$cleanName` skill now. Immediately call `read_skill` with `{\"name\":\"$cleanName\"}` and follow its instructions for the following request:\n\n$cleanArgs"
        }
    }
}
