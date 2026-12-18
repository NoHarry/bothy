package cc.noharry.bothy.tui

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class ComposerParts(val top: String, val mid: String, val bot: String, val cursorCol: Int)

/** Stateless full-screen chrome builders (header, 2-row footer, composer box, hero card) for [FullScreenTuiModel]. */
internal class FullScreenChrome(private val theme: TuiTheme) {
    private val json = Json { ignoreUnknownKeys = true }

    fun extractDiffField(output: String): String? =
        (runCatching { json.parseToJsonElement(output) as? JsonObject }.getOrNull()?.get("diff") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun compactToolArgs(rawArgs: String): String {
        val obj = runCatching { json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull() ?: return flattenSingleLine(rawArgs)
        val cmd = (obj["command"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (!cmd.isNullOrBlank()) return "$ ${flattenSingleLine(cmd)}"
        val patch = (obj["patch"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return if (!patch.isNullOrBlank()) flattenSingleLine(patch.lineSequence().firstOrNull().orEmpty()) else flattenSingleLine(rawArgs)
    }

    private fun flattenSingleLine(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim()
    fun buildHeaderRow(m: FullScreenTuiModel, width: Int): String {
        val left = "  ${theme.brand("◆ Bothy")} ${theme.dim("v${sanitizeTerminalText(m.serverVersion)}")}"
        val effortTag = "effort ${FullScreenTranscriptRenderer.formatReasoningLabel(m.reasoningEffort)}"
        val maxModelCols = (width - TuiTheme.visibleWidth(left) - effortTag.length - 12).coerceAtLeast(16)
        val modelSpec = TuiTheme.truncatePlain(sanitizeTerminalText("${m.activeProvider}/${m.activeModel}"), maxModelCols)
        val right = if (m.modelReady) {
            "${theme.ok("●")} ${theme.subtle(modelSpec)} ${theme.border("·")} ${theme.accent(effortTag)}  "
        } else {
            "${theme.warn("○")} ${theme.warn("$modelSpec · setup required")}  "
        }
        return left + " ".repeat((width - TuiTheme.visibleWidth(left) - TuiTheme.visibleWidth(right)).coerceAtLeast(1)) + right
    }

    fun buildTelemetryFooterRow(m: FullScreenTuiModel, width: Int): String {
        val sep = " ${theme.border("·")} "
        val effort = "${theme.dim("effort")} ${theme.accent(FullScreenTranscriptRenderer.formatReasoningLabel(m.reasoningEffort))}"
        val left = "  $effort$sep${formatSpeedPart(m)}$sep${formatContextPart(m)}"
        val sb = if (m.sandboxStatus == "unsandboxed") theme.warn("sandbox:off") else theme.dim("sandbox:${m.sandboxStatus}")
        val wireShort = m.activeWire.takeIf { it.isNotBlank() }?.let { "${theme.dim(it)}$sep" }.orEmpty()
        val rightFull = "$wireShort$sb$sep${theme.dim("approval ${m.approvalMode.wireLabel()}  ")}"
        val right = if (TuiTheme.visibleWidth(left) + TuiTheme.visibleWidth(rightFull) + 2 <= width) rightFull else ""
        return if (right.isEmpty()) left else left + " ".repeat((width - TuiTheme.visibleWidth(left) - TuiTheme.visibleWidth(right)).coerceAtLeast(1)) + right
    }

    fun buildSessionFooterRow(m: FullScreenTuiModel, width: Int): String {
        val dir = TuiTheme.shortenPath(sanitizeTerminalText(m.workspaceDir), (width / 4).coerceIn(10, 26))
        val hint = when {
            m.swarmPanelOpen -> "Swarm Board · /swarm close · esc back  "
            m.turnRunning -> "esc/ctrl+c interrupt  "
            m.scrollOffset > 0 -> "PgUp/PgDn/wheel · End bottom  "
            m.swarmState.hasActivity() -> "/swarm board · /worktrees · wheel  "
            width >= 94 -> "/ commands · /swarm · /worktrees · wheel  "
            else -> "/ commands · wheel scroll  "
        }
        val right = theme.dim(hint)
        val avail = (width - TuiTheme.displayWidth(dir) - TuiTheme.visibleWidth(right) - 10).coerceAtLeast(8)
        val summary = TuiTheme.truncatePlain(sanitizeTerminalText(m.sessionTitle?.takeIf { it.isNotBlank() } ?: "new chat"), avail)
        val styled = if (m.sessionTitle.isNullOrBlank()) theme.dim(summary) else theme.subtle(summary)
        val left = "  ${theme.dim(dir)}  ${theme.border("·")}  $styled"
        return left + " ".repeat((width - TuiTheme.visibleWidth(left) - TuiTheme.visibleWidth(right)).coerceAtLeast(1)) + right
    }

    fun buildComposerBox(m: FullScreenTuiModel, inner: Int): ComposerParts {
        val top = theme.border("╭" + "─".repeat(inner + 2) + "╮")
        val bot = theme.border("╰" + "─".repeat(inner + 2) + "╯")
        if (m.turnRunning) {
            val frame = FullScreenModalRenderer.SPINNER_FRAMES[m.spinnerTick % FullScreenModalRenderer.SPINNER_FRAMES.size]
            val elapsed = ((System.currentTimeMillis() - m.turnStartedAtMillis).coerceAtLeast(0L)) / 1000.0
            val content = "${theme.accent(frame.toString())} ${theme.subtle(m.spinnerLabel)}  ${theme.dim(String.format(Locale.US, "(%.1fs · esc/ctrl+c to interrupt)", elapsed))}"
            val pad = (inner - TuiTheme.visibleWidth(content)).coerceAtLeast(0)
            return ComposerParts(top, theme.border("│ ") + content + " ".repeat(pad) + theme.border(" │"), bot, 5)
        }
        val promptPlain = if (m.pendingQuestionId != null) "answer ❯ " else "❯ "
        val promptStyled = if (m.pendingQuestionId != null) theme.warn(promptPlain) else theme.accentBold(promptPlain)
        val promptCols = TuiTheme.displayWidth(promptPlain)
        val availCols = (inner - promptCols).coerceAtLeast(8)
        val (vis, cursorCols) = FullScreenModalRenderer.sliceVisibleInput(m.inputText, m.cursorIndex, availCols)
        val placeholder = if (m.modelReady) "Ask anything, or type / for commands…" else "Type /connect to add provider & API key, or / for menu…"
        val body = if (m.inputText.isEmpty()) theme.dim(TuiTheme.truncatePlain(placeholder, availCols)) else sanitizeTerminalText(vis)
        val pad = (inner - promptCols - TuiTheme.visibleWidth(body)).coerceAtLeast(0)
        val mid = theme.border("│ ") + promptStyled + body + " ".repeat(pad) + theme.border(" │")
        return ComposerParts(top, mid, bot, 4 + promptCols + if (m.inputText.isEmpty()) 0 else cursorCols)
    }

    fun buildHeroWelcome(m: FullScreenTuiModel, width: Int): List<String> {
        val cardW = (width - 8).coerceIn(52, 74)
        val inner = cardW - 4
        val leftMargin = " ".repeat(((width - cardW) / 2).coerceAtLeast(1))
        val modelSpec = TuiTheme.truncatePlain(sanitizeTerminalText("${m.activeProvider}/${m.activeModel}"), inner - 14)
        val tip = if (m.modelReady) {
            theme.accent("/") + theme.dim(" menu  ·  ") + theme.accent("/models") + theme.dim(" model  ·  ") +
                theme.accent("/reasoning") + theme.dim(" effort  ·  ") + theme.accent("/endpoint") + theme.dim(" api")
        } else {
            theme.warn("Quick start: ") + theme.dim("press ") + theme.accent("/") + theme.dim(" or run ") +
                theme.accent("/connect") + theme.dim(" to enter your API key")
        }
        val rows = listOf(
            theme.brand("◆ Bothy") + "  " + theme.dim("Desktop Agent TUI"),
            "",
            kv("workspace", theme.subtle(TuiTheme.shortenPath(sanitizeTerminalText(m.workspaceDir), inner - 14))),
            kv("model", if (m.modelReady) theme.accentBold(modelSpec) else theme.bold(modelSpec) + "  " + theme.warn("(setup required)")),
            kv("reasoning", theme.accent(FullScreenTranscriptRenderer.formatReasoningLabel(m.reasoningEffort)) + m.activeWire.takeIf { it.isNotBlank() }?.let { theme.dim("  ·  $it") }.orEmpty()),
            "",
            tip,
        )
        return theme.box(lines = rows, width = cardW).map { leftMargin + it }
    }

    fun padToWidth(styled: String, width: Int): String {
        val singleLine = if ('\n' in styled || '\r' in styled) styled.replace('\r', ' ').replace('\n', ' ') else styled
        val vis = TuiTheme.visibleWidth(singleLine)
        return when {
            vis == width -> singleLine
            vis < width -> singleLine + " ".repeat(width - vis)
            else -> TuiTheme.truncatePlain(TuiTheme.stripAnsi(singleLine), width)
        }
    }

    private fun formatSpeedPart(m: FullScreenTuiModel): String = when {
        m.turnRunning -> {
            val ms = (System.currentTimeMillis() - m.turnStartedAtMillis).coerceAtLeast(1L)
            if (m.liveOutputTokens > 0) theme.accent(String.format(Locale.US, "~%.1f tok/s", m.liveOutputTokens * 1000.0 / ms.toDouble()))
            else theme.dim(String.format(Locale.US, "%.1fs…", ms / 1000.0))
        }
        (m.lastOutputTokensPerSec ?: 0.0) > 0.0 -> theme.subtle(String.format(Locale.US, "%.1f tok/s", m.lastOutputTokensPerSec!!))
        else -> theme.dim("-- tok/s")
    }

    private fun formatContextPart(m: FullScreenTuiModel): String {
        val used = m.contextUsedTokens.toLong().coerceAtLeast(0L)
        val limit = m.contextWindowTokens?.takeIf { it > 0L } ?: return "${theme.dim("ctx")} ${theme.subtle(formatTokenCountLong(used))}"
        val remaining = (limit - used).coerceAtLeast(0L)
        val pct = ((remaining * 100.0) / limit.toDouble()).toInt().coerceIn(0, 100)
        val remText = "left ${formatTokenCountLong(remaining)} ($pct%)"
        val styled = when { pct <= 15 -> theme.err(remText); pct <= 35 -> theme.warn(remText); else -> theme.dim(remText) }
        return "${theme.dim("ctx")} ${theme.subtle("${formatTokenCountLong(used)}/${formatTokenCountLong(limit)}")} $styled"
    }

    private fun formatTokenCountLong(count: Long): String = when {
        count >= 1_000_000L -> if (count % 1_000_000L == 0L) "${count / 1_000_000L}M" else String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 1_000L -> if (count >= 100_000L) "${count / 1_000L}k" else String.format(Locale.US, "%.1fk", count / 1_000.0)
        else -> count.toString()
    }

    private fun kv(label: String, value: String): String = "${theme.dim(label.padEnd(10))} $value"
}
