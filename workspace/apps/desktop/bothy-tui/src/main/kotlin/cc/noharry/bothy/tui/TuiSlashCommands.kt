package cc.noharry.bothy.tui

/** Shared canonical slash-command catalogs for full-screen `/` popup and line-mode command palette. */
internal object TuiSlashCommands {
    val FULL_SCREEN: List<Pair<String, String>> = listOf(
        "/connect" to "Connect provider, endpoint, API key & fetch models",
        "/models" to "Switch model or fetch live models from endpoint",
        "/reasoning" to "Adjust thinking / reasoning effort (off..max)",
        "/endpoint" to "Switch wire protocol endpoint",
        "/config" to "View, edit, or reload config.json",
        "/status" to "Show model, effort, context & session info",
        "/swarm" to "Toggle live Swarm Board (/swarm post|close)",
        "/worktrees" to "List active git worktrees (/worktree diff|merge|discard)",
        "/worktree" to "Inspect, merge, or discard a managed worktree",
        "/new" to "Start a fresh session",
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
        "/swarm" to "Show Swarm Board, post messages, or close members",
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
}
