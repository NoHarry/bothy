package cc.noharry.bothy.tui

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Stateless full-screen chrome builders (header, 2-row footer, multiline composer box, hero card) for [FullScreenTuiModel]. */
internal class FullScreenChrome(private val theme: TuiTheme) {
    private val json = Json { ignoreUnknownKeys = true }

    fun extractDiffField(output: String): String? =
        (runCatching { json.parseToJsonElement(output) as? JsonObject }.getOrNull()?.get("diff") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    fun compactToolArgs(rawArgs: String): String = compactToolArgs("", rawArgs)

    fun compactToolArgs(toolName: String, rawArgs: String): String {
        val obj = runCatching { json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull() ?: return flattenSingleLine(rawArgs)
        formatSemanticToolArgs(toolName.substringAfterLast("__").lowercase(), obj)?.let { return it }
        val cmd = obj.strField("command") ?: obj.strField("cmd")
        if (!cmd.isNullOrBlank()) return flattenSingleLine(cmd)
        val path = obj.strField("path") ?: obj.strField("file_path") ?: obj.strField("target_file") ?: obj.strField("dir")
        if (!path.isNullOrBlank()) return flattenSingleLine(path)
        val query = obj.strField("query") ?: obj.strField("pattern")
        if (!query.isNullOrBlank()) return flattenSingleLine(query)
        val sid = obj.strField("session_id") ?: obj.strField("process_id")
        if (!sid.isNullOrBlank()) return flattenSingleLine(sid)
        val patch = obj.strField("patch")
        return if (!patch.isNullOrBlank()) flattenSingleLine(patch.lineSequence().firstOrNull().orEmpty()) else flattenSingleLine(rawArgs)
    }

    private fun formatSemanticToolArgs(tool: String, obj: JsonObject): String? = when (tool) {
        "swarm_add" -> {
            val name = obj.strField("name")?.let { "@$it" }.orEmpty()
            val preset = obj.strField("preset")?.let { " ($it)" }.orEmpty()
            val brief = obj.strField("brief")?.let { flattenSingleLine(it) }.orEmpty()
            listOf("$name$preset".trim(), brief).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null }
        }
        "swarm_wait", "wait_for_updates" -> {
            val since = (obj["since_seq"] as? JsonPrimitive)?.longOrNull ?: (obj["since"] as? JsonPrimitive)?.longOrNull
            if (since != null) "swarm updates (since #$since)" else "swarm updates"
        }
        "await_results" -> {
            val members = (obj["members"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            if (members.isNotEmpty()) members.joinToString(", ") { "@${it.removePrefix("@")}" } else "all swarm results"
        }
        "report_and_park" -> obj.strField("report")?.let(::flattenSingleLine) ?: "park on board"
        "post_message" -> {
            val to = obj.strField("directed_to")?.let { "→ @$it · " }.orEmpty()
            val text = obj.strField("text") ?: obj.strField("body") ?: ""
            "$to${flattenSingleLine(text)}".trim().ifEmpty { null }
        }
        "read_board" -> {
            val since = (obj["since"] as? JsonPrimitive)?.longOrNull
            if (since != null) "since #$since" else "latest messages"
        }
        "swarm_status" -> "roster & board"
        "swarm_close" -> obj.strField("name")?.let { "@$it" } ?: obj.strField("member_id")
        "spawn_subagent" -> {
            val label = obj.strField("label") ?: obj.strField("preset") ?: "worker"
            val prompt = obj.strField("prompt")?.let(::flattenSingleLine).orEmpty()
            listOf(label, prompt).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null }
        }
        "await_subagent", "close_subagent", "steer_subagent" -> obj.strField("child_session_id")?.take(16)
        "update_todo" -> formatTodoSummary(obj["todos"] as? JsonArray)
        "board_task_create", "board_task_claim", "board_task_update" -> {
            val tid = obj.strField("task_id").orEmpty()
            val title = obj.strField("title") ?: obj.strField("status") ?: ""
            listOf(tid, title).filter { it.isNotEmpty() }.joinToString(" · ").ifEmpty { null }
        }
        else -> null
    }

    private fun formatTodoSummary(arr: JsonArray?): String? {
        if (arr == null) return null
        val done = arr.count { ((it as? JsonObject)?.get("status") as? JsonPrimitive)?.contentOrNull?.equals("completed", true) == true }
        val active = arr.firstOrNull { ((it as? JsonObject)?.get("status") as? JsonPrimitive)?.contentOrNull?.equals("in_progress", true) == true }
            ?.let { ((it as? JsonObject)?.get("content") as? JsonPrimitive)?.contentOrNull }
        val base = "$done/${arr.size} done"
        return if (!active.isNullOrBlank()) "$base · ${flattenSingleLine(active)}" else base
    }

    private fun JsonObject.strField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun flattenSingleLine(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim()

    fun buildHeaderRow(m: FullScreenTuiModel, width: Int): String {
        val wsName = workspaceBasename(m.workspaceDir)
        val planTag = if (m.planMode) " ${theme.warn("[PLAN]")}" else ""
        val wsPart = if (wsName.isNotEmpty()) " ${theme.border("·")} ${theme.dim(TuiTheme.truncatePlain(wsName, 24))}" else ""
        val left = "${theme.brand("◆ Bothy")}$planTag$wsPart"
        val detailsTag = if (m.showDetails) " ${theme.border("·")} ${theme.accent("details")}" else ""
        val maxModelCols = (width - TuiTheme.visibleWidth(left) - TuiTheme.visibleWidth(detailsTag) - 6).coerceAtLeast(14)
        val modelTitle = m.activeModel.ifBlank { m.displayProvider }
        val providerLabel = m.displayProvider.takeIf { it.isNotBlank() && m.activeModel.isNotBlank() }
        val modelPart = TuiTheme.truncatePlain(sanitizeTerminalText(modelTitle), maxModelCols)
        val remForProvider = maxModelCols - TuiTheme.displayWidth(modelPart) - 3
        val providerPart = if (providerLabel != null && remForProvider >= 8) {
            " ${theme.border("·")} ${theme.dim(TuiTheme.truncatePlain(sanitizeTerminalText(providerLabel), remForProvider))}"
        } else ""
        val right = if (m.modelReady) {
            "${theme.ok("●")} ${theme.subtle(modelPart)}$providerPart$detailsTag"
        } else {
            "${theme.warn("○")} ${theme.warn("$modelPart · setup required")}"
        }
        return joinLeftRight(left, right, width)
    }

    fun buildTelemetryFooterRow(m: FullScreenTuiModel, width: Int): String {
        val sep = " ${theme.border("·")} "
        val planPart = if (m.planMode) "${theme.warn("PLAN")}$sep" else ""
        val effort = "${theme.dim("effort")} ${theme.accent(FullScreenTranscriptRenderer.formatReasoningLabel(m.reasoningEffort))}"
        val speed = formatSpeedPart(m)
        val speedSegment = if (speed.isNotEmpty()) "$sep$speed" else ""
        val left = "$planPart$effort$speedSegment$sep${formatContextPart(m)}"
        val approvalText = "approval:${m.approvalMode.wireLabel()}"
        val approvalStyled = if (m.approvalMode.wireLabel() == "approve_all") theme.warn(approvalText) else theme.dim(approvalText)
        val right = if (TuiTheme.visibleWidth(left) + TuiTheme.visibleWidth(approvalStyled) + 2 <= width) approvalStyled else ""
        return if (right.isEmpty()) left else joinLeftRight(left, right, width)
    }

    fun buildSessionFooterRow(m: FullScreenTuiModel, width: Int): String {
        val dir = TuiTheme.shortenPath(sanitizeTerminalText(m.workspaceDir), (width / 3).coerceIn(10, 30))
        val toast = m.transientToast?.takeIf { it.isNotBlank() }
        val swarmCount = m.swarmState.snapshot().members.size
        val right = if (toast != null) {
            theme.ok(toast)
        } else {
            val detailHint = if (m.showDetails) "ctrl+o compact" else "ctrl+o details"
            val hint = when {
                m.swarmPanelOpen -> "Swarm · /swarm close · esc back"
                m.turnRunning -> "$detailHint · esc interrupt"
                m.scrollOffset > 0 -> "PgUp/PgDn · End bottom"
                swarmCount > 0 && width >= 92 -> "ctrl+b swarm ($swarmCount) · $detailHint · /effort"
                width >= 92 -> "$detailHint · /effort · / commands"
                else -> "/effort · / commands"
            }
            theme.dim(hint)
        }
        val avail = (width - TuiTheme.displayWidth(dir) - TuiTheme.visibleWidth(right) - 6).coerceAtLeast(8)
        val summary = TuiTheme.truncatePlain(sanitizeTerminalText(m.sessionTitle?.takeIf { it.isNotBlank() } ?: "new chat"), avail)
        val styled = if (m.sessionTitle.isNullOrBlank()) theme.dim(summary) else theme.subtle(summary)
        val left = "${theme.dim(dir)} ${theme.border("·")} $styled"
        return joinLeftRight(left, right, width)
    }

    fun buildActivityRow(m: FullScreenTuiModel, width: Int): String {
        val left = when {
            m.turnRunning -> buildRunningActivityLeft(m)
            m.scrollOffset > 0 -> "${theme.warn("↑ Scrolled")} ${theme.dim("· ${m.scrollOffset} newer lines below · End to jump to bottom")}"
            else -> ""
        }
        val right = when {
            m.turnRunning && m.scrollOffset > 0 -> theme.warn("↓ ${m.scrollOffset} newer lines · End")
            m.turnRunning -> theme.dim("esc interrupt · ctrl+o details")
            m.scrollOffset > 0 -> theme.dim("PgUp/PgDn · End bottom")
            else -> ""
        }
        if (left.isEmpty() && right.isEmpty()) return ""
        return if (right.isNotEmpty() && TuiTheme.visibleWidth(left) + TuiTheme.visibleWidth(right) + 2 <= width) {
            joinLeftRight(left, right, width)
        } else left.ifEmpty { right }
    }

    private fun buildRunningActivityLeft(m: FullScreenTuiModel): String {
        val frame = FullScreenModalRenderer.SPINNER_FRAMES[m.spinnerTick % FullScreenModalRenderer.SPINNER_FRAMES.size]
        val elapsedMs = (System.currentTimeMillis() - m.turnStartedAtMillis).coerceAtLeast(0L)
        val elapsedStr = formatElapsedShort(elapsedMs)
        val label = resolveRunningActivityLabel(m)
        val thinkExtra = m.activeThinkingLines().takeIf { it > 0 && label.startsWith("Thinking") }?.let { " · $it lines" }.orEmpty()
        val silentExtra = buildSilentStreamHint(m)
        val queued = if (m.queuedFollowUps.isNotEmpty()) {
            val next = m.queuedFollowUps.first().replace('\r', ' ').replace('\n', ' ')
            " ${theme.border("·")} ${theme.info("queued (${m.queuedFollowUps.size}): ${TuiTheme.truncatePlain(sanitizeTerminalText(next), 22)}")}"
        } else ""
        return "${theme.accent(frame.toString())} ${theme.subtle(label)} ${theme.dim("$elapsedStr$thinkExtra")}$silentExtra$queued"
    }

    private fun resolveRunningActivityLabel(m: FullScreenTuiModel): String {
        if (m.hasRunningSwarmWait()) {
            val snap = m.swarmState.snapshot()
            if (snap.members.isNotEmpty()) {
                val parts = buildList {
                    add("Swarm ${snap.runningCount} running")
                    if (snap.reportedCount > 0) add("${snap.reportedCount} reported")
                    if (snap.missingResultCount > 0) add("${snap.missingResultCount} missing result")
                    if (snap.parkedCount > 0 && snap.reportedCount == 0 && snap.missingResultCount == 0) add("${snap.parkedCount} parked")
                    if (snap.blockedCount > 0) add("${snap.blockedCount} blocked")
                    add("#${snap.headSeq}")
                    if (snap.lastEventAtMillis > 0L) {
                        val agoSec = ((System.currentTimeMillis() - snap.lastEventAtMillis).coerceAtLeast(0L)) / 1000L
                        add("updated ${agoSec}s ago")
                    }
                }
                val stalled = if (snap.stalled) " [stalled]" else ""
                return parts.joinToString(" · ") + stalled
            }
        }
        return m.spinnerLabel
    }

    private fun buildSilentStreamHint(m: FullScreenTuiModel): String {
        if (m.speedMeter.isToolPaused()) return ""
        val idleSec = m.speedMeter.idleMillis() / 1000L
        val base = when {
            idleSec >= 45L -> " ${theme.border("·")} ${theme.err("no model data ${idleSec}s")}"
            idleSec >= 15L -> " ${theme.border("·")} ${theme.warn("silent ${idleSec}s")}"
            else -> return ""
        }
        val boardTs = m.swarmState.snapshot().lastEventAtMillis
        val boardNote = if (boardTs > 0L) {
            val ago = ((System.currentTimeMillis() - boardTs).coerceAtLeast(0L)) / 1000L
            if (ago < idleSec) " ${theme.border("·")} ${theme.dim("board ${ago}s ago")}" else ""
        } else ""
        return base + boardNote
    }

    private fun formatElapsedShort(elapsedMs: Long): String {
        val secs = elapsedMs / 1000.0
        if (secs < 60.0) return String.format(Locale.US, "%.1fs", secs)
        val whole = elapsedMs / 1000L
        return String.format(Locale.US, "%dm %02ds", whole / 60L, whole % 60L)
    }

    private fun joinLeftRight(left: String, right: String, width: Int): String {
        val gap = (width - TuiTheme.visibleWidth(left) - TuiTheme.visibleWidth(right)).coerceAtLeast(1)
        return left + " ".repeat(gap) + right
    }

    fun buildMultilineComposerBox(m: FullScreenTuiModel, inner: Int, maxVisibleLines: Int): ComposerBoxRender {
        val promptPlain = if (m.pendingQuestionId != null) "answer ❯ " else "❯ "
        val promptStyled = if (m.pendingQuestionId != null) theme.warn(promptPlain) else theme.accentBold(promptPlain)
        val promptCols = TuiTheme.displayWidth(promptPlain)
        val contIndent = " ".repeat(promptCols)
        val availCols = (inner - promptCols).coerceAtLeast(8)
        val layout = TuiMultilineComposer.layout(m.inputText, m.cursorIndex, availCols)
        val visLines = layout.rows.size.coerceIn(1, maxVisibleLines.coerceAtLeast(1))
        val windowStart = m.syncComposerScroll(layout.rows.size, visLines, layout.cursorRow, availCols)
        val top = buildComposerTopBorder(inner, layout.rows.size, windowStart, visLines)
        val bot = theme.border("╰" + "─".repeat(inner + 2) + "╯")
        val midRows = (0 until visLines).map { offset ->
            val rowIdx = windowStart + offset
            val prefix = if (rowIdx == 0) promptStyled else contIndent
            val body = if (m.inputText.isEmpty() && rowIdx == 0) {
                theme.dim(TuiTheme.truncatePlain(composerPlaceholder(m), availCols))
            } else {
                layout.rows[rowIdx].displayText
            }
            val pad = (inner - promptCols - TuiTheme.visibleWidth(body)).coerceAtLeast(0)
            theme.border("│ ") + prefix + body + " ".repeat(pad) + theme.border(" │")
        }
        val cursorVisRow = (layout.cursorRow - windowStart).coerceIn(0, visLines - 1)
        val cursorColOffset = 4 + promptCols + if (m.inputText.isEmpty()) 0 else layout.cursorCol
        return ComposerBoxRender(listOf(top) + midRows + bot, cursorVisRow, cursorColOffset)
    }

    private fun buildComposerTopBorder(inner: Int, totalRows: Int, windowStart: Int, visLines: Int): String {
        if (totalRows <= visLines) return theme.border("╭" + "─".repeat(inner + 2) + "╮")
        val label = "$totalRows lines (${windowStart + 1}-${windowStart + visLines})"
        val fill = (inner - TuiTheme.displayWidth(label) - 1).coerceAtLeast(1)
        return theme.border("╭─ ") + theme.dim(label) + theme.border(" " + "─".repeat(fill) + "╮")
    }

    private fun composerPlaceholder(m: FullScreenTuiModel): String = when {
        !m.modelReady -> "Type /connect to add provider & API key, or / for menu…"
        m.turnRunning -> "Type follow-up to queue, /steer <msg>, or Esc to interrupt…"
        m.planMode -> "Plan mode (read-only) — ask to explore & plan, /plan off to exit…"
        else -> "Ask anything, @ files, / commands, or Shift+Enter for newline…"
    }

    fun buildHeroWelcome(m: FullScreenTuiModel, width: Int): List<String> {
        val sprite = TuiMascot.renderLines(theme.ansi)
        val infoMax = (width - TuiMascot.WIDTH_COLS - 10).coerceIn(28, 52)
        val wsPath = TuiTheme.shortenPath(sanitizeTerminalText(m.workspaceDir), (infoMax - 8).coerceAtLeast(14))
        val modelTitle = m.activeModel.ifBlank { m.displayProvider }
        val providerSuffix = m.displayProvider.takeIf { it.isNotBlank() && m.activeModel.isNotBlank() }?.let { " · $it" }.orEmpty()
        val modelLine = if (m.modelReady) {
            "${theme.ok("●")} ${theme.subtle(TuiTheme.truncatePlain(sanitizeTerminalText("$modelTitle$providerSuffix"), infoMax - 2))}"
        } else {
            "${theme.warn("○")} ${theme.warn("Not configured")} ${theme.dim("— run ")}${theme.accent("/connect")}"
        }
        val infoLines = listOf(
            "",
            "${theme.brand("Bothy")}  ${theme.dim(wsPath)}",
            modelLine,
            "${theme.accent("/models")} ${theme.dim("·")} ${theme.accent("/swarm")} ${theme.dim("<task> ·")} ${theme.accent("/help")}",
            theme.dim("Tab agents · Drag to copy · Ctrl+O details"),
            "",
        )
        val gap = "   "
        val blockWidth = TuiMascot.WIDTH_COLS + gap.length + infoLines.maxOf { TuiTheme.visibleWidth(it) }
        val leftMargin = " ".repeat(((width - blockWidth) / 2).coerceAtLeast(2))
        return sprite.indices.map { idx ->
            val info = infoLines.getOrElse(idx) { "" }
            if (info.isEmpty()) leftMargin + sprite[idx] else leftMargin + sprite[idx] + gap + info
        }
    }

    private fun workspaceBasename(raw: String): String =
        sanitizeTerminalText(raw).trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

    fun padToWidth(styled: String, width: Int): String {
        val singleLine = if ('\n' in styled || '\r' in styled || '\t' in styled) {
            styled.replace('\r', ' ').replace('\n', ' ').replace("\t", "  ")
        } else styled
        val vis = TuiTheme.visibleWidth(singleLine)
        return when {
            vis == width -> singleLine
            vis < width -> singleLine + " ".repeat(width - vis)
            else -> TuiTheme.truncatePlain(TuiTheme.stripAnsi(singleLine), width)
        }
    }

    private fun formatSpeedPart(m: FullScreenTuiModel): String = when {
        m.turnRunning -> when {
            m.hasRunningSwarmWait() -> theme.accent("swarm active")
            else -> {
                val (rate, isEst) = m.speedMeter.liveRate()
                if (rate != null && rate > 0.0) {
                    val prefix = if (isEst) "~" else ""
                    theme.accent(String.format(Locale.US, "%s%.1f tok/s", prefix, rate))
                } else {
                    ""
                }
            }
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
        return "${theme.dim("ctx")} ${theme.subtle("${formatTokenCountLong(used)}/${formatTokenCountLong(limit)}")} ${theme.border("·")} $styled"
    }

    private fun formatTokenCountLong(count: Long): String = when {
        count >= 1_000_000L -> if (count % 1_000_000L == 0L) "${count / 1_000_000L}M" else String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 1_000L -> if (count >= 100_000L) "${count / 1_000L}k" else String.format(Locale.US, "%.1fk", count / 1_000.0)
        else -> count.toString()
    }

    private fun kv(label: String, value: String): String = "${theme.dim(label.padEnd(10))} $value"
}
