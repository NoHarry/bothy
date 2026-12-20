package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.DesktopProcessItemDto
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult

/** Pure, deterministic state and layout engine for Bothy's full-screen TUI. */
internal class FullScreenTuiModel(
    val theme: TuiTheme,
    private val redactor: TuiRedactor,
    var endpointLabel: String = "in-process",
    val swarmState: TuiSwarmState = TuiSwarmState(),
) {
    private val transcriptRenderer = FullScreenTranscriptRenderer(theme, redactor)
    private val modalRenderer = FullScreenModalRenderer(theme)
    private val chrome = FullScreenChrome(theme)
    internal val swarmPanel = FullScreenSwarmPanel(theme, redactor)
    internal val speedMeter = TuiSpeedMeter()
    internal val subagentTracker = TuiSubagentTracker()
    internal val todoTracker = TuiTodoTracker()
    internal val filePicker = TuiFilePicker()
    private val topDock = TuiTopDockRenderer(theme)
    var swarmPanelOpen: Boolean = false
    var todoCollapsed: Boolean = false
    var showDetails: Boolean = false
    var planMode: Boolean = false
    var discoveredSkills: List<DesktopSkillItemDto> = emptyList()
    val queuedFollowUps: ArrayDeque<String> = ArrayDeque()
    var inspectedAgent: TuiDockAgent? = null
    private val inspectedEntryList = mutableListOf<TranscriptEntry>()
    private val inspectedSeenItemIds = mutableSetOf<String>()
    val inspectedEntries: List<TranscriptEntry> get() = inspectedEntryList
    var inspectedLoading: Boolean = false
    var inspectedError: String? = null
    var hitZones: List<TuiHitZone> = emptyList()
        private set

    var serverVersion: String = "0.1.0"
    var workspaceDir: String = ""
    var activeSessionId: String = ""
    var sessionTitle: String? = null
    var activeProvider: String = ""
    var activeModel: String = ""
    var activeBaseUrl: String = ""
    var activeWire: String = ""
    val displayProvider: String get() = TuiConfigCommands.displayProviderLabel(activeProvider, activeBaseUrl)
    var reasoningEffort: String? = null
    var contextWindowTokens: Long? = null
    var contextUsedTokens: Int = 0
    private var latestRoundContextTokens: Int = 0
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
    var fileSelectedIndex: Int = 0
    private var fileDismissedTokenStart: Int? = null
    private var composerScrollRow: Int = 0
    private var lastComposerAvailCols: Int = 72
    private var preferredCursorCol: Int? = null

    var turnRunning: Boolean = false
    var spinnerLabel: String = "Thinking…"
    private var draftingToolName: String? = null
    private var draftingToolChars: Long = 0L
    var turnStartedAtMillis: Long = 0L
    var spinnerTick: Int = 0
    private var errorAlreadyShownForTurn: Boolean = false
    var scrollOffset: Int = 0
    private var lastViewportHeight: Int = 16
    private var lastTotalContentLines: Int = 0
    var modal: FullScreenModal? = null
    var selection: TuiSelectionState? = null
    var transientToast: String? = null
    var lastRenderedRows: List<String> = emptyList()
        private set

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
        contextWindowTokens = snapshot.contextWindowTokens
        applyConfig(snapshot.config, updatePolicy = false)
        planMode = snapshot.planMode
        approvalMode = policy
    }

    fun applyWorkspaceStatus(ws: WorkspaceStatusResult?) {
        if (ws == null) return
        if (ws.contextWindowTokens != null) contextWindowTokens = ws.contextWindowTokens
        planMode = ws.planMode
    }

    fun applyConfig(config: ConfigSnapshotDto, updatePolicy: Boolean = false) {
        activeProvider = config.providerId
        activeModel = config.model
        activeBaseUrl = config.baseUrl
        activeWire = config.wire
        reasoningEffort = config.reasoningEffort
        modelReady = config.model.isNotBlank() && (config.hasApiKey || isLocalOrMock(config))
        sandboxStatus = when (config.sandboxMode) {
            SandboxMode.OFF -> "unsandboxed"
            SandboxMode.STRICT -> "strict"
            SandboxMode.AUTO -> "auto"
        }
        if (updatePolicy) approvalMode = config.approvalMode
        planMode = config.planMode
    }

    fun resetSessionState(sessionId: String, title: String? = null) {
        activeSessionId = sessionId; sessionTitle = title?.takeIf { it.isNotBlank() }; pendingQuestionId = null
        contextUsedTokens = 0; latestRoundContextTokens = 0; lastOutputTokensPerSec = null; liveOutputTokens = 0
        queuedFollowUps.clear()
        swarmState.reset(sessionId); subagentTracker.clear(); todoTracker.clear(); selectMainView()
    }

    fun enqueueFollowUp(text: String) { if (text.isNotBlank()) queuedFollowUps.addLast(text) }
    fun dequeueFollowUp(): String? = queuedFollowUps.removeFirstOrNull()
    fun clearFollowUps(): Int = queuedFollowUps.size.also { queuedFollowUps.clear() }

    fun dockAgents(): List<TuiDockAgent> = topDock.collectAgents(swarmState.snapshot(), subagentTracker.all())
    fun activeTodos(): List<TuiTodoItem> = todoTracker.activeTodos(swarmState.snapshot().tasks)
    fun hitZoneAt(row: Int, col: Int): TuiClickAction? = hitZones.firstOrNull { it.contains(row, col) }?.action

    fun selectMainView() {
        inspectedAgent = null; inspectedEntryList.clear(); inspectedSeenItemIds.clear()
        inspectedLoading = false; inspectedError = null
        swarmPanelOpen = false; scrollOffset = 0
    }

    fun beginInspectAgent(agent: TuiDockAgent) {
        val switching = inspectedAgent?.sessionId != agent.sessionId
        inspectedAgent = agent; inspectedLoading = switching || inspectedEntryList.isEmpty()
        inspectedError = null; swarmPanelOpen = false
        if (switching) { inspectedEntryList.clear(); inspectedSeenItemIds.clear(); scrollOffset = 0 }
    }

    fun applyInspectedSession(agentSessionId: String, items: List<SessionItemDto>) {
        val cur = inspectedAgent ?: return
        if (cur.sessionId != agentSessionId) return
        val refreshed = dockAgents().firstOrNull { it.sessionId == agentSessionId } ?: cur
        inspectedAgent = refreshed
        inspectedEntryList.clear()
        inspectedSeenItemIds.clear()
        items.forEach { inspectedSeenItemIds += it.itemId }
        inspectedEntryList.addAll(projectInspectedSessionItems(items, chrome, redactor))
        inspectedLoading = false; inspectedError = null
    }

    fun applyInspectedUserMessage(agentSessionId: String, itemId: String, text: String) {
        if (inspectedAgent?.sessionId != agentSessionId) return
        if (!inspectedSeenItemIds.add(itemId)) return
        val wasAtBottom = scrollOffset == 0
        inspectedEntryList += TranscriptEntry.UserMessage(redactor.clean(text))
        inspectedLoading = false; inspectedError = null
        if (wasAtBottom) scrollOffset = 0
    }

    fun applyInspectedTraceEvent(agentSessionId: String, rawEvent: TuiTraceEvent) {
        if (inspectedAgent?.sessionId != agentSessionId) return
        val wasAtBottom = scrollOffset == 0
        val event = redactor.cleanEvent(rawEvent)
        applyInspectedEventToEntries(event)
        inspectedLoading = false; inspectedError = null
        if (wasAtBottom) scrollOffset = 0
    }

    private fun applyInspectedEventToEntries(event: TuiTraceEvent) {
        when (event) {
            is TuiTraceEvent.ReasoningDelta -> {
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                if (block.reasoningStartedAtMs == 0L) block.reasoningStartedAtMs = System.currentTimeMillis()
                block.reasoning.append(event.text)
            }
            is TuiTraceEvent.ReasoningCompleted -> {
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                if (!event.finalText.isNullOrBlank()) { block.reasoning.setLength(0); block.reasoning.append(event.finalText) }
                block.reasoningCompleted = true
            }
            is TuiTraceEvent.TextDelta -> {
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                block.streamed = true; block.text.append(event.text)
            }
            is TuiTraceEvent.AssistantMessage -> {
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                if (!block.streamed && event.text.isNotBlank()) { block.text.setLength(0); block.text.append(event.text) }
                block.completed = true
            }
            is TuiTraceEvent.ToolStarted -> if (!event.internal && findToolIn(inspectedEntryList, event.itemId) == null) {
                inspectedEntryList += TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments))
            }
            is TuiTraceEvent.ToolOutputDelta -> findToolIn(inspectedEntryList, event.itemId)?.streamedOutput?.append(event.text)
            is TuiTraceEvent.ToolCompleted -> if (!event.internal) {
                val tool = findToolIn(inspectedEntryList, event.itemId)
                    ?: TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments)).also { inspectedEntryList += it }
                tool.status = event.status; tool.finalOutput = event.output; tool.diff = event.output?.let(chrome::extractDiffField)
                tool.durationMs = (System.currentTimeMillis() - tool.startedAtMs).coerceAtLeast(0L)
            }
            is TuiTraceEvent.FileChanged -> inspectedEntryList += TranscriptEntry.FileChange(event.path, event.added, event.removed)
            is TuiTraceEvent.Notice -> inspectedEntryList += TranscriptEntry.Notice("[${event.noticeKind.lowercase()}] ${event.message}", NoticeKind.INFO)
            is TuiTraceEvent.OutputInvalidated -> inspectedEntryList.removeAll { it is TranscriptEntry.AssistantBlock && it.itemId in event.itemIds }
            else -> Unit
        }
    }

    fun failInspectAgent(agentSessionId: String, message: String) {
        if (inspectedAgent?.sessionId != agentSessionId) return
        inspectedLoading = false; inspectedError = redactor.clean(message)
    }

    fun activeThinkingLines(): Int {
        val active = entries.asReversed().filterIsInstance<TranscriptEntry.AssistantBlock>()
            .firstOrNull { !it.reasoningCompleted && !it.completed && it.text.isEmpty() && it.reasoning.isNotEmpty() }
            ?: return 0
        return active.reasoning.toString().trim().count { it == '\n' } + 1
    }

    fun toggleSwarmPanel(): Boolean { swarmPanelOpen = !swarmPanelOpen; scrollOffset = 0; return swarmPanelOpen }
    fun toggleDetails(): Boolean { showDetails = !showDetails; return showDetails }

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
        if (sessionTitle.isNullOrBlank()) sessionTitle = deriveTuiSessionTitle(prompt)
        entries += TranscriptEntry.UserMessage(prompt); scrollOffset = 0
    }
    fun appendNotice(text: String, kind: NoticeKind = NoticeKind.INFO) { entries += TranscriptEntry.Notice(redactor.clean(text), kind); scrollOffset = 0 }
    fun appendInfoCard(title: String, lines: List<String>) { entries += TranscriptEntry.InfoCard(title, lines.map(redactor::clean)); scrollOffset = 0 }

    fun startTurnUi() {
        turnRunning = true; spinnerLabel = "Thinking…"; draftingToolName = null; draftingToolChars = 0L; turnStartedAtMillis = System.currentTimeMillis()
        speedMeter.startTurn(turnStartedAtMillis)
        liveOutputTokens = 0; latestRoundContextTokens = 0; errorAlreadyShownForTurn = false; internalTools.clear(); streamedItemsByAttempt.clear(); scrollOffset = 0
    }

    fun onTraceEvent(event: TuiTraceEvent) = streamSanitizer.onEvent(event)

    fun finishTurnUi(summary: TuiTurnSummary) {
        streamSanitizer.finish(); turnRunning = false; draftingToolName = null; draftingToolChars = 0L; pendingQuestionId = summary.pendingQuestionId
        closeOpenReasoning()
        lastUsage = summary.usage
        val roundCtx = latestRoundContextTokens
        if (roundCtx > 0) {
            contextUsedTokens = roundCtx
        } else {
            val used = summary.usage.inputTokens + summary.usage.outputTokens
            if (used > 0) contextUsedTokens = used
        }
        val genRate = speedMeter.finishTurn(summary.usage, summary.durationMs)
        if (genRate != null && genRate > 0.0) lastOutputTokensPerSec = genRate
        summary.sessionTitle?.takeIf { it.isNotBlank() }?.let { sessionTitle = it }
        entries += TranscriptEntry.TurnFooter(summary, genRate)
        if (summary.errorMessage != null && !errorAlreadyShownForTurn) {
            appendNotice("${summary.errorCode?.let { "[$it] " }.orEmpty()}${summary.errorMessage}", NoticeKind.ERROR)
            errorAlreadyShownForTurn = true
        }
        if (scrollOffset == 0) scrollOffset = 0
    }

    fun buildConfigCardLines(config: ConfigSnapshotDto, workspace: WorkspaceStatusResult?): List<String> =
        transcriptRenderer.buildConfigCardLines(config, workspace)
    fun buildUsageCardLines(usage: UsageDto = lastUsage): List<String> = transcriptRenderer.buildUsageCardLines(usage)
    fun buildSessionsCardLines(page: SessionPageDto): List<String> = transcriptRenderer.buildSessionsCardLines(page, activeSessionId)
    fun buildCheckpointsCardLines(checkpoints: List<CheckpointSummaryDto>): List<String> = transcriptRenderer.buildCheckpointsCardLines(checkpoints)
    fun buildTasksCardLines(processes: List<DesktopProcessItemDto>): List<String> = transcriptRenderer.buildTasksCardLines(processes)
    fun buildSkillsCardLines(skills: List<DesktopSkillItemDto> = discoveredSkills): List<String> = transcriptRenderer.buildSkillsCardLines(skills)
    fun buildHelpCardLines(): List<String> = transcriptRenderer.buildHelpCardLines(SLASH_COMMANDS)

    fun updateDiscoveredSkills(skills: List<DesktopSkillItemDto>) {
        discoveredSkills = skills
        slashSelectedIndex = 0
    }

    fun allSlashCommands(): List<Pair<String, String>> =
        TuiSlashCommands.mergeWithSkills(SLASH_COMMANDS, discoveredSkills)

    fun slashMatches(): List<Pair<String, String>> {
        if (modal != null || turnRunning || slashDismissed) return emptyList()
        if (!inputText.startsWith("/") || inputText.contains(' ') || inputText.contains('\n')) return emptyList()
        val q = inputText.lowercase()
        val needle = q.removePrefix("/")
        val allCommands = allSlashCommands()
        val prefixMatches = allCommands.filter { (cmd, _) -> cmd.lowercase().startsWith(q) }
        val descMatches = if (needle.isNotEmpty()) allCommands.filter { (cmd, desc) -> !cmd.lowercase().startsWith(q) && desc.lowercase().contains(needle) } else emptyList()
        return prefixMatches + descMatches
    }

    val isSlashPopupOpen: Boolean get() = slashMatches().isNotEmpty()

    fun activeAtToken(): AtMentionToken? {
        if (modal != null) return null
        val tok = TuiFilePicker.findAtMentionToken(inputText, cursorIndex)
        if (tok == null || tok.startIndex != fileDismissedTokenStart) fileDismissedTokenStart = null
        if (tok != null && tok.startIndex == fileDismissedTokenStart) return null
        return tok
    }

    fun fileMatches(): List<String> {
        val tok = activeAtToken() ?: return emptyList()
        return filePicker.match(workspaceDir, tok.query)
    }

    val isFilePopupOpen: Boolean
        get() {
            if (isSlashPopupOpen) return false
            val tok = activeAtToken() ?: return false
            return tok.query.isEmpty() || filePicker.match(workspaceDir, tok.query).isNotEmpty()
        }

    fun dismissFilePopup() {
        fileDismissedTokenStart = TuiFilePicker.findAtMentionToken(inputText, cursorIndex)?.startIndex
    }

    fun acceptFileSelection(): Boolean {
        val tok = activeAtToken() ?: return false
        val matches = filePicker.match(workspaceDir, tok.query)
        val picked = matches.getOrNull(fileSelectedIndex.coerceIn(0, (matches.size - 1).coerceAtLeast(0))) ?: return false
        val needsSpace = tok.endIndex >= inputText.length || !inputText[tok.endIndex].isWhitespace()
        val replacement = "@$picked" + if (needsSpace) " " else ""
        inputText = inputText.substring(0, tok.startIndex) + replacement + inputText.substring(tok.endIndex)
        cursorIndex = tok.startIndex + replacement.length
        fileSelectedIndex = 0; fileDismissedTokenStart = null; preferredCursorCol = null
        return true
    }
    fun clearSelection() { selection = null }
    fun beginSelection(col: Int, row: Int) { selection = TuiSelectionState(TuiCellPos(row, col), TuiCellPos(row, col), dragging = true) }
    fun updateSelection(col: Int, row: Int) {
        val cur = selection ?: return
        if (cur.dragging) selection = cur.copy(focus = TuiCellPos(row, col))
    }
    fun finishSelection(col: Int, row: Int): String? {
        val cur = selection ?: return null
        val finished = cur.copy(focus = TuiCellPos(row, col), dragging = false)
        if (finished.isEmpty) { selection = null; return null }
        val text = TuiSelection.extractText(lastRenderedRows, finished)
        selection = if (text.isNotEmpty()) finished else null
        return text.takeIf { it.isNotEmpty() }
    }

    fun scrollUp(lines: Int) { scrollOffset = (scrollOffset + lines).coerceAtMost((lastTotalContentLines - lastViewportHeight).coerceAtLeast(0)) }
    fun scrollDown(lines: Int) { scrollOffset = (scrollOffset - lines).coerceAtLeast(0) }
    fun scrollToBottom() { scrollOffset = 0 }

    fun insertInput(text: String) {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n')
        inputText = inputText.substring(0, cursorIndex) + clean + inputText.substring(cursorIndex)
        cursorIndex += clean.length
        slashDismissed = false; slashSelectedIndex = 0; fileSelectedIndex = 0; historyNavIndex = -1; preferredCursorCol = null
    }

    fun backspaceInput() {
        if (cursorIndex <= 0) return
        inputText = inputText.substring(0, cursorIndex - 1) + inputText.substring(cursorIndex)
        cursorIndex--; slashDismissed = false; slashSelectedIndex = 0; fileSelectedIndex = 0; preferredCursorCol = null
    }

    fun deleteForwardInput() {
        if (cursorIndex >= inputText.length) return
        inputText = inputText.substring(0, cursorIndex) + inputText.substring(cursorIndex + 1)
        slashDismissed = false; slashSelectedIndex = 0; fileSelectedIndex = 0; preferredCursorCol = null
    }

    fun deleteWordBackward() {
        if (cursorIndex <= 0) return
        var i = cursorIndex
        while (i > 0 && inputText[i - 1].isWhitespace()) i--
        while (i > 0 && !inputText[i - 1].isWhitespace()) i--
        inputText = inputText.substring(0, i) + inputText.substring(cursorIndex)
        cursorIndex = i; slashDismissed = false; slashSelectedIndex = 0; fileSelectedIndex = 0; preferredCursorCol = null
    }

    fun clearInput() {
        inputText = ""; cursorIndex = 0; composerScrollRow = 0; preferredCursorCol = null
        slashDismissed = false; slashSelectedIndex = 0; fileSelectedIndex = 0; fileDismissedTokenStart = null; historyNavIndex = -1
    }

    fun moveCursorLeft() { if (cursorIndex > 0) cursorIndex--; preferredCursorCol = null }
    fun moveCursorRight() { if (cursorIndex < inputText.length) cursorIndex++; preferredCursorCol = null }
    fun moveCursorHome() { cursorIndex = TuiMultilineComposer.lineHome(inputText, cursorIndex); preferredCursorCol = null }
    fun moveCursorEnd() { cursorIndex = TuiMultilineComposer.lineEnd(inputText, cursorIndex); preferredCursorCol = null }

    fun moveCursorUpOrHistory() {
        val moved = TuiMultilineComposer.moveVertical(inputText, cursorIndex, lastComposerAvailCols, deltaRow = -1, preferredCol = preferredCursorCol)
        if (moved != null) {
            cursorIndex = moved.first; preferredCursorCol = moved.second
        } else {
            preferredCursorCol = null; historyPrev()
        }
    }

    fun moveCursorDownOrHistory() {
        val moved = TuiMultilineComposer.moveVertical(inputText, cursorIndex, lastComposerAvailCols, deltaRow = 1, preferredCol = preferredCursorCol)
        if (moved != null) {
            cursorIndex = moved.first; preferredCursorCol = moved.second
        } else {
            preferredCursorCol = null; historyNext()
        }
    }

    internal fun syncComposerScroll(totalRows: Int, visLines: Int, cursorRow: Int, availCols: Int): Int {
        lastComposerAvailCols = availCols
        composerScrollRow = TuiMultilineComposer.clampWindowStart(totalRows, visLines, cursorRow, composerScrollRow)
        return composerScrollRow
    }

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
        val contentWidth = editorialColumnWidth(width)
        val leftMargin = editorialLeftMargin(width, contentWidth)
        val composerWidth = (contentWidth + 2).coerceIn(44, width - 2)
        val composerLeftPad = ((width - composerWidth) / 2).coerceAtLeast(1)
        val liveAgents = dockAgents()
        inspectedAgent?.let { cur -> liveAgents.firstOrNull { it.sessionId == cur.sessionId }?.let { inspectedAgent = it } }
        val dock = topDock.render(liveAgents, activeTodos(), inspectedAgent, swarmPanelOpen, todoCollapsed, width, height, composerWidth, composerLeftPad, startRow = 3)
        val maxComposerLines = (height - 10 - dock.rows.size).coerceIn(1, TuiMultilineComposer.MAX_VISIBLE_LINES)
        val composerBox = chrome.buildMultilineComposerBox(this, composerWidth - 4, maxComposerLines)
        val composerVisLines = (composerBox.rows.size - 2).coerceAtLeast(1)
        val composerCursorCol = composerLeftPad + composerBox.cursorColOffset - 1
        val viewportTopRow = 2 + dock.rows.size
        val viewportHeight = (height - 7 - dock.rows.size - composerVisLines).coerceAtLeast(3).also { lastViewportHeight = it }
        val viewportRows = buildViewportRows(width, viewportHeight, contentWidth, leftMargin)
        applyFloatingPopups(viewportRows, composerWidth, composerLeftPad, viewportHeight)
        val defaultCursorRow = viewportTopRow + viewportRows.size + 3 + composerBox.cursorVisRow
        val (cRow, cCol, cVis) = applyModalOverlay(viewportRows, width, viewportHeight, viewportTopRow, defaultCursorRow, composerCursorCol, true)
        val allRows = assembleFrameRows(width, height, dock.rows, viewportRows, composerBox.rows, composerLeftPad)
        hitZones = dock.hitZones + buildThoughtHitZones(viewportRows, viewportTopRow, width)
        lastRenderedRows = allRows
        val highlighted = TuiSelection.applyHighlight(allRows, selection, theme.ansi)
        return FullScreenFrame(highlighted, cRow.coerceIn(1, height), cCol.coerceIn(1, width), cVis)
    }

    private fun assembleFrameRows(
        width: Int,
        height: Int,
        dockRows: List<String>,
        viewportRows: List<String>,
        composerRows: List<String>,
        composerLeftPad: Int,
    ): List<String> {
        val padStr = " ".repeat(composerLeftPad)
        return buildList(height) {
            add(chrome.padToWidth(chrome.buildHeaderRow(this@FullScreenTuiModel, width), width))
            add(chrome.padToWidth(theme.border("─".repeat(width)), width))
            dockRows.forEach { add(chrome.padToWidth(it, width)) }
            viewportRows.forEach { add(chrome.padToWidth(it, width)) }
            add(chrome.padToWidth(chrome.buildActivityRow(this@FullScreenTuiModel, width), width))
            composerRows.forEach { add(chrome.padToWidth("$padStr$it", width)) }
            add(chrome.padToWidth(chrome.buildTelemetryFooterRow(this@FullScreenTuiModel, width), width))
            add(chrome.padToWidth(chrome.buildSessionFooterRow(this@FullScreenTuiModel, width), width))
        }
    }

    private fun applyFloatingPopups(viewportRows: MutableList<String>, composerWidth: Int, composerLeftPad: Int, viewportHeight: Int) {
        if (isSlashPopupOpen) applySlashPopup(viewportRows, composerWidth, composerLeftPad, viewportHeight)
        else if (isFilePopupOpen) applyFilePopup(viewportRows, composerWidth, composerLeftPad, viewportHeight)
    }

    private fun buildThoughtHitZones(viewportRows: List<String>, viewportTopRow: Int, width: Int): List<TuiHitZone> =
        viewportRows.mapIndexedNotNull { idx, row ->
            val plain = TuiTheme.stripAnsi(row).trimStart()
            if (plain.startsWith("▸ Thought (")) TuiHitZone(viewportTopRow + idx + 1, 1, width, TuiClickAction.ToggleDetails) else null
        }

    private fun editorialColumnWidth(width: Int): Int =
        if (width >= 112) (width - 8).coerceAtMost(100) else (width - 5).coerceAtLeast(36)

    private fun editorialLeftMargin(width: Int, contentWidth: Int): Int =
        if (width >= 112) ((width - contentWidth) / 2).coerceAtLeast(2) else 2

    private fun applySanitizedEvent(event: TuiTraceEvent) {
        val wasAtBottom = scrollOffset == 0
        when (event) {
            is TuiTraceEvent.TurnStarted -> spinnerLabel = "Thinking…"
            is TuiTraceEvent.ReasoningDelta -> applyReasoningDelta(event)
            is TuiTraceEvent.ReasoningCompleted -> applyReasoningCompleted(event)
            is TuiTraceEvent.TextDelta -> applyTextDelta(event)
            is TuiTraceEvent.AssistantMessage -> applyAssistantMessage(event)
            is TuiTraceEvent.ToolCallDrafting -> applyToolCallDrafting(event)
            is TuiTraceEvent.ToolStarted -> applyToolStarted(event)
            is TuiTraceEvent.ToolOutputDelta -> if (event.itemId !in internalTools) findTool(event.itemId)?.streamedOutput?.append(event.text)
            is TuiTraceEvent.ToolCompleted -> applyToolCompleted(event)
            is TuiTraceEvent.SubagentEvent -> applySubagentEvent(event)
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

    private fun applyReasoningDelta(event: TuiTraceEvent.ReasoningDelta) {
        draftingToolName = null; draftingToolChars = 0L
        spinnerLabel = "Thinking…"
        speedMeter.onGenerationDelta(event.text.length)
        val block = findOrCreateAssistant(event.itemId)
        if (block.reasoningStartedAtMs == 0L) block.reasoningStartedAtMs = System.currentTimeMillis()
        block.reasoning.append(event.text)
    }

    private fun applyReasoningCompleted(event: TuiTraceEvent.ReasoningCompleted) {
        val block = findOrCreateAssistant(event.itemId)
        if (!event.finalText.isNullOrBlank()) { block.reasoning.setLength(0); block.reasoning.append(event.finalText) }
        if (block.reasoningStartedAtMs > 0L && block.reasoningDurationMs == 0L) {
            block.reasoningDurationMs = (System.currentTimeMillis() - block.reasoningStartedAtMs).coerceAtLeast(0L)
        }
        block.reasoningCompleted = true
    }

    private fun applyTextDelta(event: TuiTraceEvent.TextDelta) {
        draftingToolName = null; draftingToolChars = 0L
        spinnerLabel = "Responding…"
        closeOpenReasoning()
        speedMeter.onGenerationDelta(event.text.length)
        val block = findOrCreateAssistant(event.itemId)
        block.streamed = true; block.text.append(event.text)
        event.attemptId?.let { att -> streamedItemsByAttempt.getOrPut(att) { mutableSetOf() }.add(event.itemId) }
    }

    private fun applyToolCallDrafting(event: TuiTraceEvent.ToolCallDrafting) {
        closeOpenReasoning()
        if (event.deltaChars > 0) speedMeter.onGenerationDelta(event.deltaChars)
        val cleanTool = event.tool.substringAfterLast("__").ifBlank { "tool" }
        if (draftingToolName != cleanTool) {
            draftingToolName = cleanTool
            draftingToolChars = 0L
        }
        draftingToolChars += event.deltaChars.coerceAtLeast(0)
        spinnerLabel = formatToolDraftingLabel(cleanTool, draftingToolChars)
    }

    private fun formatToolDraftingLabel(tool: String, chars: Long): String {
        val action = when (tool.lowercase()) {
            "write_file", "create_file" -> "Writing $tool"
            "edit_file", "apply_patch", "patch_file" -> "Editing $tool"
            "swarm_add", "spawn_subagent" -> "Drafting $tool"
            else -> "Preparing $tool"
        }
        val size = when {
            chars >= 1024L -> String.format(java.util.Locale.US, " · %.1f KB", chars / 1024.0)
            chars > 0L -> " · ${chars} B"
            else -> ""
        }
        return "$action…$size"
    }

    private fun applyAssistantMessage(event: TuiTraceEvent.AssistantMessage) {
        closeOpenReasoning()
        val block = findOrCreateAssistant(event.itemId)
        if (!block.streamed && event.text.isNotBlank()) { block.text.setLength(0); block.text.append(event.text) }
        block.completed = true
    }

    private fun applyToolStarted(event: TuiTraceEvent.ToolStarted) {
        if (event.internal) { internalTools += event.itemId; return }
        draftingToolName = null; draftingToolChars = 0L
        closeOpenReasoning()
        speedMeter.onToolStarted()
        spinnerLabel = formatToolSpinnerLabel(event.tool)
        entries += TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments))
    }

    private fun applyToolCompleted(event: TuiTraceEvent.ToolCompleted) {
        if (internalTools.remove(event.itemId) || event.internal) return
        speedMeter.onToolCompleted()
        todoTracker.updateFromToolCompletion(event.tool, event.status, event.output, event.arguments)
        spinnerLabel = "Thinking…"
        val tool = findTool(event.itemId) ?: TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments)).also { entries += it }
        tool.status = event.status; tool.finalOutput = event.output; tool.diff = event.output?.let(chrome::extractDiffField)
        tool.durationMs = (System.currentTimeMillis() - tool.startedAtMs).coerceAtLeast(0L)
    }

    private fun formatToolSpinnerLabel(rawTool: String): String = when (rawTool.substringAfterLast("__").lowercase()) {
        "swarm_wait" -> "Waiting for swarm…"
        "swarm_add", "spawn_subagent" -> "Spawning agent…"
        "await_subagent" -> "Waiting for subagent…"
        "update_todo" -> "Updating tasks…"
        "read_board" -> "Reading board…"
        "post_message" -> "Posting to board…"
        else -> "Running ${rawTool.substringAfterLast("__")}…"
    }

    private fun applySubagentEvent(event: TuiTraceEvent.SubagentEvent) {
        val rec = subagentTracker.onEvent(event)
        val existing = entries.asReversed().filterIsInstance<TranscriptEntry.SubagentBlock>().firstOrNull { it.childSessionId == rec.childSessionId }
        if (existing != null) {
            existing.label = rec.label; existing.status = rec.status; existing.finishedAtMs = rec.finishedAtMs
        } else {
            entries += TranscriptEntry.SubagentBlock(rec.childSessionId, rec.label, rec.status, rec.startedAtMs, rec.finishedAtMs)
        }
    }

    private fun closeOpenReasoning() {
        val now = System.currentTimeMillis()
        for (entry in entries) {
            if (entry is TranscriptEntry.AssistantBlock && entry.reasoning.isNotEmpty() && !entry.reasoningCompleted) {
                entry.reasoningCompleted = true
                if (entry.reasoningStartedAtMs > 0L && entry.reasoningDurationMs == 0L) {
                    entry.reasoningDurationMs = (now - entry.reasoningStartedAtMs).coerceAtLeast(0L)
                }
            }
        }
    }

    private fun applyInvalidated(event: TuiTraceEvent.OutputInvalidated) {
        val invalidIds = event.itemIds.toSet() + streamedItemsByAttempt.remove(event.attemptId).orEmpty()
        entries.removeAll { it is TranscriptEntry.AssistantBlock && it.itemId in invalidIds }
        entries += TranscriptEntry.Notice("Retrying response (${event.reason})…", NoticeKind.WARN)
    }

    private fun applyUsageSnapshot(usage: UsageDto) {
        lastUsage = usage
        speedMeter.onUsageSnapshot(usage)
        if (usage.outputTokens > 0) liveOutputTokens += usage.outputTokens
        val liveCtx = usage.inputTokens + usage.outputTokens
        if (liveCtx > 0) {
            latestRoundContextTokens = liveCtx
            contextUsedTokens = liveCtx
        }
    }

    private fun buildViewportRows(width: Int, viewportHeight: Int, contentWidth: Int, leftMargin: Int): MutableList<String> {
        val rows = MutableList(viewportHeight) { "" }
        if (swarmPanelOpen) {
            val panelLines = swarmPanel.renderLines(swarmState.snapshot(), contentWidth, subagentTracker.all())
            renderScrollableContent(rows, panelLines, width, leftMargin, viewportHeight)
            return rows
        }
        val inspected = inspectedAgent
        if (inspected != null) {
            val childLines = buildInspectedViewportLines(inspected, contentWidth)
            renderScrollableContent(rows, childLines, width, leftMargin, viewportHeight)
            return rows
        }
        if (entries.isEmpty()) {
            lastTotalContentLines = 0; scrollOffset = 0
            val hero = chrome.buildHeroWelcome(this, width)
            val startRow = ((viewportHeight - hero.size) / 2).coerceAtLeast(0)
            hero.forEachIndexed { idx, line -> if (startRow + idx < viewportHeight) rows[startRow + idx] = line }
            return rows
        }
        val allLines = transcriptRenderer.renderEntries(entries, contentWidth, showDetails)
        renderScrollableContent(rows, allLines, width, leftMargin, viewportHeight)
        return rows
    }

    private fun buildInspectedViewportLines(agent: TuiDockAgent, contentWidth: Int): List<String> {
        val boardCard = buildInspectedBoardCard(agent, swarmState.snapshot().messages, redactor)
        val combined = if (boardCard != null) inspectedEntryList + boardCard else inspectedEntryList
        return when {
            combined.isNotEmpty() -> transcriptRenderer.renderEntries(combined, contentWidth, showDetails)
            inspectedError != null -> listOf(theme.err("✗ Could not load ${agent.label}: $inspectedError"))
            inspectedLoading -> listOf(theme.dim("Loading ${agent.label} transcript…"))
            else -> listOf(theme.dim("${agent.label} (${agent.stateLabel}) has no recorded messages yet."))
        }
    }

    private fun renderScrollableContent(rows: MutableList<String>, allLines: List<String>, width: Int, leftMargin: Int, viewportHeight: Int) {
        val prevTotal = lastTotalContentLines
        lastTotalContentLines = allLines.size
        if (scrollOffset > 0 && prevTotal > 0 && allLines.size > prevTotal) {
            scrollOffset += (allLines.size - prevTotal)
        }
        val maxScroll = (allLines.size - viewportHeight).coerceAtLeast(0)
        if (scrollOffset > maxScroll) scrollOffset = maxScroll
        val endIdx = (allLines.size - scrollOffset).coerceAtLeast(0)
        val visible = allLines.subList((endIdx - viewportHeight).coerceAtLeast(0), endIdx)
        paintScrollableRows(rows, visible, padTop = 0, width, leftMargin, viewportHeight, allLines.size, maxScroll)
    }

    private fun paintScrollableRows(
        rows: MutableList<String>, visible: List<String>, padTop: Int,
        width: Int, leftMargin: Int, viewportHeight: Int, totalLines: Int, maxScroll: Int,
    ) {
        val showScrollbar = totalLines > viewportHeight
        val thumbSize = if (showScrollbar) ((viewportHeight.toDouble() / totalLines) * viewportHeight).toInt().coerceIn(1, viewportHeight) else 0
        val thumbStart = if (showScrollbar && maxScroll > 0) {
            (((maxScroll - scrollOffset).toDouble() / maxScroll) * (viewportHeight - thumbSize)).toInt().coerceIn(0, viewportHeight - thumbSize)
        } else 0
        val indent = " ".repeat(leftMargin)
        for (r in 0 until viewportHeight) {
            val idx = r - padTop
            val contentLine = if (idx in visible.indices) indent + visible[idx] else ""
            rows[r] = if (showScrollbar) {
                val bar = if (r in thumbStart until (thumbStart + thumbSize)) theme.accent("┃") else theme.border("│")
                chrome.padToWidth(contentLine, width - 2) + " " + bar
            } else chrome.padToWidth(contentLine, width)
        }
    }

    private fun applySlashPopup(viewportRows: MutableList<String>, composerWidth: Int, composerLeftPad: Int, viewportHeight: Int) {
        val matches = slashMatches()
        if (matches.isEmpty()) return
        if (slashSelectedIndex >= matches.size) slashSelectedIndex = matches.lastIndex
        val visibleCount = ((viewportHeight - 1).coerceIn(4, 11) - 2).coerceIn(1, 9)
        val scrollStart = FullScreenModalRenderer.computeWindowStart(matches.size, visibleCount, slashSelectedIndex)
        val inner = composerWidth - 4
        val slice = matches.subList(scrollStart, (scrollStart + visibleCount).coerceAtMost(matches.size))
        val cmdCol = (slice.maxOfOrNull { it.first.length } ?: 13).coerceIn(13, 24) + 1
        val body = slice.mapIndexed { off, (cmd, desc) ->
            val selected = scrollStart + off == slashSelectedIndex
            val prefix = if (selected) "❯ " else "  "
            val plainDesc = TuiTheme.truncatePlain(desc, (inner - cmdCol - 2).coerceAtLeast(10))
            if (selected) {
                val full = "$prefix${cmd.padEnd(cmdCol)}$plainDesc"
                theme.selectedRow(full + " ".repeat((inner - TuiTheme.displayWidth(full)).coerceAtLeast(0)))
            } else "$prefix${theme.accent(cmd.padEnd(cmdCol))}${theme.dim(plainDesc)}"
        } + listOf(theme.dim("↑↓ select · tab complete · enter run · esc dismiss"))
        val popupBox = theme.box(title = "Commands", lines = body, width = composerWidth)
        val startRow = (viewportHeight - popupBox.size).coerceAtLeast(0)
        val pad = " ".repeat(composerLeftPad)
        popupBox.forEachIndexed { i, line -> if (startRow + i < viewportHeight) viewportRows[startRow + i] = "$pad$line" }
    }

    private fun applyFilePopup(viewportRows: MutableList<String>, composerWidth: Int, composerLeftPad: Int, viewportHeight: Int) {
        val tok = activeAtToken() ?: return
        val matches = filePicker.match(workspaceDir, tok.query)
        if (matches.isEmpty() && tok.query.isNotEmpty()) return
        val inner = composerWidth - 4
        val body = if (matches.isEmpty()) {
            listOf(theme.dim("  No workspace files found"), theme.dim("esc dismiss"))
        } else {
            if (fileSelectedIndex >= matches.size) fileSelectedIndex = matches.lastIndex
            val visibleCount = ((viewportHeight - 1).coerceIn(4, 11) - 2).coerceIn(1, 9)
            val scrollStart = FullScreenModalRenderer.computeWindowStart(matches.size, visibleCount, fileSelectedIndex)
            matches.subList(scrollStart, (scrollStart + visibleCount).coerceAtMost(matches.size)).mapIndexed { off, path ->
                formatFilePopupRow(path, selected = scrollStart + off == fileSelectedIndex, inner = inner)
            } + listOf(theme.dim("↑↓ select · tab/enter insert · esc dismiss"))
        }
        val title = if (tok.query.isBlank()) "Files (${matches.size})" else "Files (@${tok.query})"
        val popupBox = theme.box(title = title, lines = body, width = composerWidth)
        val startRow = (viewportHeight - popupBox.size).coerceAtLeast(0)
        val pad = " ".repeat(composerLeftPad)
        popupBox.forEachIndexed { i, line -> if (startRow + i < viewportHeight) viewportRows[startRow + i] = "$pad$line" }
    }

    private fun formatFilePopupRow(path: String, selected: Boolean, inner: Int): String {
        val cleanPath = TuiTheme.truncatePlain(sanitizeTerminalText(path), (inner - 2).coerceAtLeast(10))
        if (selected) {
            val full = "❯ $cleanPath"
            return theme.selectedRow(full + " ".repeat((inner - TuiTheme.displayWidth(full)).coerceAtLeast(0)))
        }
        val slash = cleanPath.lastIndexOf('/')
        return if (slash >= 0) {
            "  ${theme.dim(cleanPath.substring(0, slash + 1))}${theme.accent(cleanPath.substring(slash + 1))}"
        } else {
            "  ${theme.accent(cleanPath)}"
        }
    }

    private fun applyModalOverlay(
        viewportRows: MutableList<String>, width: Int, viewportHeight: Int, viewportTopRow: Int,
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
        return if (cursorOff != null) Triple(viewportTopRow + topMargin + cursorOff.first + 1, leftMargin + cursorOff.second + 1, true)
        else Triple(defaultRow, defaultCol, false)
    }

    private fun findOrCreateAssistant(itemId: String): TranscriptEntry.AssistantBlock =
        findOrCreateAssistantIn(entries, itemId)

    private fun findTool(itemId: String): TranscriptEntry.ToolBlock? =
        findToolIn(entries, itemId)

    private fun findOrCreateAssistantIn(target: MutableList<TranscriptEntry>, itemId: String): TranscriptEntry.AssistantBlock =
        target.asReversed().filterIsInstance<TranscriptEntry.AssistantBlock>().firstOrNull { it.itemId == itemId }
            ?: TranscriptEntry.AssistantBlock(itemId).also { target += it }

    private fun findToolIn(target: List<TranscriptEntry>, itemId: String): TranscriptEntry.ToolBlock? =
        target.asReversed().filterIsInstance<TranscriptEntry.ToolBlock>().firstOrNull { it.itemId == itemId }

    companion object {
        val SLASH_COMMANDS = TuiSlashCommands.FULL_SCREEN
    }
}

internal fun deriveTuiSessionTitle(raw: String): String {
    val stripped = raw.trim()
        .replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+"), " ")
        .trim()
    if (stripped.isEmpty()) return ""
    val hasCjk = stripped.any { ch -> Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN }
    val maxLen = if (hasCjk) 24 else 40
    return if (stripped.length <= maxLen) stripped else stripped.take(maxLen - 1).trimEnd() + "…"
}
