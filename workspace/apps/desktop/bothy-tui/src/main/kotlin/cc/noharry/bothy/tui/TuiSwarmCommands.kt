package cc.noharry.bothy.tui

import cc.noharry.bothy.desktop.protocol.WorktreeDiscardResult
import cc.noharry.bothy.desktop.protocol.WorktreeIntegrateResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private suspend inline fun <T> runCancellable(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (t: Throwable) {
    Result.failure(t)
}

/** Full-screen `/swarm` and `/worktrees` / `/worktree` async command handler for [FullScreenTuiApp]. */
internal class FullScreenSwarmFlows(
    private val session: TuiClientSession,
    private val model: FullScreenTuiModel,
    private val scope: CoroutineScope,
    private val postUi: (() -> Unit) -> Unit,
    private val onLaunchTask: (displayPrompt: String, modelPrompt: String) -> Unit = { _, _ -> },
) {
    fun handleSwarmCommand(rawArg: String) {
        when (val parsed = TuiSwarmCommandParser.parseSwarm(rawArg)) {
            ParsedSwarmCommand.ToggleOrShow -> toggleAndRefreshBoard()
            is ParsedSwarmCommand.LaunchTask -> onLaunchTask("/swarm ${parsed.prompt}", buildSwarmTaskPrompt(parsed.prompt))
            is ParsedSwarmCommand.Post -> postSwarmMessage(parsed.body, parsed.directedTo)
            is ParsedSwarmCommand.Close -> closeSwarmMember(parsed.memberId, parsed.reason)
            is ParsedSwarmCommand.UsageError -> model.appendNotice(parsed.message, NoticeKind.INFO)
        }
    }

    fun handleWorktreeCommand(cmd: String, rawArg: String) {
        when (val parsed = TuiSwarmCommandParser.parseWorktree(cmd, rawArg)) {
            ParsedWorktreeCommand.ListAll -> listWorktrees()
            is ParsedWorktreeCommand.Diff -> diffWorktree(parsed.worktreeId)
            is ParsedWorktreeCommand.Merge -> integrateWorktree(parsed.worktreeId, parsed.confirm)
            is ParsedWorktreeCommand.Discard -> discardWorktree(parsed.worktreeId, parsed.confirm)
            is ParsedWorktreeCommand.UsageError -> model.appendNotice(parsed.message, NoticeKind.INFO)
        }
    }

    private fun toggleAndRefreshBoard() {
        val opened = model.toggleSwarmPanel()
        if (!opened) return
        scope.launch {
            runCancellable { session.swarmStatus() }
            runCancellable { session.swarmBoard() }
            runCancellable { session.listWorktrees() }
            postUi { model.scrollOffset = 0 }
        }
    }

    private fun postSwarmMessage(body: String, directedTo: String?) {
        scope.launch {
            runCancellable { session.swarmPost(body, directedTo) }
                .onSuccess { res ->
                    runCancellable { session.swarmBoard(sinceSeq = (res.seq - 1L).coerceAtLeast(0L)) }
                    postUi { model.appendNotice("Posted to swarm board (#${res.seq}).", NoticeKind.OK) }
                }
                .onFailure { e -> postUi { model.appendNotice("Swarm post failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun closeSwarmMember(memberId: String?, reason: String?) {
        scope.launch {
            runCancellable { session.swarmClose(memberId, reason) }
                .onSuccess { res ->
                    runCancellable { session.swarmStatus() }
                    val label = if (res.closedMemberIds.isEmpty()) "No active swarm members closed." else "Closed ${res.closedMemberIds.size} member(s)."
                    postUi { model.appendNotice(label, NoticeKind.OK) }
                }
                .onFailure { e -> postUi { model.appendNotice("Swarm close failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun listWorktrees() {
        scope.launch {
            runCancellable { session.listWorktrees() }
                .onSuccess { res ->
                    postUi {
                        model.swarmPanelOpen = false
                        model.appendInfoCard("Managed Worktrees (${res.worktrees.size})", model.swarmPanel.formatWorktreeListLines(res.worktrees))
                    }
                }
                .onFailure { e -> postUi { model.appendNotice("Worktrees error: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun diffWorktree(id: String) {
        scope.launch {
            runCancellable { session.diffWorktree(id) }
                .onSuccess { res ->
                    postUi {
                        model.swarmPanelOpen = false
                        model.appendInfoCard("Worktree Diff ($id)", model.swarmPanel.formatWorktreeDiffLines(res))
                    }
                }
                .onFailure { e -> postUi { model.appendNotice("Worktree diff failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun integrateWorktree(id: String, confirm: Boolean) {
        scope.launch {
            runCancellable { session.integrateWorktree(id, confirm) }
                .onSuccess { res -> postUi { model.appendNotice(formatIntegrateOutcome(id, res), if (res.ok) NoticeKind.OK else NoticeKind.WARN) } }
                .onFailure { e -> postUi { model.appendNotice("Worktree merge failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun discardWorktree(id: String, confirm: Boolean) {
        scope.launch {
            runCancellable { session.discardWorktree(id, confirm) }
                .onSuccess { res -> postUi { model.appendNotice(formatDiscardOutcome(id, res), if (res.ok) NoticeKind.OK else NoticeKind.WARN) } }
                .onFailure { e -> postUi { model.appendNotice("Worktree discard failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }
}

/** Line-mode `/swarm` and `/worktrees` / `/worktree` command handler for [InteractiveTuiApp]. */
internal class InteractiveSwarmCommands(
    private val session: TuiClientSession,
    private val console: TuiConsole,
    private val theme: TuiTheme,
    private val panel: FullScreenSwarmPanel,
    private val onLaunchTask: (suspend (String) -> Unit)? = null,
) {
    suspend fun handleSwarm(rawArg: String) {
        when (val parsed = TuiSwarmCommandParser.parseSwarm(rawArg)) {
            ParsedSwarmCommand.ToggleOrShow -> showSwarmSummary()
            is ParsedSwarmCommand.LaunchTask -> {
                val launch = onLaunchTask
                if (launch != null) launch(buildSwarmTaskPrompt(parsed.prompt))
                else console.printlnStyled(theme.dim("Swarm task launch is unavailable in this mode."))
            }
            is ParsedSwarmCommand.Post -> runSwarmPost(parsed.body, parsed.directedTo)
            is ParsedSwarmCommand.Close -> runSwarmClose(parsed.memberId, parsed.reason)
            is ParsedSwarmCommand.UsageError -> console.printlnStyled(theme.dim(parsed.message))
        }
    }

    suspend fun handleWorktree(cmd: String, rawArg: String) {
        when (val parsed = TuiSwarmCommandParser.parseWorktree(cmd, rawArg)) {
            ParsedWorktreeCommand.ListAll -> runListWorktrees()
            is ParsedWorktreeCommand.Diff -> runDiffWorktree(parsed.worktreeId)
            is ParsedWorktreeCommand.Merge -> runMergeWorktree(parsed.worktreeId, parsed.confirm)
            is ParsedWorktreeCommand.Discard -> runDiscardWorktree(parsed.worktreeId, parsed.confirm)
            is ParsedWorktreeCommand.UsageError -> console.printlnStyled(theme.dim(parsed.message))
        }
    }

    private suspend fun showSwarmSummary() {
        runCancellable { session.swarmStatus() }
        runCancellable { session.swarmBoard() }
        runCancellable { session.listWorktrees() }
        val lines = panel.renderSummaryCardLines(session.swarmState.snapshot(), console.terminalWidth.coerceIn(60, 96))
        lines.forEach { console.printlnStyled(it) }
    }

    private suspend fun runSwarmPost(body: String, directedTo: String?) {
        runCancellable { session.swarmPost(body, directedTo) }
            .onSuccess { res -> console.printlnStyled(theme.ok("✓ Posted to swarm board (#${res.seq}).")) }
            .onFailure { e -> console.printlnStyled(theme.err("Swarm post failed: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }

    private suspend fun runSwarmClose(memberId: String?, reason: String?) {
        runCancellable { session.swarmClose(memberId, reason) }
            .onSuccess { res -> console.printlnStyled(theme.ok("✓ Closed ${res.closedMemberIds.size} swarm member(s).")) }
            .onFailure { e -> console.printlnStyled(theme.err("Swarm close failed: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }

    private suspend fun runListWorktrees() {
        runCancellable { session.listWorktrees() }
            .onSuccess { res -> panel.formatWorktreeListLines(res.worktrees).forEach { console.printlnStyled(it) } }
            .onFailure { e -> console.printlnStyled(theme.err("Worktrees error: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }

    private suspend fun runDiffWorktree(id: String) {
        runCancellable { session.diffWorktree(id) }
            .onSuccess { res -> panel.formatWorktreeDiffLines(res).forEach { console.printlnStyled(it) } }
            .onFailure { e -> console.printlnStyled(theme.err("Worktree diff failed: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }

    private suspend fun runMergeWorktree(id: String, confirm: Boolean) {
        runCancellable { session.integrateWorktree(id, confirm) }
            .onSuccess { res ->
                val text = formatIntegrateOutcome(id, res)
                console.printlnStyled(if (res.ok) theme.ok("✓ $text") else theme.warn("! $text"))
            }
            .onFailure { e -> console.printlnStyled(theme.err("Worktree merge failed: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }

    private suspend fun runDiscardWorktree(id: String, confirm: Boolean) {
        runCancellable { session.discardWorktree(id, confirm) }
            .onSuccess { res ->
                val text = formatDiscardOutcome(id, res)
                console.printlnStyled(if (res.ok) theme.ok("✓ $text") else theme.warn("! $text"))
            }
            .onFailure { e -> console.printlnStyled(theme.err("Worktree discard failed: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }
}

internal fun buildSwarmTaskPrompt(task: String): String =
    "[Swarm Mode] You are the Swarm Coordinator (@coordinator). Do NOT implement the whole task solo:\n" +
        "1. Immediately on Turn 1, decompose the task into 2+ focused, non-overlapping specialist roles and launch them in parallel via `swarm_add` (for a single deliverable, split independent concerns such as structure/visual design vs logic/animation, or parallel specialist drafts / static review).\n" +
        "2. In each member brief, require a concise report via `post_message` mentioning `@coordinator` (omit `directed_to`; no `@all` peer chatter) and pass all user constraints verbatim.\n" +
        "3. Wait for results with `swarm_wait` (never run shell `sleep` loops, never call `await_subagent` on swarm members), inspect results via `read_board`, integrate/polish, close finished workers with `swarm_close`, and summarize.\n\n" +
        task

internal fun formatIntegrateOutcome(id: String, res: WorktreeIntegrateResult): String = when {
    res.ok -> res.message.ifBlank { "Merged worktree '$id'${res.mergedSha?.let { " → ${it.take(8)}" }.orEmpty()}." }
    res.requiresConfirmation -> "${res.message.ifBlank { "Confirmation required to merge worktree '$id'." }} Run: /worktree merge $id --confirm"
    res.conflicts.isNotEmpty() -> "${res.message.ifBlank { "Merge conflicts in '$id'." }} Conflicts: ${res.conflicts.joinToString(", ")}${if (res.preserved) " (worktree preserved)" else ""}"
    else -> res.message.ifBlank { "Failed to merge worktree '$id'." }
}

internal fun formatDiscardOutcome(id: String, res: WorktreeDiscardResult): String = when {
    res.ok -> res.message.ifBlank { "Discarded worktree '$id'." }
    res.requiresConfirmation -> "${res.message.ifBlank { "Worktree '$id' has uncommitted changes." }} Run: /worktree discard $id --confirm"
    else -> res.message.ifBlank { "Failed to discard worktree '$id'." }
}
