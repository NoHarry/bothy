package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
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
    ) : TranscriptEntry
    data class ToolBlock(
        val itemId: String,
        val tool: String,
        val argsPreview: String,
        var status: String = "RUNNING",
        val streamedOutput: StringBuilder = StringBuilder(),
        var finalOutput: String? = null,
        var diff: String? = null,
    ) : TranscriptEntry
    data class FileChange(val path: String, val added: Int, val removed: Int) : TranscriptEntry
    data class TurnFooter(val summary: TuiTurnSummary) : TranscriptEntry
    data class InfoCard(val title: String, val lines: List<String>) : TranscriptEntry
    data class Notice(val text: String, val kind: NoticeKind) : TranscriptEntry
}

/** Transcript renderer and info-card builder for [FullScreenTuiModel]. */
internal class FullScreenTranscriptRenderer(
    private val theme: TuiTheme,
    private val redactor: TuiRedactor,
) {
    private val markdown = TuiMarkdown(theme)

    fun renderEntries(entries: List<TranscriptEntry>, contentWidth: Int): List<String> {
        val lines = mutableListOf<String>()
        for (entry in entries) {
            when (entry) {
                is TranscriptEntry.UserMessage -> renderUser(lines, entry, contentWidth)
                is TranscriptEntry.AssistantBlock -> renderAssistant(lines, entry, contentWidth)
                is TranscriptEntry.ToolBlock -> renderTool(lines, entry, contentWidth)
                is TranscriptEntry.FileChange -> lines += "${theme.accent("✎")} ${theme.bold(sanitizeTerminalText(entry.path))} ${theme.ok("+${entry.added}")}${theme.dim("/")}${theme.err("-${entry.removed}")}"
                is TranscriptEntry.TurnFooter -> renderFooter(lines, entry.summary)
                is TranscriptEntry.InfoCard -> renderCard(lines, entry, contentWidth)
                is TranscriptEntry.Notice -> renderNotice(lines, entry, contentWidth)
            }
        }
        return lines
    }

    fun buildConfigCardLines(config: ConfigSnapshotDto, workspace: WorkspaceStatusResult?): List<String> = buildList {
        val ready = config.model.isNotBlank() && (config.hasApiKey || isLocalOrMock(config))
        val badge = if (ready) theme.ok("● ready") else theme.warn("○ not ready")
        val auth = if (config.hasApiKey) "configured" else if (isLocalOrMock(config)) "local" else "none"
        add(kv("model", "${theme.accentBold(sanitizeTerminalText("${config.providerId}/${config.model}"))}  $badge"))
        add(kv("auth", theme.subtle(auth)))
        add(kv("wire api", theme.subtle(sanitizeTerminalText(config.wire.ifBlank { "default" }))))
        if (config.baseUrl.isNotBlank()) add(kv("baseURL", theme.subtle(sanitizeTerminalText(redactor.clean(config.baseUrl)))))
        add(kv("reasoning", theme.accent(formatReasoningLabel(config.reasoningEffort ?: workspace?.reasoningEffort))))
        add(kv("runtime", theme.subtle("approval=${config.approvalMode.wireLabel()} · sandbox=${config.sandboxMode.name.lowercase()} · shell=${config.shellEnabled} · edit=${config.fileEditEnabled}")))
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

    fun buildHelpCardLines(slashCommands: List<Pair<String, String>>): List<String> = buildList {
        add(theme.dim("Keys"))
        add("  ${theme.accent("/".padEnd(18))} ${theme.subtle("Instant slash-command popup (↑↓ select · Tab complete · Enter run)")}")
        add("  ${theme.accent("Wheel / PgUp/PgDn".padEnd(18))} ${theme.subtle("Scroll conversation viewport")}")
        add("  ${theme.accent("Esc / Ctrl+C".padEnd(18))} ${theme.subtle("Close popup / interrupt active turn / quit when idle")}")
        add("")
        add(theme.dim("Slash Commands"))
        slashCommands.forEach { (cmd, desc) -> add("  ${theme.accent(cmd.padEnd(18))} ${theme.subtle(desc)}") }
    }

    private fun renderUser(lines: MutableList<String>, entry: TranscriptEntry.UserMessage, contentWidth: Int) {
        if (lines.isNotEmpty()) lines += ""
        wrapPlain(sanitizeTerminalText(entry.text), (contentWidth - 3).coerceAtLeast(16)).forEachIndexed { idx, seg ->
            val gutter = if (idx == 0) theme.accentBold("┃ ") else theme.border("┃ ")
            lines += gutter + theme.bold(seg)
        }
        lines += ""
    }

    private fun renderAssistant(lines: MutableList<String>, entry: TranscriptEntry.AssistantBlock, contentWidth: Int) {
        val reasoning = entry.reasoning.toString().trim()
        if (reasoning.isNotEmpty()) {
            wrapPlain(sanitizeTerminalText(reasoning), (contentWidth - 3).coerceAtLeast(16)).forEachIndexed { idx, seg ->
                val prefix = if (idx == 0) "${theme.border("┊ ")}${theme.italicDim("thinking: ")}" else theme.border("┊ ")
                lines += prefix + theme.italicDim(seg)
            }
            lines += ""
        }
        val body = entry.text.toString()
        if (body.isNotEmpty()) {
            markdown.renderBlock(body).split('\n').forEach { line -> lines.addAll(wrapStyled(line, contentWidth)) }
        }
    }

    private fun renderTool(lines: MutableList<String>, entry: TranscriptEntry.ToolBlock, contentWidth: Int) {
        val icon = when (entry.status) { "RUNNING" -> theme.accent("●"); "COMPLETED" -> theme.ok("✓"); else -> theme.err("✗") }
        val cleanArgs = sanitizeTerminalText(entry.argsPreview.replace('\r', ' ').replace('\n', ' '))
        val argClip = TuiTheme.truncatePlain(cleanArgs, (contentWidth - entry.tool.length - 16).coerceAtLeast(12))
        lines += "$icon ${theme.bold(sanitizeTerminalText(entry.tool))} ${theme.dim(argClip)}"
        val diff = entry.diff
        if (!diff.isNullOrBlank()) {
            diff.lineSequence().take(40).forEach { raw ->
                val d = TuiTheme.truncatePlain(sanitizeTerminalText(raw), (contentWidth - 5).coerceAtLeast(16))
                val styled = when {
                    d.startsWith("+++") || d.startsWith("---") -> theme.dim(d)
                    d.startsWith("@@") -> theme.accent(d)
                    d.startsWith("+") -> theme.ok(d)
                    d.startsWith("-") -> theme.err(d)
                    else -> theme.subtle(d)
                }
                lines += "  ${theme.border("│")} $styled"
            }
            return
        }
        val out = (entry.finalOutput ?: entry.streamedOutput.toString()).trim()
        if (out.isNotEmpty()) {
            val brief = TuiTheme.truncatePlain(sanitizeTerminalText(out.replace(Regex("\\s+"), " ")), (contentWidth - 4).coerceAtLeast(16))
            lines += "  ${theme.dim(brief)}"
        }
    }

    private fun renderFooter(lines: MutableList<String>, s: TuiTurnSummary) {
        val secs = String.format(Locale.US, "%.1fs", s.durationMs / 1000.0)
        val cache = String.format(Locale.US, "%.1f%%", s.usage.cacheHitRatePercent())
        val inTok = TuiTheme.formatTokens(s.usage.inputTokens)
        val outTok = TuiTheme.formatTokens(s.usage.outputTokens)
        val speed = if (s.usage.outputTokens > 0 && s.durationMs > 0L) {
            String.format(Locale.US, " · %.1f tok/s", s.usage.outputTokens * 1000.0 / s.durationMs.toDouble())
        } else ""
        val icon = if (s.succeeded) theme.ok("✓") else theme.err("✗")
        lines += "$icon ${theme.dim("${sanitizeTerminalText(s.status.name)} · $secs$speed · tools=${s.toolCallCount} · in=$inTok · out=$outTok · cache=$cache")}"
        lines += ""
    }

    private fun renderCard(lines: MutableList<String>, entry: TranscriptEntry.InfoCard, contentWidth: Int) {
        val cardW = contentWidth.coerceIn(46, 82)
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

    private fun wrapStyled(styledLine: String, maxCols: Int): List<String> =
        if (TuiTheme.visibleWidth(styledLine) <= maxCols) listOf(styledLine) else wrapPlain(TuiTheme.stripAnsi(styledLine), maxCols)

    private fun wrapPlain(text: String, maxCols: Int): List<String> {
        if (text.isEmpty()) return listOf("")
        val out = mutableListOf<String>()
        for (rawLine in text.split('\n')) {
            if (TuiTheme.displayWidth(rawLine) <= maxCols) { out += rawLine; continue }
            val sb = StringBuilder(); var cols = 0; var i = 0
            while (i < rawLine.length) {
                val cp = rawLine.codePointAt(i); val s = String(Character.toChars(cp)); val cw = TuiTheme.displayWidth(s)
                if (cols + cw > maxCols && sb.isNotEmpty()) { out += sb.toString(); sb.setLength(0); cols = 0 }
                sb.append(s); cols += cw; i += Character.charCount(cp)
            }
            if (sb.isNotEmpty()) out += sb.toString()
        }
        return out
    }

    private fun kv(label: String, value: String): String = "${theme.dim(label.padEnd(10))} $value"

    companion object {
        fun formatReasoningLabel(raw: String?): String = when (raw?.trim()?.lowercase()) {
            null, "", "default", "auto" -> "auto"
            "none", "off" -> "off"
            else -> raw.trim().lowercase()
        }
    }
}
