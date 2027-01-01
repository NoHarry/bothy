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
    private val onLaunchSwarm: (task: String) -> Unit = {},
) {
    fun handleSwarmCommand(rawArg: String) {
        when (val parsed = TuiSwarmCommandParser.parseSwarm(rawArg)) {
            ParsedSwarmCommand.ToggleOrShow -> toggleAndRefreshBoard()
            is ParsedSwarmCommand.LaunchTask -> onLaunchSwarm(parsed.prompt)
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
        model.swarmPanelWarning = null
        scope.launch {
            val errors = mutableListOf<String>()
            runCancellable { session.swarmStatus() }.onFailure { errors += "status: ${it.message ?: it::class.simpleName}" }
            runCancellable { session.swarmBoard() }.onFailure { errors += "board: ${it.message ?: it::class.simpleName}" }
            runCancellable { session.listAssignments() }.onFailure { errors += "assignments: ${it.message ?: it::class.simpleName}" }
            runCancellable { session.listWorktrees() }.onFailure { errors += "worktrees: ${it.message ?: it::class.simpleName}" }
            val syncedAssignments = session.swarmState.snapshot().assignments
            postUi {
                model.syncOneShotAssignments(syncedAssignments)
                if (errors.isNotEmpty()) {
                    val summary = "Swarm refresh error (${errors.joinToString("; ")})"
                    model.swarmPanelWarning = summary
                    model.appendNotice(summary, NoticeKind.WARN)
                } else {
                    model.swarmPanelWarning = null
                }
            }
        }
    }

    internal fun postSwarmMessage(body: String, directedTo: String?) {
        scope.launch {
            runCancellable { session.swarmPost(body, directedTo) }
                .onSuccess { res ->
                    val refreshErr = runCancellable { session.swarmBoard(sinceSeq = (res.seq - 1L).coerceAtLeast(0L)) }.exceptionOrNull()
                    postUi {
                        model.appendNotice("Posted to swarm board (#${res.seq}).", NoticeKind.OK)
                        if (refreshErr != null) {
                            model.appendNotice("Swarm board refresh failed: ${refreshErr.message ?: refreshErr::class.simpleName}", NoticeKind.WARN)
                        }
                    }
                }
                .onFailure { e -> postUi { model.appendNotice("Swarm post failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun closeSwarmMember(memberId: String?, reason: String?) {
        scope.launch {
            runCancellable { session.swarmClose(memberId, reason) }
                .onSuccess { res ->
                    val statusErr = runCancellable { session.swarmStatus() }.exceptionOrNull()
                    runCancellable { session.listAssignments() }
                    val label = if (res.closedMemberIds.isEmpty()) "No active swarm members closed." else "Closed ${res.closedMemberIds.size} member(s)."
                    postUi {
                        model.appendNotice(label, NoticeKind.OK)
                        if (statusErr != null) {
                            model.appendNotice("Swarm status refresh failed: ${statusErr.message ?: statusErr::class.simpleName}", NoticeKind.WARN)
                        }
                    }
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
    private val onLaunchSwarm: (suspend (String) -> Unit)? = null,
) {
    suspend fun handleSwarm(rawArg: String) {
        when (val parsed = TuiSwarmCommandParser.parseSwarm(rawArg)) {
            ParsedSwarmCommand.ToggleOrShow -> showSwarmSummary()
            is ParsedSwarmCommand.LaunchTask -> {
                val launch = onLaunchSwarm
                if (launch != null) launch(parsed.prompt)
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

    internal suspend fun runSwarmPost(body: String, directedTo: String?) {
        runCancellable { session.swarmPost(body, directedTo) }
            .onSuccess { res -> console.printlnStyled(theme.ok("✓ Posted to swarm board (#${res.seq}).")) }
            .onFailure { e -> console.printlnStyled(theme.err("Swarm post failed: ${sanitizeTerminalText(e.message.orEmpty())}")) }
    }

    private suspend fun showSwarmSummary() {
        val errors = mutableListOf<String>()
        runCancellable { session.swarmStatus() }.onFailure { errors += "status: ${it.message ?: it::class.simpleName}" }
        runCancellable { session.swarmBoard() }.onFailure { errors += "board: ${it.message ?: it::class.simpleName}" }
        runCancellable { session.listAssignments() }.onFailure { errors += "assignments: ${it.message ?: it::class.simpleName}" }
        runCancellable { session.listWorktrees() }.onFailure { errors += "worktrees: ${it.message ?: it::class.simpleName}" }
        if (errors.isNotEmpty()) {
            console.printlnStyled(theme.warn("! Swarm refresh warning: ${sanitizeTerminalText(errors.joinToString("; "))}"))
        }
        val lines = panel.renderSummaryCardLines(session.swarmState.snapshot(), console.terminalWidth.coerceIn(60, 96))
        lines.forEach { console.printlnStyled(it) }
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
