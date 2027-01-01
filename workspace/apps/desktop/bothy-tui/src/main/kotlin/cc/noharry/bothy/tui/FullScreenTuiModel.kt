package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.AssignmentDto
import cc.noharry.agent.appserver.protocol.AssignmentUpdatedNotification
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
    private val topDock = TuiTopDockRenderer(theme, redactor)
    var swarmPanelOpen: Boolean = false
    var swarmPanelWarning: String? = null
    var todoCollapsed: Boolean = true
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
    private val activeRunningTools = LinkedHashMap<String, String>()
    var turnStartedAtMillis: Long = 0L
    var spinnerTick: Int = 0
    private var errorAlreadyShownForTurn: Boolean = false
    var scrollOffset: Int = 0
    private var lastViewportHeight: Int = 16
    private var lastTotalContentLines: Int = 0
    var activeApproval: FullScreenModal.Approval? = null
        private set
    private var nonApprovalModal: FullScreenModal? = null
    var modal: FullScreenModal?
        get() = activeApproval ?: nonApprovalModal
        set(value) {
            if (value is FullScreenModal.Approval) activeApproval = value else nonApprovalModal = value
        }
    var lastApprovalOptionsVisible: Boolean = false
        private set
    var selection: TuiSelectionState? = null
    var transientToast: String? = null
    var lastRenderedRows: List<String> = emptyList()
        private set

    private val entries = mutableListOf<TranscriptEntry>()
    private val subagentTranscript = FullScreenSubagentTranscript(entries, redactor, subagentTracker)
    private val internalTools = mutableSetOf<String>()
    private val mainLifecycle = TurnEventLifecycle()
    private val inspectedLifecycle = TurnEventLifecycle()
    private var trackTextDeltaSpeed: Boolean = true
    private val streamSanitizer = redactor.Stream(::applySanitizedEvent)
    private var inspectedSanitizer = redactor.Stream(::applyInspectedEventToEntries)

    fun openApproval(approval: FullScreenModal.Approval) {
        activeApproval = approval
        lastApprovalOptionsVisible = false
    }

    fun updateApproval(approval: FullScreenModal.Approval) {
        activeApproval = approval
    }

    fun clearApproval() {
        activeApproval = null
        lastApprovalOptionsVisible = false
    }

    fun hasRunningTool(toolName: String): Boolean =
        activeRunningTools.values.any { it.equals(toolName, ignoreCase = true) }

    fun hasRunningSwarmWait(): Boolean =
        hasRunningTool("wait_for_updates") || hasRunningTool("await_results") || hasRunningTool("swarm_wait")

    fun runningToolCount(): Int = activeRunningTools.size

    fun isTextDeltaAccepted(event: TuiTraceEvent.TextDelta): Boolean =
        mainLifecycle.acceptsAssistantDelta(event.itemId, event.attemptId)

    fun recordArrivalDelta(charCount: Int) {
        if (charCount > 0) speedMeter.onGenerationDelta(charCount)
    }

    fun onPacedTraceEvent(event: TuiTraceEvent) {
        trackTextDeltaSpeed = false
        try { streamSanitizer.onEvent(event) } finally { trackTextDeltaSpeed = true }
    }

    internal fun transcriptCacheSizeForTests(): Int = transcriptRenderer.cacheSizeForTests()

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

    fun resetSessionState(sessionId: String, title: String? = null, preserveSwarmState: Boolean = false) {
        activeSessionId = sessionId; sessionTitle = title?.takeIf { it.isNotBlank() }; pendingQuestionId = null
        swarmPanelWarning = null
        contextUsedTokens = 0; latestRoundContextTokens = 0; lastOutputTokensPerSec = null; liveOutputTokens = 0
        queuedFollowUps.clear(); mainLifecycle.clear(); streamSanitizer.clear()
        if (!preserveSwarmState || swarmState.snapshot().sessionId != sessionId) swarmState.reset(sessionId)
        subagentTracker.clear(); todoTracker.clear(); selectMainView()
    }

    fun enqueueFollowUp(text: String) { if (text.isNotBlank()) queuedFollowUps.addLast(text) }
    fun dequeueFollowUp(): String? = queuedFollowUps.removeFirstOrNull()
    fun clearFollowUps(): Int = queuedFollowUps.size.also { queuedFollowUps.clear() }

    fun dockAgents(): List<TuiDockAgent> = topDock.collectAgents(swarmState.snapshot(), subagentTracker.all())
    fun activeTodos(): List<TuiTodoItem> = todoTracker.activeTodos(swarmState.snapshot().tasks)
    fun hitZoneAt(row: Int, col: Int): TuiClickAction? = hitZones.firstOrNull { it.contains(row, col) }?.action

    fun selectMainView() {
        inspectedAgent = null; inspectedEntryList.clear(); inspectedSeenItemIds.clear()
        inspectedLifecycle.clear(); inspectedSanitizer.clear()
        inspectedLoading = false; inspectedError = null
        swarmPanelOpen = false; scrollOffset = 0
    }

    fun beginInspectAgent(agent: TuiDockAgent) {
        val switching = inspectedAgent?.sessionId != agent.sessionId
        inspectedAgent = agent; inspectedLoading = switching || inspectedEntryList.isEmpty()
        inspectedError = null; swarmPanelOpen = false
        if (switching) {
            inspectedEntryList.clear(); inspectedSeenItemIds.clear(); inspectedLifecycle.clear()
            inspectedSanitizer = redactor.Stream(::applyInspectedEventToEntries)
            scrollOffset = 0
        }
    }

    fun applyInspectedSession(agentSessionId: String, items: List<SessionItemDto>) {
        val cur = inspectedAgent ?: return
        if (cur.sessionId != agentSessionId) return
        val refreshed = dockAgents().firstOrNull { it.sessionId == agentSessionId } ?: cur
        inspectedAgent = refreshed
        inspectedEntryList.clear(); inspectedSeenItemIds.clear(); inspectedLifecycle.clear()
        items.forEach { item ->
            inspectedSeenItemIds += item.itemId
            if (item.status.equals("COMPLETED", true)) {
                if (item.kind == "agent_message" || item.kind == "assistant_message") inspectedLifecycle.completedAssistantIds += item.itemId
                if (item.kind == "tool_call") inspectedLifecycle.completedToolIds += item.itemId
            }
        }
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
        inspectedSanitizer.onEvent(rawEvent)
        inspectedLoading = false; inspectedError = null
        if (wasAtBottom) scrollOffset = 0
    }

    private fun applyInspectedEventToEntries(event: TuiTraceEvent) {
        when (event) {
            is TuiTraceEvent.ReasoningDelta -> {
                if (!inspectedLifecycle.acceptsReasoningDelta(event.itemId, event.attemptId)) return
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                if (block.reasoningStartedAtMs == 0L) block.reasoningStartedAtMs = System.currentTimeMillis()
                block.reasoning.append(event.text); block.revision++
            }
            is TuiTraceEvent.ReasoningCompleted -> {
                if (inspectedLifecycle.isInvalidated(event.itemId, null)) return
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                if (!event.finalText.isNullOrBlank()) { block.reasoning.setLength(0); block.reasoning.append(event.finalText) }
                block.reasoningCompleted = true; block.revision++
                inspectedLifecycle.completedReasoningIds += event.itemId
            }
            is TuiTraceEvent.TextDelta -> {
                if (!inspectedLifecycle.acceptsAssistantDelta(event.itemId, event.attemptId)) return
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                block.streamed = true; block.text.append(event.text); block.revision++
                inspectedLifecycle.recordStreamed(event.attemptId, event.itemId)
            }
            is TuiTraceEvent.AssistantMessage -> {
                if (inspectedLifecycle.isInvalidated(event.itemId, null)) return
                val block = findOrCreateAssistantIn(inspectedEntryList, event.itemId)
                if (event.text.isNotBlank()) { block.text.setLength(0); block.text.append(event.text) }
                block.completed = true; block.revision++
                inspectedLifecycle.completedAssistantIds += event.itemId
            }
            is TuiTraceEvent.ToolStarted -> if (!event.internal && event.itemId !in inspectedLifecycle.completedToolIds && findToolIn(inspectedEntryList, event.itemId) == null) {
                inspectedEntryList += TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments))
            }
            is TuiTraceEvent.ToolOutputDelta -> if (event.itemId !in inspectedLifecycle.completedToolIds) {
                findToolIn(inspectedEntryList, event.itemId)?.let { it.streamedOutput.append(event.text); it.revision++ }
            }
            is TuiTraceEvent.ToolCompleted -> if (!event.internal) {
                inspectedLifecycle.completedToolIds += event.itemId
                val tool = findToolIn(inspectedEntryList, event.itemId)
                    ?: TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments)).also { inspectedEntryList += it }
                tool.status = event.status; tool.finalOutput = event.output; tool.diff = event.output?.let(chrome::extractDiffField)
                tool.durationMs = (System.currentTimeMillis() - tool.startedAtMs).coerceAtLeast(0L); tool.revision++
            }
            is TuiTraceEvent.FileChanged -> inspectedEntryList += TranscriptEntry.FileChange(event.path, event.added, event.removed)
            is TuiTraceEvent.Notice -> inspectedEntryList += TranscriptEntry.Notice("[${event.noticeKind.lowercase()}] ${event.message}", NoticeKind.INFO)
            is TuiTraceEvent.OutputInvalidated -> {
                val invalidIds = inspectedLifecycle.recordInvalidated(event.attemptId, event.itemIds)
                inspectedEntryList.removeAll { it is TranscriptEntry.AssistantBlock && it.itemId in invalidIds }
            }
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

    fun clearTranscript() { entries.clear(); transcriptRenderer.clearCache(); mainLifecycle.clear(); streamSanitizer.clear(); scrollOffset = 0 }
    fun appendUserMessage(prompt: String) {
        if (sessionTitle.isNullOrBlank()) sessionTitle = deriveTuiSessionTitle(prompt)
        entries += TranscriptEntry.UserMessage(prompt); scrollOffset = 0
    }
    fun appendNotice(text: String, kind: NoticeKind = NoticeKind.INFO) { entries += TranscriptEntry.Notice(redactor.clean(text), kind); scrollOffset = 0 }
    fun appendInfoCard(title: String, lines: List<String>) { entries += TranscriptEntry.InfoCard(title, lines.map(redactor::clean)); scrollOffset = 0 }

    fun startTurnUi() {
        turnRunning = true; spinnerLabel = "Thinking…"; draftingToolName = null; draftingToolChars = 0L; activeRunningTools.clear(); turnStartedAtMillis = System.currentTimeMillis()
        speedMeter.startTurn(turnStartedAtMillis)
        liveOutputTokens = 0; latestRoundContextTokens = 0; errorAlreadyShownForTurn = false; internalTools.clear(); mainLifecycle.clear(); streamSanitizer.clear(); scrollOffset = 0
    }

    fun onTraceEvent(event: TuiTraceEvent) = streamSanitizer.onEvent(event)

    fun finishTurnUi(summary: TuiTurnSummary) {
        streamSanitizer.finish(); turnRunning = false; draftingToolName = null; draftingToolChars = 0L; activeRunningTools.clear(); pendingQuestionId = summary.pendingQuestionId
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
        val railWidth = frameRailWidth(width)
        val railPad = frameRailPad(width, railWidth)
        val liveAgents = dockAgents()
        inspectedAgent?.let { cur -> liveAgents.firstOrNull { it.sessionId == cur.sessionId }?.let { inspectedAgent = it } }
        val approvalActive = activeApproval != null
        val dock = if (approvalActive) TuiTopDockRender(emptyList(), emptyList()) else renderBottomWorkingDock(liveAgents, width, height, railWidth, railPad)
        val composerBox = if (approvalActive) null else chrome.buildMultilineComposerBox(this, railWidth - 4, (height - 10 - dock.rows.size).coerceIn(1, TuiMultilineComposer.MAX_VISIBLE_LINES))
        val composerVisLines = composerBox?.let { (it.rows.size - 2).coerceAtLeast(1) } ?: 0
        val composerCursorCol = composerBox?.let { railPad + it.cursorColOffset - 1 } ?: (railPad + 3)
        val viewportTopRow = 2
        val viewportHeight = if (approvalActive) (height - 4).coerceAtLeast(6) else (height - 7 - dock.rows.size - composerVisLines).coerceAtLeast(1)
        lastViewportHeight = viewportHeight
        val viewportRows = buildViewportRows(width, viewportHeight, railWidth, railPad)
        if (!approvalActive) applyFloatingPopups(viewportRows, railWidth, railPad, viewportHeight)
        val dockStartRow = viewportTopRow + viewportRows.size + 1
        val shiftedDockHits = dock.hitZones.map { it.copy(row = it.row + dockStartRow) }
        val defaultCursorRow = viewportTopRow + viewportRows.size + dock.rows.size + 3 + (composerBox?.cursorVisRow ?: 0)
        val (cRow, cCol, cVis) = applyModalOverlay(viewportRows, width, viewportHeight, viewportTopRow, defaultCursorRow, composerCursorCol, !approvalActive)
        val allRows = assembleFrameRows(width, height, railWidth, railPad, dock.rows, viewportRows, composerBox?.rows, showChrome = !approvalActive)
        hitZones = if (approvalActive) emptyList() else shiftedDockHits + buildThoughtHitZones(viewportRows, viewportTopRow, width)
        lastRenderedRows = allRows
        val highlighted = TuiSelection.applyHighlight(allRows, selection, theme.ansi)
        return FullScreenFrame(highlighted, cRow.coerceIn(1, height), cCol.coerceIn(1, width), cVis)
    }

    private fun isStreamingProseActive(): Boolean {
        if (!turnRunning || activeRunningTools.isNotEmpty() || inspectedAgent != null) return false
        val active = entries.asReversed().filterIsInstance<TranscriptEntry.AssistantBlock>()
            .firstOrNull { !it.completed } ?: return false
        return active.text.length >= 60 || active.text.indexOf('\n') >= 0
    }

    private fun renderBottomWorkingDock(liveAgents: List<TuiDockAgent>, width: Int, height: Int, railWidth: Int, railPad: Int): TuiTopDockRender {
        val todos = activeTodos()
        val hasLiveAgent = liveAgents.any { it.running || it.failed || it.missingResult }
        // Hide idle parked-only dock after turn finishes so normal chat returns to a clean canvas; Ctrl+B still opens Board anytime.
        if (!turnRunning && inspectedAgent == null && !hasLiveAgent && todoCollapsed) {
            return TuiTopDockRender(emptyList(), emptyList())
        }
        val snap = swarmState.snapshot()
        val inspectedPosts = inspectedAgent?.takeIf { it.isSwarm }?.let { ag ->
            snap.messages.count { it.fromMemberId == ag.id || "@${it.fromName}".equals(ag.label, ignoreCase = true) }
        } ?: 0
        return topDock.render(
            liveAgents, todos, inspectedAgent, swarmPanelOpen, todoCollapsed,
            width, height, railWidth, railPad, startRow = 0,
            latestBoardMessage = snap.messages.lastOrNull(),
            maxRows = (height - 11).coerceIn(0, 6),
            streamingCompact = isStreamingProseActive(),
            inspectedBoardPostCount = inspectedPosts,
        )
    }

    private fun assembleFrameRows(
        width: Int,
        height: Int,
        railWidth: Int,
        railPad: Int,
        dockRows: List<String>,
        viewportRows: List<String>,
        composerRows: List<String>?,
        showChrome: Boolean = true,
    ): List<String> {
        val padStr = " ".repeat(railPad)
        val activity = if (showChrome) chrome.buildActivityRow(this@FullScreenTuiModel, railWidth) else ""
        return buildList(height) {
            add(chrome.padToWidth("$padStr${chrome.buildHeaderRow(this@FullScreenTuiModel, railWidth)}", width))
            add(chrome.padToWidth("$padStr${theme.border("─".repeat(railWidth))}", width))
            viewportRows.forEach { add(chrome.padToWidth(it, width)) }
            dockRows.forEach { add(chrome.padToWidth(it, width)) }
            if (showChrome) {
                add(chrome.padToWidth(if (activity.isEmpty()) "" else "$padStr$activity", width))
                composerRows?.forEach { add(chrome.padToWidth("$padStr$it", width)) }
            }
            add(chrome.padToWidth("$padStr${chrome.buildTelemetryFooterRow(this@FullScreenTuiModel, railWidth)}", width))
            add(chrome.padToWidth("$padStr${chrome.buildSessionFooterRow(this@FullScreenTuiModel, railWidth)}", width))
        }
    }

    private fun applyFloatingPopups(viewportRows: MutableList<String>, composerWidth: Int, composerLeftPad: Int, viewportHeight: Int) {
        if (isSlashPopupOpen) applySlashPopup(viewportRows, composerWidth, composerLeftPad, viewportHeight)
        else if (isFilePopupOpen) applyFilePopup(viewportRows, composerWidth, composerLeftPad, viewportHeight)
    }

    private fun buildThoughtHitZones(viewportRows: List<String>, viewportTopRow: Int, width: Int): List<TuiHitZone> =
        viewportRows.mapIndexedNotNull { idx, row ->
            val plain = TuiTheme.stripAnsi(row).trimStart()
            if (plain.startsWith("▸ Thought (") || plain.startsWith("▸ Ran ")) TuiHitZone(viewportTopRow + idx + 1, 1, width, TuiClickAction.ToggleDetails) else null
        }

    private fun frameRailWidth(width: Int): Int =
        (width - 4).coerceAtMost(140).coerceAtLeast(44)

    private fun frameRailPad(width: Int, railWidth: Int): Int =
        ((width - railWidth) / 2).coerceAtLeast(2)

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
            is TuiTraceEvent.ToolOutputDelta -> if (event.itemId !in internalTools && event.itemId !in mainLifecycle.completedToolIds) {
                findTool(event.itemId)?.let { it.streamedOutput.append(event.text); it.revision++ }
            }
            is TuiTraceEvent.ToolCompleted -> applyToolCompleted(event)
            is TuiTraceEvent.SubagentEvent -> subagentTranscript.applySubagentEvent(event)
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
        if (!mainLifecycle.acceptsReasoningDelta(event.itemId, event.attemptId)) return
        draftingToolName = null; draftingToolChars = 0L
        spinnerLabel = "Thinking…"
        speedMeter.onGenerationDelta(event.text.length)
        val block = findOrCreateAssistant(event.itemId)
        if (block.reasoningStartedAtMs == 0L) block.reasoningStartedAtMs = System.currentTimeMillis()
        block.reasoning.append(event.text); block.revision++
        mainLifecycle.recordStreamed(event.attemptId, event.itemId)
    }

    private fun applyReasoningCompleted(event: TuiTraceEvent.ReasoningCompleted) {
        if (mainLifecycle.isInvalidated(event.itemId, null)) return
        val block = findOrCreateAssistant(event.itemId)
        if (!event.finalText.isNullOrBlank()) { block.reasoning.setLength(0); block.reasoning.append(event.finalText) }
        if (block.reasoningStartedAtMs > 0L && block.reasoningDurationMs == 0L) {
            block.reasoningDurationMs = (System.currentTimeMillis() - block.reasoningStartedAtMs).coerceAtLeast(0L)
        }
        block.reasoningCompleted = true; block.revision++
        mainLifecycle.completedReasoningIds += event.itemId
    }

    private fun applyTextDelta(event: TuiTraceEvent.TextDelta) {
        if (!mainLifecycle.acceptsAssistantDelta(event.itemId, event.attemptId)) return
        draftingToolName = null; draftingToolChars = 0L
        spinnerLabel = "Responding…"
        closeOpenReasoning()
        if (trackTextDeltaSpeed) speedMeter.onGenerationDelta(event.text.length)
        val block = findOrCreateAssistant(event.itemId)
        block.streamed = true; block.text.append(event.text); block.revision++
        mainLifecycle.recordStreamed(event.attemptId, event.itemId)
    }

    private fun applyToolCallDrafting(event: TuiTraceEvent.ToolCallDrafting) {
        if (mainLifecycle.isInvalidated(event.itemId, event.attemptId)) return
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
        val base = tool.substringBefore('#').lowercase()
        val callSuffix = tool.substringAfter('#', "").takeIf { it.isNotBlank() }?.let { " #$it" }.orEmpty()
        val action = when (base) {
            "write_file", "create_file" -> "Writing $base$callSuffix"
            "edit_file", "apply_patch", "patch_file" -> "Editing $base$callSuffix"
            "update_todo" -> "Drafting tasks$callSuffix"
            "post_message" -> "Drafting board post$callSuffix"
            else -> "Drafting $base$callSuffix"
        }
        val size = when {
            chars >= 1024L -> String.format(java.util.Locale.US, " · %.1f KB", chars / 1024.0)
            chars > 0L -> " · ${chars} B"
            else -> ""
        }
        return "$action…$size"
    }

    private fun applyAssistantMessage(event: TuiTraceEvent.AssistantMessage) {
        if (mainLifecycle.isInvalidated(event.itemId, null)) return
        closeOpenReasoning()
        val block = findOrCreateAssistant(event.itemId)
        if (event.text.isNotBlank()) { block.text.setLength(0); block.text.append(event.text) }
        block.completed = true; block.revision++
        mainLifecycle.completedAssistantIds += event.itemId
    }

    private fun applyToolStarted(event: TuiTraceEvent.ToolStarted) {
        if (event.internal) { internalTools += event.itemId; return }
        if (event.itemId in mainLifecycle.completedToolIds) return
        draftingToolName = null; draftingToolChars = 0L
        activeRunningTools[event.itemId] = event.tool.substringAfterLast("__")
        closeOpenReasoning()
        speedMeter.onToolStarted()
        spinnerLabel = formatToolSpinnerLabel(event.tool)
        if (findTool(event.itemId) == null) {
            entries += TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments))
        }
    }

    private fun applyToolCompleted(event: TuiTraceEvent.ToolCompleted) {
        if (internalTools.remove(event.itemId) || event.internal) return
        mainLifecycle.completedToolIds += event.itemId
        activeRunningTools.remove(event.itemId)
        if (activeRunningTools.isEmpty()) {
            speedMeter.onToolCompleted()
            spinnerLabel = "Thinking…"
        } else {
            spinnerLabel = formatToolSpinnerLabel(activeRunningTools.values.last())
        }
        todoTracker.updateFromToolCompletion(event.tool, event.status, event.output, event.arguments)
        val tool = findTool(event.itemId) ?: TranscriptEntry.ToolBlock(event.itemId, event.tool, chrome.compactToolArgs(event.tool, event.arguments)).also { entries += it }
        tool.status = event.status; tool.finalOutput = event.output; tool.diff = event.output?.let(chrome::extractDiffField)
        tool.durationMs = (System.currentTimeMillis() - tool.startedAtMs).coerceAtLeast(0L); tool.revision++
    }

    private fun formatToolSpinnerLabel(rawTool: String): String = when (rawTool.substringAfterLast("__").lowercase()) {
        "swarm_wait", "wait_for_updates" -> "Waiting for swarm…"
        "await_results" -> "Waiting for swarm results…"
        "report_and_park" -> "Reporting to swarm…"
        "swarm_add", "spawn_subagent" -> "Spawning agent…"
        "await_subagent" -> "Waiting for subagent…"
        "update_todo" -> "Updating tasks…"
        "read_board" -> "Reading board…"
        "post_message" -> "Posting to board…"
        else -> "Running ${rawTool.substringAfterLast("__")}…"
    }

    fun onAssignmentUpdated(notice: AssignmentUpdatedNotification) = subagentTranscript.onAssignmentUpdated(notice)

    fun syncOneShotAssignments(assignments: List<AssignmentDto>) = subagentTranscript.syncOneShotAssignments(assignments)

    private fun closeOpenReasoning() {
        val now = System.currentTimeMillis()
        for (entry in entries) {
            if (entry is TranscriptEntry.AssistantBlock && entry.reasoning.isNotEmpty() && !entry.reasoningCompleted) {
                entry.reasoningCompleted = true
                if (entry.reasoningStartedAtMs > 0L && entry.reasoningDurationMs == 0L) {
                    entry.reasoningDurationMs = (now - entry.reasoningStartedAtMs).coerceAtLeast(0L)
                }
                entry.revision++
            }
        }
    }

    private fun applyInvalidated(event: TuiTraceEvent.OutputInvalidated) {
        val invalidIds = mainLifecycle.recordInvalidated(event.attemptId, event.itemIds)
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
            val warn = swarmPanelWarning?.trim()?.takeIf { it.isNotEmpty() }
            if (warn != null && viewportHeight >= 2) {
                val clipped = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(warn)), (contentWidth - 4).coerceAtLeast(16))
                val indent = " ".repeat(leftMargin)
                rows[0] = chrome.padToWidth("$indent  ${theme.warn("! $clipped")}", width)
                val panelLines = swarmPanel.renderLines(swarmState.snapshot(), contentWidth, subagentTracker.all(), warningBanner = null)
                val bodyRows = MutableList(viewportHeight - 1) { "" }
                renderScrollableContent(bodyRows, panelLines, width, leftMargin, viewportHeight - 1)
                for (i in bodyRows.indices) rows[i + 1] = bodyRows[i]
                return rows
            }
            val panelLines = swarmPanel.renderLines(swarmState.snapshot(), contentWidth, subagentTracker.all(), warn)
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

    private fun buildInspectedViewportLines(agent: TuiDockAgent, contentWidth: Int): List<String> = when {
        inspectedEntryList.isNotEmpty() -> transcriptRenderer.renderEntries(inspectedEntryList, contentWidth, showDetails)
        inspectedError != null -> listOf(theme.err("✗ Could not load ${agent.label}: $inspectedError"))
        inspectedLoading -> listOf(theme.dim("Loading ${agent.label} transcript…"))
        else -> listOf(theme.dim("${agent.label} (${agent.stateLabel}) has no recorded messages yet."))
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
        val activeModal = modal ?: run { lastApprovalOptionsVisible = false; return Triple(defaultRow, defaultCol, defaultVis) }
        val modalWidth = (width - 6).coerceIn(50, 84)
        val maxModalHeight = if (activeModal is FullScreenModal.Approval) viewportHeight else (viewportHeight - 1).coerceAtLeast(5)
        val (modalLines, cursorOff) = modalRenderer.render(activeModal, modalWidth, maxModalHeight, spinnerTick)
        val leftMargin = ((width - modalWidth) / 2).coerceAtLeast(1)
        val topMargin = ((viewportHeight - modalLines.size) / 2).coerceAtLeast(0)
        modalLines.forEachIndexed { idx, line ->
            val row = topMargin + idx
            if (row in 0 until viewportHeight) viewportRows[row] = " ".repeat(leftMargin) + line
        }
        lastApprovalOptionsVisible = activeModal is FullScreenModal.Approval && modalLines.size <= viewportHeight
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
