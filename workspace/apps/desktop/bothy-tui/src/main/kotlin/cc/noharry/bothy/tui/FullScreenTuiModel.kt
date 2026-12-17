package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult

/** Pure, deterministic state and layout engine for Bothy's full-screen TUI. */
internal class FullScreenTuiModel(
    val theme: TuiTheme,
    private val redactor: TuiRedactor,
    var endpointLabel: String = "in-process",
) {
    private val transcriptRenderer = FullScreenTranscriptRenderer(theme, redactor)
    private val modalRenderer = FullScreenModalRenderer(theme)
    private val chrome = FullScreenChrome(theme)

    var serverVersion: String = "0.1.0"
    var workspaceDir: String = ""
    var activeSessionId: String = ""
    var sessionTitle: String? = null
    var activeProvider: String = ""
    var activeModel: String = ""
    var activeWire: String = ""
    var reasoningEffort: String? = null
    var contextWindowTokens: Long? = null
    var contextUsedTokens: Int = 0
    var lastOutputTokensPerSec: Double? = null
    var lastUsage: UsageDto = UsageDto()
    var liveOutputTokens: Int = 0
    var modelReady: Boolean = true
    var approvalMode: ApprovalMode = ApprovalMode.ASK
    var sandboxStatus: String = "auto"
    var pendingQuestionId: String? = null

    var inputText: String = ""
    var cursorIndex: Int = 0
    val inputHistory = mutableListOf<String>()
    private var historyNavIndex: Int = -1
    private var historyDraft: String = ""
    var slashDismissed: Boolean = false
    var slashSelectedIndex: Int = 0

    var turnRunning: Boolean = false
    var spinnerLabel: String = "Thinking…"
    var turnStartedAtMillis: Long = 0L
    var spinnerTick: Int = 0
    private var errorAlreadyShownForTurn: Boolean = false
    var scrollOffset: Int = 0
    private var lastViewportHeight: Int = 16
    private var lastTotalContentLines: Int = 0
    var modal: FullScreenModal? = null

    private val entries = mutableListOf<TranscriptEntry>()
    private val internalTools = mutableSetOf<String>()
    private val streamedItemsByAttempt = mutableMapOf<String, MutableSet<String>>()
    private val streamSanitizer = redactor.Stream(::applySanitizedEvent)

    fun applySnapshot(snapshot: TuiHostSnapshot, sessionId: String, policy: ApprovalMode) {
        serverVersion = snapshot.init.serverVersion
        workspaceDir = snapshot.workspaceDir
        activeSessionId = sessionId
        reasoningEffort = snapshot.reasoningEffort
        sandboxStatus = snapshot.sandboxLabel
        applyConfig(snapshot.config, updatePolicy = false)
        approvalMode = policy
    }

    fun applyConfig(config: ConfigSnapshotDto, updatePolicy: Boolean = false) {
        activeProvider = config.providerId
        activeModel = config.model
        activeWire = config.wire
        modelReady = config.model.isNotBlank() && (config.hasApiKey || isLocalOrMock(config))
        sandboxStatus = when (config.sandboxMode) {
            SandboxMode.OFF -> "unsandboxed"
            SandboxMode.STRICT -> "strict"
            SandboxMode.AUTO -> "auto"
        }
        if (updatePolicy) approvalMode = config.approvalMode
    }

    fun resetSessionState(sessionId: String, title: String? = null) {
        activeSessionId = sessionId
        sessionTitle = title?.takeIf { it.isNotBlank() }
        pendingQuestionId = null
        contextUsedTokens = 0
        lastOutputTokensPerSec = null
        liveOutputTokens = 0
    }

    fun applyResyncItems(items: List<SessionItemDto>, reason: String) {
        appendNotice("Resynced ${items.size} missed item(s) ($reason).", NoticeKind.WARN)
        items.forEach { item ->
            if (item.kind == "user_message" || item.kind == "user_steer") {
                item.text?.takeIf { it.isNotBlank() }?.let(::appendUserMessage)
            } else {
                emitSessionItemCompleted(item, TuiTurnListener(::onTraceEvent))
            }
        }
    }

    fun clearTranscript() { entries.clear(); scrollOffset = 0 }
    fun appendUserMessage(prompt: String) {
        if (sessionTitle.isNullOrBlank()) sessionTitle = summarizeTitle(prompt)
        entries += TranscriptEntry.UserMessage(prompt); scrollOffset = 0
    }
    fun appendNotice(text: String, kind: NoticeKind = NoticeKind.INFO) { entries += TranscriptEntry.Notice(redactor.clean(text), kind); scrollOffset = 0 }
    fun appendInfoCard(title: String, lines: List<String>) { entries += TranscriptEntry.InfoCard(title, lines.map(redactor::clean)); scrollOffset = 0 }

    fun startTurnUi() {
        turnRunning = true; spinnerLabel = "Thinking…"; turnStartedAtMillis = System.currentTimeMillis()
        liveOutputTokens = 0; errorAlreadyShownForTurn = false; internalTools.clear(); streamedItemsByAttempt.clear(); scrollOffset = 0
    }

    fun onTraceEvent(event: TuiTraceEvent) = streamSanitizer.onEvent(event)

    fun finishTurnUi(summary: TuiTurnSummary) {
        streamSanitizer.finish(); turnRunning = false; pendingQuestionId = summary.pendingQuestionId
        lastUsage = summary.usage
        val used = summary.usage.inputTokens + summary.usage.outputTokens
        if (used > 0) contextUsedTokens = used
        if (summary.usage.outputTokens > 0 && summary.durationMs > 0L) {
            lastOutputTokensPerSec = summary.usage.outputTokens * 1000.0 / summary.durationMs.toDouble()
        }
        summary.sessionTitle?.takeIf { it.isNotBlank() }?.let { sessionTitle = it }
        entries += TranscriptEntry.TurnFooter(summary)
        if (summary.errorMessage != null && !errorAlreadyShownForTurn) {
            appendNotice("${summary.errorCode?.let { "[$it] " }.orEmpty()}${summary.errorMessage}", NoticeKind.ERROR)
            errorAlreadyShownForTurn = true
        }
        scrollOffset = 0
    }

    fun buildConfigCardLines(config: ConfigSnapshotDto, workspace: WorkspaceStatusResult?): List<String> =
        transcriptRenderer.buildConfigCardLines(config, workspace)
    fun buildUsageCardLines(usage: UsageDto = lastUsage): List<String> = transcriptRenderer.buildUsageCardLines(usage)
    fun buildSessionsCardLines(page: SessionPageDto): List<String> = transcriptRenderer.buildSessionsCardLines(page, activeSessionId)
    fun buildCheckpointsCardLines(checkpoints: List<CheckpointSummaryDto>): List<String> = transcriptRenderer.buildCheckpointsCardLines(checkpoints)
    fun buildHelpCardLines(): List<String> = transcriptRenderer.buildHelpCardLines(SLASH_COMMANDS)

    fun slashMatches(): List<Pair<String, String>> {
        if (modal != null || turnRunning || slashDismissed) return emptyList()
        if (!inputText.startsWith("/") || inputText.contains(' ')) return emptyList()
        val q = inputText.lowercase()
        return SLASH_COMMANDS.filter { (cmd, desc) -> cmd.startsWith(q) || (q.length > 1 && desc.lowercase().contains(q.removePrefix("/"))) }
    }

    val isSlashPopupOpen: Boolean get() = slashMatches().isNotEmpty()
    fun scrollUp(lines: Int) { scrollOffset = (scrollOffset + lines).coerceAtMost((lastTotalContentLines - lastViewportHeight).coerceAtLeast(0)) }
    fun scrollDown(lines: Int) { scrollOffset = (scrollOffset - lines).coerceAtLeast(0) }
    fun scrollToBottom() { scrollOffset = 0 }

    fun insertInput(text: String) {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n').replace('\n', ' ')
        inputText = inputText.substring(0, cursorIndex) + clean + inputText.substring(cursorIndex)
        cursorIndex += clean.length; slashDismissed = false; slashSelectedIndex = 0; historyNavIndex = -1
    }

    fun backspaceInput() {
        if (cursorIndex <= 0) return
        inputText = inputText.substring(0, cursorIndex - 1) + inputText.substring(cursorIndex)
        cursorIndex--; slashDismissed = false; slashSelectedIndex = 0
    }

    fun deleteForwardInput() {
        if (cursorIndex >= inputText.length) return
        inputText = inputText.substring(0, cursorIndex) + inputText.substring(cursorIndex + 1)
        slashDismissed = false; slashSelectedIndex = 0
    }

    fun deleteWordBackward() {
        if (cursorIndex <= 0) return
        var i = cursorIndex
        while (i > 0 && inputText[i - 1].isWhitespace()) i--
        while (i > 0 && !inputText[i - 1].isWhitespace()) i--
        inputText = inputText.substring(0, i) + inputText.substring(cursorIndex)
        cursorIndex = i; slashDismissed = false; slashSelectedIndex = 0
    }

    fun clearInput() { inputText = ""; cursorIndex = 0; slashDismissed = false; slashSelectedIndex = 0; historyNavIndex = -1 }
    fun moveCursorLeft() { if (cursorIndex > 0) cursorIndex-- }
    fun moveCursorRight() { if (cursorIndex < inputText.length) cursorIndex++ }
    fun moveCursorHome() { cursorIndex = 0 }
    fun moveCursorEnd() { cursorIndex = inputText.length }

    fun historyPrev() {
        if (inputHistory.isEmpty()) return
        if (historyNavIndex == -1) { historyDraft = inputText; historyNavIndex = inputHistory.lastIndex } else if (historyNavIndex > 0) historyNavIndex--
        inputText = inputHistory[historyNavIndex]; cursorIndex = inputText.length
    }

    fun historyNext() {
        if (historyNavIndex == -1) return
        if (historyNavIndex < inputHistory.lastIndex) { historyNavIndex++; inputText = inputHistory[historyNavIndex] }
        else { historyNavIndex = -1; inputText = historyDraft }
        cursorIndex = inputText.length
    }

    fun recordHistory(cmd: String) {
        if (cmd.isNotBlank() && inputHistory.lastOrNull() != cmd) {
            inputHistory += cmd
            if (inputHistory.size > 100) inputHistory.removeAt(0)
        }
        historyNavIndex = -1
    }

    fun renderFrame(rawWidth: Int, rawHeight: Int): FullScreenFrame {
        val width = rawWidth.coerceAtLeast(48); val height = rawHeight.coerceAtLeast(14)
        val composerWidth = (width - 2).coerceAtLeast(44)
        val (composerTop, composerMid, composerBot, composerCursorCol) = chrome.buildComposerBox(this, composerWidth - 4)
        val viewportHeight = (height - 7).coerceAtLeast(4).also { lastViewportHeight = it }
        val viewportRows = buildViewportRows(width, viewportHeight)
        applySlashPopup(viewportRows, composerWidth, viewportHeight)
        val (cRow, cCol, cVis) = applyModalOverlay(viewportRows, width, viewportHeight, height - 3, composerCursorCol, !turnRunning)
        val allRows = buildList(height) {
            add(chrome.padToWidth(chrome.buildHeaderRow(this@FullScreenTuiModel, width), width))
            add(chrome.padToWidth(theme.border("─".repeat(width)), width))
            viewportRows.forEach { add(chrome.padToWidth(it, width)) }
            add(chrome.padToWidth(" $composerTop", width))
            add(chrome.padToWidth(" $composerMid", width))
            add(chrome.padToWidth(" $composerBot", width))
            add(chrome.padToWidth(chrome.buildTelemetryFooterRow(this@FullScreenTuiModel, width), width))
            add(chrome.padToWidth(chrome.buildSessionFooterRow(this@FullScreenTuiModel, width), width))
        }
        return FullScreenFrame(allRows, cRow.coerceIn(1, height), cCol.coerceIn(1, width), cVis)
    }

    private fun applySanitizedEvent(event: TuiTraceEvent) {
        val wasAtBottom = scrollOffset == 0
        when (event) {
            is TuiTraceEvent.TurnStarted -> spinnerLabel = "Thinking…"
            is TuiTraceEvent.ReasoningDelta -> { spinnerLabel = "Reasoning…"; findOrCreateAssistant(event.itemId).reasoning.append(event.text) }
            is TuiTraceEvent.TextDelta -> applyTextDelta(event)
            is TuiTraceEvent.AssistantMessage -> applyAssistantMessage(event)
            is TuiTraceEvent.ToolStarted -> applyToolStarted(event)
            is TuiTraceEvent.ToolOutputDelta -> if (event.itemId !in internalTools) findTool(event.itemId)?.streamedOutput?.append(event.text)
            is TuiTraceEvent.ToolCompleted -> applyToolCompleted(event)
            is TuiTraceEvent.FileChanged -> entries += TranscriptEntry.FileChange(event.path, event.added, event.removed)
            is TuiTraceEvent.OutputInvalidated -> applyInvalidated(event)
            is TuiTraceEvent.QuestionAsked -> entries += TranscriptEntry.Notice("? ${event.text}", NoticeKind.WARN)
            is TuiTraceEvent.Notice -> if (!event.noticeKind.equals("workspace_changed", true)) entries += TranscriptEntry.Notice("[${event.noticeKind.lowercase()}] ${event.message}", NoticeKind.INFO)
            is TuiTraceEvent.UsageSnapshot -> applyUsageSnapshot(event.usage)
            is TuiTraceEvent.TurnFailed -> { errorAlreadyShownForTurn = true; entries += TranscriptEntry.Notice("[${event.code}] ${event.message}", NoticeKind.ERROR) }
            else -> Unit
        }
        if (wasAtBottom) scrollOffset = 0
    }

    private fun applyTextDelta(event: TuiTraceEvent.TextDelta) {
        spinnerLabel = "Responding…"
        val block = findOrCreateAssistant(event.itemId)
        block.streamed = true; block.text.append(event.text)
        event.attemptId?.let { att -> streamedItemsByAttempt.getOrPut(att) { mutableSetOf() }.add(event.itemId) }
    }

    private fun applyAssistantMessage(event: TuiTraceEvent.AssistantMessage) {
        val block = findOrCreateAssistant(event.itemId)
        if (!block.streamed && event.text.isNotBlank()) { block.text.setLength(0); block.text.append(event.text) }
        block.completed = true
    }

    private fun applyToolStarted(event: TuiTraceEvent.ToolStarted) {
        if (event.internal) { internalTools += event.itemId; return }
        spinnerLabel = "Running ${event.tool}…"
        entries += TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.arguments))
    }

    private fun applyToolCompleted(event: TuiTraceEvent.ToolCompleted) {
        if (internalTools.remove(event.itemId) || event.internal) return
        spinnerLabel = "Thinking…"
        val tool = findTool(event.itemId) ?: TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.arguments)).also { entries += it }
        tool.status = event.status; tool.finalOutput = event.output; tool.diff = event.output?.let(chrome::extractDiffField)
    }

    private fun applyInvalidated(event: TuiTraceEvent.OutputInvalidated) {
        val invalidIds = event.itemIds.toSet() + streamedItemsByAttempt.remove(event.attemptId).orEmpty()
        entries.removeAll { it is TranscriptEntry.AssistantBlock && it.itemId in invalidIds }
        entries += TranscriptEntry.Notice("Retrying response (${event.reason})…", NoticeKind.WARN)
    }

    private fun applyUsageSnapshot(usage: UsageDto) {
        lastUsage = usage
        if (usage.outputTokens > 0) liveOutputTokens = usage.outputTokens
        val liveCtx = usage.inputTokens + usage.outputTokens
        if (liveCtx > 0) contextUsedTokens = liveCtx
    }

    private fun buildViewportRows(width: Int, viewportHeight: Int): MutableList<String> {
        val rows = MutableList(viewportHeight) { "" }
        if (entries.isEmpty()) {
            lastTotalContentLines = 0; scrollOffset = 0
            val hero = chrome.buildHeroWelcome(this, width)
            val startRow = ((viewportHeight - hero.size) / 2).coerceAtLeast(0)
            hero.forEachIndexed { idx, line -> if (startRow + idx < viewportHeight) rows[startRow + idx] = line }
            return rows
        }
        val allLines = transcriptRenderer.renderEntries(entries, (width - 5).coerceAtLeast(36))
        lastTotalContentLines = allLines.size
        val maxScroll = (allLines.size - viewportHeight).coerceAtLeast(0)
        if (scrollOffset > maxScroll) scrollOffset = maxScroll
        val endIdx = (allLines.size - scrollOffset).coerceAtLeast(0)
        val visible = allLines.subList((endIdx - viewportHeight).coerceAtLeast(0), endIdx)
        paintScrollableRows(rows, visible, (viewportHeight - visible.size).coerceAtLeast(0), width, viewportHeight, allLines.size, maxScroll)
        return rows
    }

    private fun paintScrollableRows(
        rows: MutableList<String>, visible: List<String>, padTop: Int,
        width: Int, viewportHeight: Int, totalLines: Int, maxScroll: Int,
    ) {
        val showScrollbar = totalLines > viewportHeight
        val thumbSize = if (showScrollbar) ((viewportHeight.toDouble() / totalLines) * viewportHeight).toInt().coerceIn(1, viewportHeight) else 0
        val thumbStart = if (showScrollbar && maxScroll > 0) {
            (((maxScroll - scrollOffset).toDouble() / maxScroll) * (viewportHeight - thumbSize)).toInt().coerceIn(0, viewportHeight - thumbSize)
        } else 0
        for (r in 0 until viewportHeight) {
            val contentLine = if (r >= padTop) "  " + visible[r - padTop] else ""
            rows[r] = if (showScrollbar) {
                val bar = if (r in thumbStart until (thumbStart + thumbSize)) theme.accent("┃") else theme.border("│")
                chrome.padToWidth(contentLine, width - 2) + " " + bar
            } else chrome.padToWidth(contentLine, width)
        }
        if (scrollOffset > 0 && viewportHeight >= 2) {
            val pill = theme.warn(" ↓ $scrollOffset newer lines · PgDn / wheel / End ")
            rows[viewportHeight - 1] = " ".repeat((width - TuiTheme.visibleWidth(pill) - 3).coerceAtLeast(2)) + pill
        }
    }

    private fun applySlashPopup(viewportRows: MutableList<String>, composerWidth: Int, viewportHeight: Int) {
        val matches = slashMatches()
        if (matches.isEmpty()) return
        if (slashSelectedIndex >= matches.size) slashSelectedIndex = matches.lastIndex
        val visibleCount = ((viewportHeight - 1).coerceIn(4, 11) - 2).coerceIn(1, 9)
        val scrollStart = FullScreenModalRenderer.computeWindowStart(matches.size, visibleCount, slashSelectedIndex)
        val inner = composerWidth - 4
        val body = matches.subList(scrollStart, (scrollStart + visibleCount).coerceAtMost(matches.size)).mapIndexed { off, (cmd, desc) ->
            val selected = scrollStart + off == slashSelectedIndex
            val prefix = if (selected) "❯ " else "  "
            val plainDesc = TuiTheme.truncatePlain(desc, (inner - 15).coerceAtLeast(10))
            if (selected) {
                val full = "$prefix${cmd.padEnd(13)}$plainDesc"
                theme.selectedRow(full + " ".repeat((inner - TuiTheme.displayWidth(full)).coerceAtLeast(0)))
            } else "$prefix${theme.accent(cmd.padEnd(13))}${theme.dim(plainDesc)}"
        } + listOf(theme.dim("↑↓ select · tab complete · enter run · esc dismiss"))
        val popupBox = theme.box(title = "Commands", lines = body, width = composerWidth)
        val startRow = (viewportHeight - popupBox.size).coerceAtLeast(0)
        popupBox.forEachIndexed { i, line -> if (startRow + i < viewportHeight) viewportRows[startRow + i] = " $line" }
    }

    private fun applyModalOverlay(
        viewportRows: MutableList<String>, width: Int, viewportHeight: Int,
        defaultRow: Int, defaultCol: Int, defaultVis: Boolean,
    ): Triple<Int, Int, Boolean> {
        val activeModal = modal ?: return Triple(defaultRow, defaultCol, defaultVis)
        val modalWidth = (width - 6).coerceIn(50, 84)
        val (modalLines, cursorOff) = modalRenderer.render(activeModal, modalWidth, (viewportHeight - 1).coerceAtLeast(5), spinnerTick)
        val leftMargin = ((width - modalWidth) / 2).coerceAtLeast(1)
        val topMargin = ((viewportHeight - modalLines.size) / 2).coerceAtLeast(0)
        modalLines.forEachIndexed { idx, line ->
            val row = topMargin + idx
            if (row in 0 until viewportHeight) viewportRows[row] = " ".repeat(leftMargin) + line
        }
        return if (cursorOff != null) Triple(2 + topMargin + cursorOff.first + 1, leftMargin + cursorOff.second + 1, true)
        else Triple(defaultRow, defaultCol, false)
    }

    private fun findOrCreateAssistant(itemId: String): TranscriptEntry.AssistantBlock =
        entries.asReversed().filterIsInstance<TranscriptEntry.AssistantBlock>().firstOrNull { it.itemId == itemId }
            ?: TranscriptEntry.AssistantBlock(itemId).also { entries += it }

    private fun findTool(itemId: String): TranscriptEntry.ToolBlock? =
        entries.asReversed().filterIsInstance<TranscriptEntry.ToolBlock>().firstOrNull { it.itemId == itemId }

    private fun summarizeTitle(raw: String): String = raw.replace(Regex("\\s+"), " ").trim().let { if (it.length <= 48) it else it.take(47).trimEnd() + "…" }

    companion object {
        val SLASH_COMMANDS = listOf(
            "/connect" to "Connect provider, endpoint, API key & fetch models",
            "/models" to "Switch model or fetch live models from endpoint",
            "/reasoning" to "Adjust thinking / reasoning effort (off..max)",
            "/endpoint" to "Switch wire protocol endpoint",
            "/config" to "View, edit, or reload config.json",
            "/status" to "Show model, effort, context & session info",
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
    }
}
