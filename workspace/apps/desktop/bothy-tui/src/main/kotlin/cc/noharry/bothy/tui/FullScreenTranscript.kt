package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.DesktopProcessItemDto
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.util.IdentityHashMap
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
        var revision: Long = 0L,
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
        var revision: Long = 0L,
    ) : TranscriptEntry
    data class SubagentBlock(
        val childSessionId: String,
        var label: String,
        var status: String = "RUNNING",
        val startedAtMs: Long = System.currentTimeMillis(),
        var finishedAtMs: Long? = null,
        var revision: Long = 0L,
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
    private class CachedLines(val sig: Long, val lines: List<String>)

    private val markdown = TuiMarkdown(theme)
    private var cacheWidth: Int = -1
    private var cacheDetails: Boolean = false
    private val entryLineCache = IdentityHashMap<TranscriptEntry, CachedLines>()
    private val streamBodyCache = IdentityHashMap<TranscriptEntry.AssistantBlock, StreamBodyCache>()

    private class StreamBodyCache(
        var committedChars: Int = 0,
        var inCodeFence: Boolean = false,
        val committedLines: MutableList<String> = mutableListOf(),
    )

    fun clearCache() {
        entryLineCache.clear()
        streamBodyCache.clear()
    }

    internal fun cacheSizeForTests(): Int = entryLineCache.size + streamBodyCache.size

    fun renderEntries(entries: List<TranscriptEntry>, contentWidth: Int, showDetails: Boolean = false): List<String> {
        if (cacheWidth != contentWidth || cacheDetails != showDetails) {
            clearCache(); cacheWidth = contentWidth; cacheDetails = showDetails
        }
        val lines = mutableListOf<String>()
        val activeSet = IdentityHashMap<TranscriptEntry, Boolean>(entries.size + 2)
        var idx = 0
        var prevWasFolded = false
        while (idx < entries.size) {
            val foldEnd = if (!showDetails) findFoldableToolRunEnd(entries, idx) else idx
            if (foldEnd > idx) {
                val run = entries.subList(idx, foldEnd).filterIsInstance<TranscriptEntry.ToolBlock>()
                run.forEach { activeSet[it] = true }
                lines += renderFoldedToolRun(run, contentWidth)
                idx = foldEnd
                prevWasFolded = true
                continue
            }
            val entry = entries[idx]
            activeSet[entry] = true
            val sig = entryCacheSignature(entry, idx, entries, prevWasFolded)
            val cacheable = isCacheableEntry(entry)
            val cached = if (cacheable) entryLineCache[entry]?.takeIf { it.sig == sig } else null
            val rendered = cached?.lines ?: renderSingleEntry(entry, idx, entries, contentWidth, showDetails, prevWasFolded).also {
                if (cacheable) entryLineCache[entry] = CachedLines(sig, it)
            }
            if (entry is TranscriptEntry.UserMessage && lines.isNotEmpty()) lines += ""
            if (entry is TranscriptEntry.TurnFooter && lines.isNotEmpty() && lines.last().isNotEmpty()) lines += ""
            lines.addAll(rendered)
            prevWasFolded = false
            idx++
        }
        pruneStaleCaches(activeSet)
        return lines
    }

    private fun isFoldableTool(entry: TranscriptEntry): Boolean =
        entry is TranscriptEntry.ToolBlock && entry.status == "COMPLETED" && entry.diff.isNullOrBlank()

    private fun findFoldableToolRunEnd(entries: List<TranscriptEntry>, start: Int): Int {
        if (!isFoldableTool(entries[start])) return start
        var end = start
        while (end < entries.size && isFoldableTool(entries[end])) end++
        return if (end - start >= 3) end else start
    }

    private fun renderFoldedToolRun(run: List<TranscriptEntry.ToolBlock>, contentWidth: Int): String {
        val counts = LinkedHashMap<String, Int>()
        run.forEach { tb ->
            val verb = formatSemanticToolVerb(tb.tool)
            counts[verb] = (counts[verb] ?: 0) + 1
        }
        val breakdown = counts.entries.joinToString(", ") { (verb, n) -> "$n $verb" }
        val totalMs = run.sumOf { it.durationMs ?: 0L }
        val dur = if (totalMs >= 200L) String.format(Locale.US, " · %.1fs", totalMs / 1000.0) else ""
        val summary = TuiTheme.truncatePlain("▸ Ran ${run.size} actions ($breakdown$dur)", (contentWidth - 10).coerceAtLeast(18))
        return "${theme.dim(summary)} ${theme.border("·")} ${theme.dim("ctrl+o")}"
    }

    private fun pruneStaleCaches(activeSet: IdentityHashMap<TranscriptEntry, Boolean>) {
        if (entryLineCache.size > activeSet.size) entryLineCache.keys.removeAll { it !in activeSet }
        if (streamBodyCache.isNotEmpty()) streamBodyCache.keys.removeAll { it !in activeSet }
    }

    private fun isCacheableEntry(entry: TranscriptEntry): Boolean = when (entry) {
        is TranscriptEntry.UserMessage, is TranscriptEntry.FileChange, is TranscriptEntry.TurnFooter,
        is TranscriptEntry.InfoCard, is TranscriptEntry.Notice -> true
        is TranscriptEntry.AssistantBlock -> entry.completed
        is TranscriptEntry.ToolBlock -> entry.status != "RUNNING"
        is TranscriptEntry.SubagentBlock -> entry.status != "RUNNING"
    }

    private fun entryCacheSignature(entry: TranscriptEntry, idx: Int, entries: List<TranscriptEntry>, prevWasFolded: Boolean): Long = when (entry) {
        is TranscriptEntry.ToolBlock -> {
            val prev = if (!prevWasFolded && idx > 0 && entries[idx - 1] is TranscriptEntry.ToolBlock) 1L else 0L
            val next = if (idx + 1 < entries.size && entries[idx + 1] is TranscriptEntry.ToolBlock) 2L else 0L
            ((prev or next) shl 48) xor (entry.revision shl 32) xor (entry.status.hashCode().toLong() shl 24) xor
                (entry.finalOutput?.length ?: entry.streamedOutput.length).toLong() xor
                ((entry.diff?.length ?: 0).toLong() shl 12) xor (entry.durationMs ?: 0L)
        }
        is TranscriptEntry.AssistantBlock ->
            (entry.revision shl 36) xor (entry.text.length.toLong() shl 20) xor (entry.reasoning.length.toLong() shl 8) xor
                (if (entry.completed) 1L else 0L) xor (if (entry.reasoningCompleted) 2L else 0L) xor entry.reasoningDurationMs
        is TranscriptEntry.SubagentBlock ->
            (entry.revision shl 32) xor (entry.status.hashCode().toLong() shl 16) xor entry.label.hashCode().toLong() xor (entry.finishedAtMs ?: 0L)
        else -> 1L
    }

    private fun renderSingleEntry(
        entry: TranscriptEntry,
        idx: Int,
        entries: List<TranscriptEntry>,
        contentWidth: Int,
        showDetails: Boolean,
        prevWasFolded: Boolean,
    ): List<String> {
        val out = mutableListOf<String>()
        when (entry) {
            is TranscriptEntry.UserMessage -> renderUser(out, entry, contentWidth)
            is TranscriptEntry.AssistantBlock -> renderAssistant(out, entry, contentWidth, showDetails)
            is TranscriptEntry.ToolBlock -> {
                val hasPrevTool = !prevWasFolded && idx > 0 && entries[idx - 1] is TranscriptEntry.ToolBlock
                val hasNextTool = idx + 1 < entries.size && entries[idx + 1] is TranscriptEntry.ToolBlock
                renderTool(out, entry, contentWidth, showDetails, grouped = hasPrevTool || hasNextTool, isLastInGroup = !hasNextTool)
            }
            is TranscriptEntry.SubagentBlock -> renderSubagent(out, entry, contentWidth)
            is TranscriptEntry.FileChange -> out += "${theme.accent("✎")} ${theme.bold(sanitizeTerminalText(entry.path))} ${theme.ok("+${entry.added}")}${theme.dim("/")}${theme.err("-${entry.removed}")}"
            is TranscriptEntry.TurnFooter -> renderFooter(out, entry.summary, entry.generationTokPerSec)
            is TranscriptEntry.InfoCard -> renderCard(out, entry, contentWidth)
            is TranscriptEntry.Notice -> renderNotice(out, entry, contentWidth)
        }
        return out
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
        add(kv("effort", theme.accent(formatReasoningLabel(config.reasoningEffort ?: workspace?.reasoningEffort))))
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
        add("  ${theme.accent("Ctrl+B".padEnd(18))} ${theme.subtle("Toggle Agents / Swarm Board directly")}")
        add("  ${theme.accent("Tab".padEnd(18))} ${theme.subtle("Cycle Main, active child agents, and Swarm Board (when input empty)")}")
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
        if (entry.text.isEmpty()) return
        if (entry.completed) {
            streamBodyCache.remove(entry)
            markdown.renderBlock(entry.text.toString()).split('\n').forEach { line -> lines.addAll(wrapStyled(line, contentWidth)) }
            return
        }
        renderStreamingAssistantBody(lines, entry, contentWidth)
    }

    private fun renderStreamingAssistantBody(lines: MutableList<String>, entry: TranscriptEntry.AssistantBlock, contentWidth: Int) {
        val full = entry.text.toString()
        val state = streamBodyCache.getOrPut(entry) { StreamBodyCache() }
        if (full.length < state.committedChars) {
            state.committedChars = 0; state.inCodeFence = false; state.committedLines.clear()
        }
        val lastNl = full.lastIndexOf('\n')
        if (lastNl >= state.committedChars) {
            val deltaComplete = full.substring(state.committedChars, lastNl)
            val (rendered, nextFence) = markdown.renderIncrementalLines(deltaComplete, state.inCodeFence)
            rendered.forEach { line -> state.committedLines.addAll(wrapStyled(line, contentWidth)) }
            state.inCodeFence = nextFence
            state.committedChars = lastNl + 1
        }
        lines.addAll(state.committedLines)
        if (state.committedChars <= full.length) {
            val tail = full.substring(state.committedChars)
            val (tailLines, _) = markdown.renderIncrementalLines(tail, state.inCodeFence)
            tailLines.forEach { line -> lines.addAll(wrapStyled(line, contentWidth)) }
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
        val clean = sanitizeTerminalText(reasoning)
        if (!showDetails) {
            if (!completed) return
            val lineCount = wrapPlain(clean, (contentWidth - 3).coerceAtLeast(16)).size
            val lineLabel = if (lineCount == 1) "1 line" else "$lineCount lines"
            val durSuffix = if (durationMs >= 200L) String.format(Locale.US, " · %.1fs", durationMs / 1000.0) else ""
            val summary = TuiTheme.truncatePlain("▸ Thought ($lineLabel$durSuffix)", (contentWidth - 10).coerceAtLeast(16))
            lines += "${theme.dim(summary)} ${theme.border("·")} ${theme.dim("ctrl+o")}"
            return
        }
        val expanded = wrapPlain("thinking: $clean", (contentWidth - 2).coerceAtLeast(16))
        expanded.forEachIndexed { idx, seg ->
            if (idx == 0 && seg.startsWith("thinking: ")) {
                lines += "${theme.border("┊ ")}${theme.italicDim("thinking: ")}${theme.italicDim(seg.removePrefix("thinking: "))}"
            } else {
                lines += "${theme.border("┊ ")}${theme.italicDim(seg)}"
            }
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
            "MISSING_RESULT" -> theme.warn("!") to theme.warn(String.format(Locale.US, "missing result · %.1fs", secs))
            "FAILED" -> theme.err("✗") to theme.err(String.format(Locale.US, "failed · %.1fs", secs))
            "INTERRUPTED" -> theme.warn("·") to theme.warn(String.format(Locale.US, "interrupted · %.1fs", secs))
            "CANCELLED" -> theme.dim("×") to theme.dim(String.format(Locale.US, "cancelled · %.1fs", secs))
            else -> theme.ok("✓") to theme.ok(String.format(Locale.US, "reported · %.1fs", secs))
        }
        val label = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(entry.label)), (contentWidth - 32).coerceAtLeast(14))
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
        "swarm_wait", "wait_for_updates" -> "Wait"
        "await_subagent", "await_results" -> "Await"
        "report_and_park" -> "Report"
        "post_message" -> "Post"
        "read_board" -> "Board"
        "swarm_status" -> "Swarm"
        "swarm_close", "close_subagent" -> "Close"
        "update_todo" -> "Todo"
        "board_task_create", "board_task_claim", "board_task_update" -> "Task"
        else -> sanitizeTerminalText(rawTool)
    }

    private fun renderFooter(lines: MutableList<String>, s: TuiTurnSummary, generationTokPerSec: Double? = null) {
        if (lines.isNotEmpty() && lines.last().isNotEmpty()) lines += ""
        val dur = formatDuration(s.durationMs)
        val cache = String.format(Locale.US, "%.1f%%", s.usage.cacheHitRatePercent())
        val inTok = TuiTheme.formatTokens(s.usage.inputTokens)
        val outTok = TuiTheme.formatTokens(s.usage.outputTokens)
        val rate = generationTokPerSec?.takeIf { it > 0.0 } ?: if (s.usage.outputTokens > 0 && s.durationMs > 0L) {
            s.usage.outputTokens * 1000.0 / s.durationMs.toDouble()
        } else null
        val speed = rate?.let { String.format(Locale.US, " · %.1f tok/s", it) }.orEmpty()
        val tools = if (s.toolCallCount == 1) "1 tool" else "${s.toolCallCount} tools"
        val icon = if (s.succeeded) theme.ok("✓") else theme.err("✗")
        val statusLabel = sanitizeTerminalText(s.status.name.lowercase().replaceFirstChar { it.uppercase() })
        lines += "$icon ${theme.dim("$statusLabel · $dur$speed · $tools · $inTok in · $outTok out · $cache cache")}"
        lines += ""
    }

    private fun formatDuration(durationMs: Long): String {
        val totalSec = durationMs.coerceAtLeast(0L) / 1000.0
        if (totalSec < 60.0) return String.format(Locale.US, "%.1fs", totalSec)
        val whole = durationMs / 1000L
        return String.format(Locale.US, "%dm %02ds", whole / 60L, whole % 60L)
    }

    private fun renderCard(lines: MutableList<String>, entry: TranscriptEntry.InfoCard, contentWidth: Int) {
        val cardW = contentWidth.coerceAtLeast(46)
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
