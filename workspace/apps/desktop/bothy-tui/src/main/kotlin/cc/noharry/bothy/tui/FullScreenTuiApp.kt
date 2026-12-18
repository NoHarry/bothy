package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jline.terminal.Terminal as JLineTerminal

/**
 * Full-screen alternate-buffer TUI running over canonical [TuiClientSession] / `AppClient`.
 * Preserves synchronized zero-flicker painting, instant `/` popup, mouse-wheel & PgUp/PgDn scrolling,
 * floating modals, reasoning/speed/context footer, `turn/undo`, `checkpoint/list`, and `session/resyncRequired`.
 */
internal class FullScreenTuiApp(
    private val session: TuiClientSession,
    private val terminal: JLineTerminal,
    private val initialSessionId: String? = null,
    private val endpointLabel: String = "in-process",
    private val requestedPolicy: ApprovalMode? = null,
) {
    private val theme = TuiTheme(ansi = true)
    private val model = FullScreenTuiModel(theme, session.redactor, endpointLabel, session.swarmState)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val actions = Channel<UiAction>(Channel.UNLIMITED)
    private val running = AtomicBoolean(true)
    private val activeTurnIdRef = AtomicReference<String?>(null)
    private val flows = FullScreenTuiFlows(session, model, scope) { block -> actions.trySend(UiAction.RunUi(block)) }
    private val swarmFlows = FullScreenSwarmFlows(session, model, scope) { block -> actions.trySend(UiAction.RunUi(block)) }

    private var lastRows: List<String> = emptyList()
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var ctrlCNoticeTime: Long = 0L

    private sealed interface UiAction {
        data class Key(val event: TuiKeyEvent) : UiAction
        data class Trace(val event: TuiTraceEvent) : UiAction
        data class TurnFinished(val summary: TuiTurnSummary) : UiAction
        data class TurnError(val message: String) : UiAction
        data class ApprovalPrompt(val request: ApprovalRequestParams, val decision: CompletableDeferred<ApprovalDecision>) : UiAction
        data class RunUi(val block: () -> Unit) : UiAction
        data object Tick : UiAction
        data object Resize : UiAction
        data object Quit : UiAction
    }

    /** Suspend handler wired into `AppClient(onApprovalRequest = ...)` for interactive full-screen approval modals. */
    suspend fun handleApprovalRequest(request: ApprovalRequestParams): ApprovalRespondParams {
        val deferred = CompletableDeferred<ApprovalDecision>()
        actions.trySend(UiAction.ApprovalPrompt(session.redactor.clean(request), deferred))
        val decision = runCatching { deferred.await() }.getOrDefault(ApprovalDecision.DENY)
        return ApprovalRespondParams(request.sessionId, request.approvalId, decision)
    }

    suspend fun runLoop(): Int {
        initSessionState()
        val savedAttrs = terminal.enterRawMode()
        runCatching { terminal.trackMouse(JLineTerminal.MouseTracking.Normal) }
        val writer = terminal.writer()
        enterFullScreen(writer)
        terminal.handle(JLineTerminal.Signal.WINCH) { actions.trySend(UiAction.Resize) }
        terminal.handle(JLineTerminal.Signal.INT) { actions.trySend(UiAction.Key(TuiKeyEvent.CtrlC)) }
        val keyReaderThread = startKeyReader()
        val tickerJob = scope.launch {
            while (isActive && running.get()) {
                delay(85L)
                if (model.turnRunning || model.modal is FullScreenModal.Loading) actions.trySend(UiAction.Tick)
            }
        }
        try {
            repaint(forceFull = true)
            for (action in actions) if (!processAction(action)) break
        } finally {
            running.set(false)
            session.stopResyncWatcher()
            session.stopSwarmWatcher()
            tickerJob.cancel()
            scope.cancel()
            keyReaderThread.interrupt()
            runCatching { terminal.trackMouse(JLineTerminal.MouseTracking.Off) }
            leaveFullScreen(writer)
            runCatching { terminal.setAttributes(savedAttrs) }
        }
        return 0
    }

    private suspend fun initSessionState() {
        val ceiling = requestedPolicy ?: ApprovalMode.APPROVE_ALL
        val snapshot = session.initialize(interactive = true, maxApprovalMode = ceiling)
        val effectivePolicy = requestedPolicy?.let { stricterApprovalMode(it, snapshot.init.approvalMode) } ?: snapshot.init.approvalMode
        if (!initialSessionId.isNullOrBlank()) {
            val (summary, read) = session.openAndFocusSession(initialSessionId)
            model.applySnapshot(snapshot, summary.sessionId, effectivePolicy)
            model.sessionTitle = summary.title
            read.items.forEach { item ->
                if (item.kind == "user_message" || item.kind == "user_steer") item.text?.let(model::appendUserMessage)
                else emitSessionItemCompleted(item, TuiTurnListener(model::onTraceEvent))
            }
        } else {
            val created = session.createAndFocusSession(approvalMode = effectivePolicy)
            model.applySnapshot(snapshot, created.sessionId, effectivePolicy)
        }
        session.startResyncWatcher(scope) { read, reason ->
            actions.trySend(UiAction.RunUi { model.applyResyncItems(read.items, reason) })
        }
        session.startSwarmWatcher(scope) {
            actions.trySend(UiAction.RunUi { if (model.swarmPanelOpen) model.scrollToBottom() })
        }
    }

    private fun startKeyReader(): Thread = thread(start = true, isDaemon = true, name = "bothy-key-reader") {
        val reader = terminal.reader()
        while (running.get()) {
            when (val ev = runCatching { TuiKeyReader.readNext(reader, 50L) }.getOrElse { TuiKeyEvent.Eof }) {
                TuiKeyEvent.Timeout, TuiKeyEvent.Ignored -> Unit
                TuiKeyEvent.Eof -> { actions.trySend(UiAction.Quit); break }
                else -> actions.trySend(UiAction.Key(ev))
            }
        }
    }

    private fun processAction(action: UiAction): Boolean {
        when (action) {
            UiAction.Quit -> return false
            UiAction.Resize -> repaint(forceFull = true)
            UiAction.Tick -> { model.spinnerTick++; repaint() }
            is UiAction.Trace -> { model.onTraceEvent(action.event); repaint() }
            is UiAction.TurnFinished -> { activeTurnIdRef.set(null); model.finishTurnUi(action.summary); repaint() }
            is UiAction.TurnError -> {
                activeTurnIdRef.set(null); model.turnRunning = false
                model.appendNotice(action.message, NoticeKind.ERROR); repaint()
            }
            is UiAction.ApprovalPrompt -> {
                val allowRemember = !action.request.alwaysAsk && action.request.domain.isNotBlank()
                model.modal = FullScreenModal.Approval(action.request, allowRemember) { decision ->
                    model.modal = null; action.decision.complete(decision)
                }
                repaint()
            }
            is UiAction.RunUi -> { action.block(); repaint() }
            is UiAction.Key -> { if (!handleKey(action.event)) return false; repaint() }
        }
        return true
    }

    private fun handleKey(ev: TuiKeyEvent): Boolean {
        val activeModal = model.modal
        if (activeModal != null) { handleModalKey(activeModal, ev); return true }
        when (ev) {
            is TuiKeyEvent.MouseWheelUp -> { model.scrollUp(ev.lines); return true }
            is TuiKeyEvent.MouseWheelDown -> { model.scrollDown(ev.lines); return true }
            TuiKeyEvent.PageUp -> { model.scrollUp(10); return true }
            TuiKeyEvent.PageDown -> { model.scrollDown(10); return true }
            TuiKeyEvent.CtrlL -> { repaint(forceFull = true); return true }
            else -> Unit
        }
        if (model.turnRunning) {
            if (ev == TuiKeyEvent.CtrlC || ev == TuiKeyEvent.Escape) interruptActiveTurn()
            return true
        }
        if (model.isSlashPopupOpen && handleSlashPopupKey(ev)) return true
        return handleComposerKey(ev)
    }

    private fun handleSlashPopupKey(ev: TuiKeyEvent): Boolean {
        val matches = model.slashMatches()
        when (ev) {
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP -> model.slashSelectedIndex = if (model.slashSelectedIndex <= 0) matches.lastIndex else model.slashSelectedIndex - 1
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN -> model.slashSelectedIndex = (model.slashSelectedIndex + 1) % matches.size
            TuiKeyEvent.Tab -> {
                val picked = matches.getOrNull(model.slashSelectedIndex)?.first ?: return true
                model.inputText = "$picked "; model.cursorIndex = model.inputText.length; model.slashDismissed = false
            }
            TuiKeyEvent.Enter -> {
                val picked = matches.getOrNull(model.slashSelectedIndex)?.first ?: model.inputText.trim()
                model.clearInput()
                if (!dispatchInput(picked)) actions.trySend(UiAction.Quit)
            }
            TuiKeyEvent.Escape -> model.slashDismissed = true
            else -> return false
        }
        return true
    }

    private fun handleComposerKey(ev: TuiKeyEvent): Boolean {
        when (ev) {
            TuiKeyEvent.CtrlC -> {
                if (model.inputText.isNotEmpty()) { model.clearInput(); return true }
                val now = System.currentTimeMillis()
                if (now - ctrlCNoticeTime < 2000L) return false
                ctrlCNoticeTime = now
                model.appendNotice("Press Ctrl+C again (or type /exit) to quit.", NoticeKind.INFO)
            }
            TuiKeyEvent.CtrlD -> return model.inputText.isNotEmpty()
            TuiKeyEvent.Escape -> when {
                model.inputText.isNotEmpty() -> model.clearInput()
                model.swarmPanelOpen -> { model.swarmPanelOpen = false; model.scrollToBottom() }
                else -> model.scrollToBottom()
            }
            TuiKeyEvent.Enter -> {
                val text = model.inputText.trim(); model.clearInput()
                if (text.isNotEmpty()) { model.recordHistory(text); return dispatchInput(text) }
            }
            TuiKeyEvent.Backspace -> model.backspaceInput()
            TuiKeyEvent.Delete -> model.deleteForwardInput()
            TuiKeyEvent.Left -> model.moveCursorLeft()
            TuiKeyEvent.Right -> model.moveCursorRight()
            TuiKeyEvent.Home, TuiKeyEvent.CtrlA -> model.moveCursorHome()
            TuiKeyEvent.End, TuiKeyEvent.CtrlE -> if (model.inputText.isEmpty() && model.scrollOffset > 0) model.scrollToBottom() else model.moveCursorEnd()
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP -> model.historyPrev()
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN -> model.historyNext()
            TuiKeyEvent.CtrlU -> model.clearInput()
            TuiKeyEvent.CtrlW -> model.deleteWordBackward()
            is TuiKeyEvent.CharInput -> model.insertInput(ev.ch.toString())
            is TuiKeyEvent.Paste -> model.insertInput(ev.text)
            else -> Unit
        }
        return true
    }

    private fun handleModalKey(active: FullScreenModal, ev: TuiKeyEvent) = when (active) {
        is FullScreenModal.Picker -> handlePickerKey(active, ev)
        is FullScreenModal.TextPrompt -> handleTextPromptKey(active, ev)
        is FullScreenModal.Approval -> handleApprovalModalKey(active, ev)
        is FullScreenModal.Loading -> if (ev == TuiKeyEvent.Escape || ev == TuiKeyEvent.CtrlC) { model.modal = null; active.onCancel() } else Unit
    }

    private fun handlePickerKey(active: FullScreenModal.Picker, ev: TuiKeyEvent) {
        val list = active.filtered()
        when (ev) {
            TuiKeyEvent.Escape, TuiKeyEvent.CtrlC -> { model.modal = null; active.onCancel() }
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP, is TuiKeyEvent.MouseWheelUp -> if (list.isNotEmpty()) model.modal = active.copy(selectedIndex = if (active.selectedIndex <= 0) list.lastIndex else active.selectedIndex - 1)
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN, is TuiKeyEvent.MouseWheelDown -> if (list.isNotEmpty()) model.modal = active.copy(selectedIndex = (active.selectedIndex + 1) % list.size)
            TuiKeyEvent.PageUp -> if (list.isNotEmpty()) model.modal = active.copy(selectedIndex = (active.selectedIndex - 5).coerceAtLeast(0))
            TuiKeyEvent.PageDown -> if (list.isNotEmpty()) model.modal = active.copy(selectedIndex = (active.selectedIndex + 5).coerceAtMost(list.lastIndex))
            TuiKeyEvent.Enter -> {
                val sel = list.getOrNull(active.selectedIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0)))?.value
                val chosen = sel ?: if (active.allowCustomInput && active.query.isNotBlank()) active.query.trim() else null
                model.modal = null
                if (chosen != null) active.onConfirm(chosen) else active.onCancel()
            }
            TuiKeyEvent.Backspace -> if (active.query.isNotEmpty()) model.modal = active.copy(query = active.query.dropLast(1), selectedIndex = 0)
            TuiKeyEvent.CtrlU -> model.modal = active.copy(query = "", selectedIndex = 0)
            is TuiKeyEvent.CharInput -> model.modal = active.copy(query = active.query + ev.ch, selectedIndex = 0)
            is TuiKeyEvent.Paste -> model.modal = active.copy(query = active.query + ev.text.replace('\n', ' ').trim(), selectedIndex = 0)
            else -> Unit
        }
    }

    private fun handleTextPromptKey(active: FullScreenModal.TextPrompt, ev: TuiKeyEvent) {
        when (ev) {
            TuiKeyEvent.Escape, TuiKeyEvent.CtrlC -> { model.modal = null; active.onCancel() }
            TuiKeyEvent.Enter -> {
                val v = active.value.trim()
                if (v.isEmpty() && !active.allowEmpty) return
                model.modal = null; active.onConfirm(v)
            }
            TuiKeyEvent.Backspace -> if (active.cursor > 0) model.modal = active.copy(value = active.value.substring(0, active.cursor - 1) + active.value.substring(active.cursor), cursor = active.cursor - 1)
            TuiKeyEvent.Delete -> if (active.cursor < active.value.length) model.modal = active.copy(value = active.value.substring(0, active.cursor) + active.value.substring(active.cursor + 1))
            TuiKeyEvent.Left -> if (active.cursor > 0) model.modal = active.copy(cursor = active.cursor - 1)
            TuiKeyEvent.Right -> if (active.cursor < active.value.length) model.modal = active.copy(cursor = active.cursor + 1)
            TuiKeyEvent.Home, TuiKeyEvent.CtrlA -> model.modal = active.copy(cursor = 0)
            TuiKeyEvent.End, TuiKeyEvent.CtrlE -> model.modal = active.copy(cursor = active.value.length)
            TuiKeyEvent.CtrlU -> model.modal = active.copy(value = "", cursor = 0)
            is TuiKeyEvent.CharInput -> model.modal = active.copy(value = active.value.substring(0, active.cursor) + ev.ch + active.value.substring(active.cursor), cursor = active.cursor + 1)
            is TuiKeyEvent.Paste -> {
                val p = ev.text.replace("\n", "").trim()
                model.modal = active.copy(value = active.value.substring(0, active.cursor) + p + active.value.substring(active.cursor), cursor = active.cursor + p.length)
            }
            else -> Unit
        }
    }

    private fun handleApprovalModalKey(active: FullScreenModal.Approval, ev: TuiKeyEvent) {
        val options = buildList {
            add(ApprovalDecision.APPROVE_ONCE)
            if (active.allowSessionRemember) add(ApprovalDecision.APPROVE_SESSION)
            add(ApprovalDecision.DENY)
        }
        when (ev) {
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP -> model.modal = active.copy(selectedIndex = if (active.selectedIndex <= 0) options.lastIndex else active.selectedIndex - 1)
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN -> model.modal = active.copy(selectedIndex = (active.selectedIndex + 1) % options.size)
            TuiKeyEvent.Enter -> active.onDecide(options.getOrElse(active.selectedIndex) { ApprovalDecision.DENY })
            TuiKeyEvent.Escape, TuiKeyEvent.CtrlC -> active.onDecide(ApprovalDecision.DENY)
            is TuiKeyEvent.CharInput -> when (ev.ch.lowercaseChar()) {
                'y' -> active.onDecide(ApprovalDecision.APPROVE_ONCE)
                's' -> active.onDecide(if (active.allowSessionRemember) ApprovalDecision.APPROVE_SESSION else ApprovalDecision.APPROVE_ONCE)
                'n' -> active.onDecide(ApprovalDecision.DENY)
            }
            else -> Unit
        }
    }

    private fun dispatchInput(text: String): Boolean {
        if (!text.startsWith("/")) { launchUserTurn(text); return true }
        val parts = text.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()
        return when (cmd) {
            "/exit", "/quit" -> false
            "/clear" -> { model.clearTranscript(); true }
            "/help" -> { model.appendInfoCard("Help", model.buildHelpCardLines()); true }
            "/connect" -> { flows.openConnectFlow(arg); true }
            "/models", "/model" -> { flows.openModelsFlow(arg); true }
            "/reasoning", "/effort", "/thinking" -> { flows.openReasoningFlow(arg); true }
            "/endpoint", "/api", "/protocol" -> { flows.openEndpointFlow(arg); true }
            "/config" -> { flows.handleConfigCommand(arg); true }
            "/status" -> { flows.handleStatusCommand(); true }
            "/swarm" -> { swarmFlows.handleSwarmCommand(arg); true }
            "/worktrees", "/worktree" -> { swarmFlows.handleWorktreeCommand(cmd, arg); true }
            "/new" -> { flows.launchNewSession(); true }
            "/sessions" -> { flows.launchListSessions(); true }
            "/resume" -> { flows.openResumeFlow(arg); true }
            "/undo" -> { flows.launchUndoTurn(arg.takeIf { it.isNotBlank() }); true }
            "/checkpoints" -> { flows.launchListCheckpoints(); true }
            "/approval" -> { flows.openApprovalFlow(arg); true }
            "/usage" -> { model.appendInfoCard("Token Usage", model.buildUsageCardLines()); true }
            "/steer" -> { model.appendNotice("Live steering is unavailable in chat. Enter a follow-up as a normal message.", NoticeKind.INFO); true }
            else -> { model.appendNotice("Unknown command '$cmd'. Type / for commands.", NoticeKind.WARN); true }
        }
    }

    private fun launchUserTurn(prompt: String) {
        val qid = model.pendingQuestionId
        if (qid != null) {
            model.pendingQuestionId = null
            model.appendUserMessage(prompt)
            scope.launch { runCatching { session.client.answerQuestion(QuestionAnswerParams(session.focusedSessionId, qid, prompt)) } }
            return
        }
        model.appendUserMessage(prompt)
        model.startTurnUi()
        val pol = model.approvalMode
        scope.launch {
            try {
                val summary = session.runTurn(
                    prompt = prompt,
                    listener = TuiTurnListener { ev -> actions.trySend(UiAction.Trace(ev)) },
                    approvalMode = pol,
                    interactive = true,
                    onStarted = { tid -> if (tid.isNotBlank()) activeTurnIdRef.set(tid) },
                )
                actions.trySend(UiAction.TurnFinished(summary))
            } catch (e: Exception) {
                actions.trySend(UiAction.TurnError(e.message ?: e::class.simpleName ?: "Turn error"))
            }
        }
    }

    private fun interruptActiveTurn() {
        val tid = activeTurnIdRef.get() ?: return
        model.appendNotice("Interrupting turn ${tid.take(8)}…", NoticeKind.WARN)
        scope.launch { runCatching { session.interruptTurn("user_interrupt") } }
    }

    private fun repaint(forceFull: Boolean = false) {
        val w = terminal.width.takeIf { it >= 48 } ?: 84
        val h = terminal.height.takeIf { it >= 14 } ?: 24
        val frame = model.renderFrame(w, h)
        val full = forceFull || w != lastWidth || h != lastHeight || lastRows.size != frame.rows.size
        val sb = StringBuilder(4096).append("\u001B[?2026h\u001B[?25l")
        if (full) sb.append("\u001B[2J\u001B[H")
        frame.rows.forEachIndexed { idx, row ->
            if (full || lastRows[idx] != row) sb.append("\u001B[").append(idx + 1).append(";1H").append(row).append("\u001B[K")
        }
        if (frame.cursorVisible) sb.append("\u001B[").append(frame.cursorRow).append(';').append(frame.cursorCol).append("H\u001B[?25h")
        terminal.writer().apply { print(sb.append("\u001B[?2026l").toString()); flush() }
        lastRows = frame.rows; lastWidth = w; lastHeight = h
    }

    private fun enterFullScreen(writer: PrintWriter) {
        writer.print("\u001B[?1049h\u001B[?7l\u001B[?2004h\u001B[?1000h\u001B[?1006h\u001B[2J\u001B[H"); writer.flush()
    }

    private fun leaveFullScreen(writer: PrintWriter) {
        writer.print("\u001B[?1006l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?25h\u001B[?1049l"); writer.flush()
    }
}
