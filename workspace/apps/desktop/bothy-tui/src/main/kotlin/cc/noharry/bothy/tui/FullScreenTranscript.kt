package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.DesktopProcessItemDto
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.util.Locale

internal enum class NoticeKind { OK, WARN, ERROR, INFO }

internal sealed interface TranscriptEntry {
    data class UserMessage(val text: String) : TranscriptEntry
    data class AssistantBlock(
        val itemId: String,
        val reasoning: StringBuilder = StringBuilder(),
        val text: StringBuilder = StringBuilder(),
        var streamed: Boolean = false,
        var completed: Boolean = false,
        var reasoningCompleted: Boolean = false,
        var reasoningStartedAtMs: Long = 0L,
        var reasoningDurationMs: Long = 0L,
    ) : TranscriptEntry
    data class ToolBlock(
        val itemId: String,
        val tool: String,
        val argsPreview: String,
        var status: String = "RUNNING",
        val streamedOutput: StringBuilder = StringBuilder(),
        var finalOutput: String? = null,
        var diff: String? = null,
        val startedAtMs: Long = System.currentTimeMillis(),
        var durationMs: Long? = null,
    ) : TranscriptEntry
    data class SubagentBlock(
        val childSessionId: String,
        var label: String,
        var status: String = "RUNNING",
        val startedAtMs: Long = System.currentTimeMillis(),
        var finishedAtMs: Long? = null,
    ) : TranscriptEntry
    data class FileChange(val path: String, val added: Int, val removed: Int) : TranscriptEntry
    data class TurnFooter(val summary: TuiTurnSummary, val generationTokPerSec: Double? = null) : TranscriptEntry
    data class InfoCard(val title: String, val lines: List<String>) : TranscriptEntry
    data class Notice(val text: String, val kind: NoticeKind) : TranscriptEntry
}

/** Transcript renderer and info-card builder for [FullScreenTuiModel]. */
internal class FullScreenTranscriptRenderer(
    private val theme: TuiTheme,
    private val redactor: TuiRedactor,
) {
    private val markdown = TuiMarkdown(theme)

    fun renderEntries(entries: List<TranscriptEntry>, contentWidth: Int, showDetails: Boolean = false): List<String> {
        val lines = mutableListOf<String>()
        var idx = 0
        while (idx < entries.size) {
            when (val entry = entries[idx]) {
                is TranscriptEntry.UserMessage -> renderUser(lines, entry, contentWidth)
                is TranscriptEntry.AssistantBlock -> renderAssistant(lines, entry, contentWidth, showDetails)
                is TranscriptEntry.ToolBlock -> {
                    val hasPrevTool = idx > 0 && entries[idx - 1] is TranscriptEntry.ToolBlock
                    val hasNextTool = idx + 1 < entries.size && entries[idx + 1] is TranscriptEntry.ToolBlock
                    renderTool(lines, entry, contentWidth, showDetails, grouped = hasPrevTool || hasNextTool, isLastInGroup = !hasNextTool)
                }
                is TranscriptEntry.SubagentBlock -> renderSubagent(lines, entry, contentWidth)
                is TranscriptEntry.FileChange -> lines += "${theme.accent("✎")} ${theme.bold(sanitizeTerminalText(entry.path))} ${theme.ok("+${entry.added}")}${theme.dim("/")}${theme.err("-${entry.removed}")}"
                is TranscriptEntry.TurnFooter -> renderFooter(lines, entry.summary, entry.generationTokPerSec)
                is TranscriptEntry.InfoCard -> renderCard(lines, entry, contentWidth)
                is TranscriptEntry.Notice -> renderNotice(lines, entry, contentWidth)
            }
            idx++
        }
        return lines
    }

    fun buildConfigCardLines(config: ConfigSnapshotDto, workspace: WorkspaceStatusResult?): List<String> = buildList {
        val ready = config.model.isNotBlank() && (config.hasApiKey || isLocalOrMock(config))
        val badge = if (ready) theme.ok("● ready") else theme.warn("○ not ready")
        val auth = if (config.hasApiKey) "configured" else if (isLocalOrMock(config)) "local" else "none"
        val modelLabel = TuiConfigCommands.formatModelDisplay(config.providerId, config.model, config.baseUrl)
        add(kv("model", "${theme.accentBold(sanitizeTerminalText(modelLabel))}  $badge"))
        add(kv("auth", theme.subtle(auth)))
        add(kv("wire api", theme.subtle(sanitizeTerminalText(config.wire.ifBlank { "default" }))))
        if (config.baseUrl.isNotBlank()) add(kv("baseURL", theme.subtle(sanitizeTerminalText(redactor.clean(config.baseUrl)))))
        add(kv("reasoning", theme.accent(formatReasoningLabel(config.reasoningEffort ?: workspace?.reasoningEffort))))
        val sandboxPart = if (config.sandboxMode == SandboxMode.STRICT) " · sandbox=strict" else ""
        add(kv("runtime", theme.subtle("approval=${config.approvalMode.wireLabel()}$sandboxPart · shell=${config.shellEnabled} · edit=${config.fileEditEnabled}")))
        workspace?.storageDir?.takeIf { it.isNotBlank() }?.let { add(kv("storage", theme.dim(sanitizeTerminalText(it)))) }
        workspace?.mcpServerIds?.takeIf { it.isNotEmpty() }?.let { add(kv("mcp", theme.subtle(sanitizeTerminalText(it.joinToString(", "))))) }
    }

    fun buildUsageCardLines(usage: UsageDto): List<String> {
        val hit = String.format(Locale.US, "%.1f%%", usage.cacheHitRatePercent())
        return listOf(
            kv("input", theme.bold(TuiTheme.formatTokens(usage.inputTokens)) + theme.dim(" (${usage.inputTokens})")),
            kv("output", theme.bold(TuiTheme.formatTokens(usage.outputTokens)) + theme.dim(" (${usage.outputTokens})")),
            kv("reasoning", theme.subtle(formatReasoningUsage(usage))),
            kv("cache read", theme.ok(TuiTheme.formatTokens(usage.cacheReadTokens)) + theme.dim(" (hit $hit)")),
            kv("cache write", theme.subtle(TuiTheme.formatTokens(usage.cacheWriteTokens))),
        )
    }

    fun buildSessionsCardLines(page: SessionPageDto, activeSessionId: String): List<String> {
        if (page.items.isEmpty()) return listOf(theme.dim(if (page.partial) "Loading sessions (partial)…" else "No saved sessions."))
        return page.items.take(15).map { s ->
            val mark = if (s.sessionId == activeSessionId) theme.accent("★") else theme.dim("·")
            val shortId = sanitizeTerminalText(s.sessionId.take(8))
            val title = TuiTheme.truncatePlain(sanitizeTerminalText(s.title?.takeIf { it.isNotBlank() } ?: "new chat"), 42)
            "$mark ${theme.bold(title)}  ${theme.dim("[${sanitizeTerminalText(s.status.name)} · $shortId]")}"
        } + if (page.partial) listOf(theme.warn("  … partial list (more sessions available)")) else emptyList()
    }

    fun buildCheckpointsCardLines(checkpoints: List<CheckpointSummaryDto>): List<String> {
        if (checkpoints.isEmpty()) return listOf(theme.dim("No workspace checkpoints recorded."))
        return checkpoints.take(15).map { cp ->
            val tag = if (cp.undone) theme.dim("[undone]") else theme.ok("[active]")
            val files = cp.files.take(3).joinToString(", ") + if (cp.files.size > 3) " +${cp.files.size - 3}" else ""
            "  ${theme.bold(sanitizeTerminalText(cp.turnId.take(12)))}  $tag  ${theme.subtle(sanitizeTerminalText(files.ifBlank { "(no files)" }))}"
        }
    }

    fun buildTasksCardLines(processes: List<DesktopProcessItemDto>): List<String> {
        if (processes.isEmpty()) return listOf(theme.dim("No background shell processes."))
        val rows = processes.take(20).map { p ->
            val running = p.status.equals("RUNNING", ignoreCase = true)
            val badge = when {
                running -> theme.accent("● running")
                p.exitCode == 0 -> theme.ok("✓ exit 0")
                p.exitCode != null -> theme.err("✗ exit ${p.exitCode}")
                else -> theme.dim(sanitizeTerminalText(p.status.lowercase()))
            }
            val secs = String.format(Locale.US, "%.1fs", (p.elapsedMs.coerceAtLeast(0L)) / 1000.0)
            val cmd = TuiTheme.truncatePlain(sanitizeTerminalText(p.command.replace('\n', ' ')), 44)
            "  ${theme.bold(sanitizeTerminalText(p.processId.take(12)))}  $badge  ${theme.dim(secs)}  ${theme.subtle(cmd)}"
        }
        val anyRunning = processes.any { it.status.equals("RUNNING", ignoreCase = true) }
        return if (anyRunning) rows + listOf("", theme.dim("Use /tasks kill <id> to stop a running process.")) else rows
    }

    fun buildSkillsCardLines(skills: List<DesktopSkillItemDto>): List<String> {
        if (skills.isEmpty()) {
            return listOf(theme.dim("No skills discovered. Add SKILL.md under .agents/skills, .claude/skills, .bothy/skills, or ~/.agents/skills."))
        }
        val rows = skills.take(30).map { s ->
            val scopeTag = if (s.scope == "workspace") theme.ok("[workspace]") else theme.info("[global]")
            val cmd = theme.accent("/${sanitizeTerminalText(s.name)}".padEnd(18))
            val desc = TuiTheme.truncatePlain(sanitizeTerminalText(s.description), 48)
            "  $cmd $scopeTag ${theme.subtle(desc)}"
        }
        return rows + listOf("", theme.dim("Invoke with /<skill-name> [args], or run /reload-skills to rescan disk."))
    }

    fun buildHelpCardLines(slashCommands: List<Pair<String, String>>): List<String> = buildList {
        add(theme.dim("Keys"))
        add("  ${theme.accent("/".padEnd(18))} ${theme.subtle("Instant slash-command popup (↑↓ select · Tab complete · Enter run)")}")
        add("  ${theme.accent("@".padEnd(18))} ${theme.subtle("Fuzzy workspace file autocomplete (↑↓ select · Tab/Enter insert)")}")
        add("  ${theme.accent("Shift/Alt+Enter".padEnd(18))} ${theme.subtle("Insert newline in composer (or Ctrl+J / verbatim paste)")}")
        add("  ${theme.accent("Ctrl+O".padEnd(18))} ${theme.subtle("Toggle expanded thinking & tool output details")}")
        add("  ${theme.accent("Tab".padEnd(18))} ${theme.subtle("Switch between Chat and Agents / Swarm view (when input empty)")}")
        add("  ${theme.accent("Wheel / PgUp/PgDn".padEnd(18))} ${theme.subtle("Scroll conversation viewport")}")
        add("  ${theme.accent("Mouse drag".padEnd(18))} ${theme.subtle("Select text and auto-copy to clipboard")}")
        add("  ${theme.accent("Esc / Ctrl+C".padEnd(18))} ${theme.subtle("Close popup / interrupt active turn / quit when idle")}")
        add("")
        add(theme.dim("Slash Commands"))
        slashCommands.forEach { (cmd, desc) -> add("  ${theme.accent(cmd.padEnd(18))} ${theme.subtle(desc)}") }
    }

    private fun renderUser(lines: MutableList<String>, entry: TranscriptEntry.UserMessage, contentWidth: Int) {
        if (lines.isNotEmpty()) lines += ""
        val inner = (contentWidth - 4).coerceAtLeast(16)
        wrapPlain(sanitizeTerminalText(entry.text).replace("\t", "  "), inner).forEachIndexed { idx, seg ->
            val prefix = if (idx == 0) " ❯ " else "   "
            val rawLine = "$prefix$seg"
            val pad = (contentWidth - TuiTheme.displayWidth(rawLine)).coerceAtLeast(1)
            lines += theme.userBar("$rawLine${" ".repeat(pad)}")
        }
        lines += ""
    }

    private fun renderAssistant(lines: MutableList<String>, entry: TranscriptEntry.AssistantBlock, contentWidth: Int, showDetails: Boolean) {
        val reasoning = entry.reasoning.toString().trim()
        if (reasoning.isNotEmpty()) {
            renderThinkingBlock(lines, reasoning, entry.reasoningCompleted || entry.completed || entry.text.isNotEmpty(), entry.reasoningDurationMs, contentWidth, showDetails)
        }
        val body = entry.text.toString()
        if (body.isNotEmpty()) {
            markdown.renderBlock(body).split('\n').forEach { line -> lines.addAll(wrapStyled(line, contentWidth)) }
        }
    }

    private fun renderThinkingBlock(
        lines: MutableList<String>,
        reasoning: String,
        completed: Boolean,
        durationMs: Long,
        contentWidth: Int,
        showDetails: Boolean,
    ) {
        val wrapped = wrapPlain(sanitizeTerminalText(reasoning), (contentWidth - 3).coerceAtLeast(16))
        if (!showDetails) {
            if (!completed) return
            val durSuffix = if (durationMs >= 200L) String.format(Locale.US, " · %.1fs", durationMs / 1000.0) else ""
            val summary = TuiTheme.truncatePlain("▸ Thought (${wrapped.size} lines$durSuffix)", (contentWidth - 10).coerceAtLeast(16))
            lines += "${theme.dim(summary)} ${theme.border("·")} ${theme.dim("ctrl+o")}"
            return
        }
        wrapped.forEachIndexed { idx, seg ->
            val prefix = if (idx == 0) "${theme.border("┊ ")}${theme.italicDim("thinking: ")}" else theme.border("┊ ")
            lines += prefix + theme.italicDim(seg)
        }
        lines += ""
    }

    private fun renderTool(
        lines: MutableList<String>,
        entry: TranscriptEntry.ToolBlock,
        contentWidth: Int,
        showDetails: Boolean,
        grouped: Boolean,
        isLastInGroup: Boolean,
    ) {
        val branch = if (grouped) theme.border(if (isLastInGroup) "└─ " else "├─ ") else ""
        val icon = when (entry.status) { "RUNNING" -> theme.accent("◦"); "COMPLETED" -> theme.ok("✓"); else -> theme.warn("·") }
        val verb = formatSemanticToolVerb(entry.tool)
        val dur = entry.durationMs?.takeIf { it >= 100L }?.let { " " + theme.dim(String.format(Locale.US, "%.1fs", it / 1000.0)) }.orEmpty()
        val cleanArgs = sanitizeTerminalText(entry.argsPreview.replace('\r', ' ').replace('\n', ' '))
        val argClip = TuiTheme.truncatePlain(cleanArgs, (contentWidth - verb.length - (if (grouped) 18 else 14)).coerceAtLeast(12))
        val suffix = if (entry.status != "RUNNING" && entry.status != "COMPLETED") " ${theme.dim("(${entry.status.lowercase()})")}" else ""
        lines += "$branch$icon ${theme.subtle(verb)} ${theme.dim(argClip)}$dur$suffix"
        renderToolPayload(lines, entry, contentWidth, showDetails, if (grouped) "   " else "  ")
    }

    private fun renderToolPayload(
        lines: MutableList<String>,
        entry: TranscriptEntry.ToolBlock,
        contentWidth: Int,
        showDetails: Boolean,
        pad: String,
    ) {
        val diff = entry.diff
        if (!diff.isNullOrBlank()) {
            val maxDiffLines = if (showDetails) 40 else 12
            diff.lineSequence().take(maxDiffLines).forEach { raw ->
                val d = TuiTheme.truncatePlain(sanitizeTerminalText(raw), (contentWidth - pad.length - 3).coerceAtLeast(16))
                val styled = when {
                    d.startsWith("+++") || d.startsWith("---") -> theme.dim(d)
                    d.startsWith("@@") -> theme.info(d)
                    d.startsWith("+") -> theme.ok(d)
                    d.startsWith("-") -> theme.err(d)
                    else -> theme.subtle(d)
                }
                lines += "$pad${theme.border("│")} $styled"
            }
            return
        }
        val out = (entry.finalOutput ?: entry.streamedOutput.toString()).trim()
        if (showDetails && out.isNotEmpty()) {
            val brief = TuiTheme.truncatePlain(sanitizeTerminalText(out.replace(Regex("\\s+"), " ")), (contentWidth - pad.length - 3).coerceAtLeast(16))
            lines += "$pad${theme.border("└")} ${theme.dim(brief)}"
        }
    }

    private fun renderSubagent(lines: MutableList<String>, entry: TranscriptEntry.SubagentBlock, contentWidth: Int) {
        val secs = (((entry.finishedAtMs ?: System.currentTimeMillis()) - entry.startedAtMs).coerceAtLeast(0L)) / 1000.0
        val (icon, stateText) = when (entry.status) {
            "RUNNING" -> theme.accent("◇") to theme.accent(String.format(Locale.US, "running · %.1fs", secs))
            "FAILED" -> theme.err("✗") to theme.err(String.format(Locale.US, "failed · %.1fs", secs))
            "INTERRUPTED" -> theme.warn("·") to theme.warn(String.format(Locale.US, "interrupted · %.1fs", secs))
            else -> theme.ok("✓") to theme.ok(String.format(Locale.US, "done · %.1fs", secs))
        }
        val label = TuiTheme.truncatePlain(sanitizeTerminalText(entry.label), (contentWidth - 32).coerceAtLeast(14))
        val idTag = theme.dim(sanitizeTerminalText(entry.childSessionId.take(8)))
        lines += "$icon ${theme.bold("Subagent")} ${theme.subtle(label)}  ${theme.border("[")}$stateText${theme.border("]")}  $idTag"
    }

    private fun formatSemanticToolVerb(rawTool: String): String = when (rawTool.substringAfterLast("__").lowercase()) {
        "read_file", "view_file" -> "Read"
        "write_file", "create_file" -> "Write"
        "edit_file", "apply_patch", "patch_file", "replace_in_file" -> "Edit"
        "exec_command", "run_command", "shell", "bash" -> "Run"
        "grep", "search", "find_files", "glob" -> "Search"
        "list_dir", "list_files" -> "List"
        "kill_process", "terminate_process" -> "Stop"
        "swarm_add", "spawn_subagent" -> "Spawn"
        "swarm_wait" -> "Wait"
        "await_subagent" -> "Await"
        "post_message" -> "Post"
        "read_board" -> "Board"
        "swarm_status" -> "Swarm"
        "swarm_close", "close_subagent" -> "Close"
        "update_todo" -> "Todo"
        "board_task_create", "board_task_claim", "board_task_update" -> "Task"
        else -> sanitizeTerminalText(rawTool)
    }

    private fun renderFooter(lines: MutableList<String>, s: TuiTurnSummary, generationTokPerSec: Double? = null) {
        val secs = String.format(Locale.US, "%.1fs", s.durationMs / 1000.0)
        val cache = String.format(Locale.US, "%.1f%%", s.usage.cacheHitRatePercent())
        val inTok = TuiTheme.formatTokens(s.usage.inputTokens)
        val outTok = TuiTheme.formatTokens(s.usage.outputTokens)
        val rate = generationTokPerSec?.takeIf { it > 0.0 } ?: if (s.usage.outputTokens > 0 && s.durationMs > 0L) {
            s.usage.outputTokens * 1000.0 / s.durationMs.toDouble()
        } else null
        val speed = rate?.let { String.format(Locale.US, " · %.1f tok/s", it) }.orEmpty()
        val icon = if (s.succeeded) theme.ok("✓") else theme.err("✗")
        lines += "$icon ${theme.dim("${sanitizeTerminalText(s.status.name)} · $secs$speed · tools=${s.toolCallCount} · in=$inTok · out=$outTok · cache=$cache")}"
        lines += ""
    }

    private fun renderCard(lines: MutableList<String>, entry: TranscriptEntry.InfoCard, contentWidth: Int) {
        val cardW = contentWidth.coerceIn(46, 98)
        val clipped = entry.lines.map { line ->
            if (TuiTheme.visibleWidth(line) > cardW - 4) TuiTheme.truncatePlain(TuiTheme.stripAnsi(line), cardW - 4) else line
        }
        lines.addAll(theme.box(title = entry.title, lines = clipped, width = cardW))
        lines += ""
    }

    private fun renderNotice(lines: MutableList<String>, entry: TranscriptEntry.Notice, contentWidth: Int) {
        val (icon, styleFn) = when (entry.kind) {
            NoticeKind.OK -> theme.ok("✓") to { s: String -> theme.ok(s) }
            NoticeKind.WARN -> theme.warn("!") to { s: String -> theme.warn(s) }
            NoticeKind.ERROR -> theme.err("✗") to { s: String -> theme.err(s) }
            NoticeKind.INFO -> theme.dim("·") to { s: String -> theme.subtle(s) }
        }
        wrapPlain(sanitizeTerminalText(entry.text), (contentWidth - 3).coerceAtLeast(16)).forEachIndexed { idx, seg ->
            lines += if (idx == 0) "$icon ${styleFn(seg)}" else "  ${styleFn(seg)}"
        }
    }

    private fun wrapStyled(styledLine: String, maxCols: Int): List<String> = TuiWordWrap.wrapStyled(styledLine, maxCols)

    private fun wrapPlain(text: String, maxCols: Int): List<String> = TuiWordWrap.wrapPlain(text, maxCols)

    private fun kv(label: String, value: String): String = "${theme.dim(label.padEnd(10))} $value"

    companion object {
        fun formatReasoningLabel(raw: String?): String = when (raw?.trim()?.lowercase()) {
            null, "", "default", "auto" -> "auto"
            "none", "off" -> "off"
            else -> raw.trim().lowercase()
        }
    }
}
