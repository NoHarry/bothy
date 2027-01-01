package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.agent.appserver.protocol.TurnStatus
import java.io.OutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    private val scopeErrorHandler = CoroutineExceptionHandler { _, err ->
        appendTuiLog("Uncaught TUI coroutine error: ${err::class.simpleName}: ${err.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeErrorHandler)
    private val actions = Channel<UiAction>(Channel.UNLIMITED)
    private val running = AtomicBoolean(true)
    private val activeTurnIdRef = AtomicReference<String?>(null)
    private val flows = FullScreenTuiFlows(session, model, scope) { block -> actions.trySend(UiAction.RunUi(block)) }
    private val extraFlows = FullScreenExtraFlows(session, model, scope) { block -> actions.trySend(UiAction.RunUi(block)) }
    private val childInspector = TuiChildInspector(session, model, scope) { block -> actions.trySend(UiAction.RunUi(block)) }
    private val swarmFlows = FullScreenSwarmFlows(session, model, scope, { block -> actions.trySend(UiAction.RunUi(block)) }) { task ->
        launchSwarmTask(task)
    }

    private val streamPacer = TuiStreamPacer()
    private val tickerNeeded = AtomicBoolean(false)
    private val tickPending = AtomicBoolean(false)
    private val pendingApprovals = ArrayDeque<UiAction.ApprovalPrompt>()
    private var activeApprovalPaintedAtNanos: Long = 0L
    private var lastRows: List<String> = emptyList()
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0
    private var ctrlCNoticeTime: Long = 0L
    private var copyFeedbackJob: Job? = null
    private var frameTickCount: Int = 0
    private var lastPaintNanos: Long = 0L
    private var dirtyFrame: Boolean = false

    private sealed interface UiAction {
        data class Key(val event: TuiKeyEvent, val atNanos: Long = System.nanoTime()) : UiAction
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
        val stderrGuard = redirectStderrForFullScreen()
        runCatching { terminal.trackMouse(JLineTerminal.MouseTracking.Button) }
        val writer = terminal.writer()
        enterFullScreen(writer)
        terminal.handle(JLineTerminal.Signal.WINCH) { actions.trySend(UiAction.Resize) }
        terminal.handle(JLineTerminal.Signal.INT) { actions.trySend(UiAction.Key(TuiKeyEvent.CtrlC)) }
        val keyReaderThread = startKeyReader()
        val tickerJob = scope.launch {
            while (isActive && running.get()) {
                val active = tickerNeeded.get()
                delay(if (active) 20L else 120L)
                if (tickerNeeded.get() && tickPending.compareAndSet(false, true)) {
                    actions.trySend(UiAction.Tick)
                }
            }
        }
        try {
            repaint(forceFull = true)
            for (action in actions) {
                if (!processActionBatch(action)) break
            }
        } finally {
            running.set(false)
            session.stopResyncWatcher()
            session.stopSwarmWatcher()
            tickerJob.cancel()
            runCatching { childInspector.close() }
            scope.cancel()
            keyReaderThread.interrupt()
            runCatching { terminal.trackMouse(JLineTerminal.MouseTracking.Off) }
            leaveFullScreen(writer)
            runCatching { stderrGuard.close() }
            runCatching { terminal.setAttributes(savedAttrs) }
        }
        return 0
    }

    private suspend fun initSessionState() {
        val snapshot = session.initialize(interactive = true, maxApprovalMode = ApprovalMode.APPROVE_ALL)
        val effectivePolicy = requestedPolicy ?: snapshot.config.approvalMode
        if (!initialSessionId.isNullOrBlank()) {
            val (summary, read) = session.openAndFocusSession(initialSessionId)
            model.applySnapshot(snapshot, summary.sessionId, effectivePolicy)
            model.sessionTitle = summary.title
            read.items.forEach { item ->
                if (item.kind == "user_message" || item.kind == "user_steer") item.text?.let(model::appendUserMessage)
                else emitSessionItemCompleted(item, TuiTurnListener(model::onTraceEvent))
            }
            model.syncOneShotAssignments(session.swarmState.snapshot().assignments)
        } else {
            val created = session.createAndFocusSession(approvalMode = null)
            model.applySnapshot(snapshot, created.sessionId, effectivePolicy)
        }
        session.startResyncWatcher(scope) { read, reason ->
            actions.trySend(UiAction.RunUi { model.applyResyncItems(read.items, reason) })
        }
        session.startSwarmWatcher(
            scope = scope,
            onError = { err -> appendTuiLog("Swarm watcher error: ${err::class.simpleName}: ${err.message}") },
            onAssignmentUpdated = { notice ->
                actions.trySend(UiAction.RunUi { model.onAssignmentUpdated(notice) })
            },
            onAssignmentsSynced = { assignments ->
                actions.trySend(UiAction.RunUi { model.syncOneShotAssignments(assignments) })
            },
            onUpdated = {
                actions.trySend(
                    UiAction.RunUi {
                        if (model.swarmPanelOpen && model.scrollOffset == 0) model.scrollToBottom()
                    },
                )
            },
        )
        scope.launch { model.filePicker.refresh(model.workspaceDir) }
        scope.launch {
            runCatching { session.listDesktopSkills(refresh = false).skills }
                .onSuccess { skills -> actions.trySend(UiAction.RunUi { model.updateDiscoveredSkills(skills) }) }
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

    private fun processActionBatch(first: UiAction): Boolean {
        var immediate = false
        var forceFull = false
        var sawTick = false
        val keepRunning = runBoundedBatch(first, MAX_BATCH_EVENTS, { actions.tryReceive().getOrNull() }) { action ->
            if (action is UiAction.Quit) return@runBoundedBatch BatchStep.EXIT
            if (action is UiAction.Resize) { forceFull = true; immediate = true }
            if (action is UiAction.Tick) { tickPending.set(false); sawTick = true }
            val openedApproval = action is UiAction.ApprovalPrompt && model.activeApproval == null
            if (!applyAction(action)) return@runBoundedBatch BatchStep.EXIT
            if (action !is UiAction.Trace && action !is UiAction.Tick) immediate = true
            if (openedApproval) BatchStep.STOP_BATCH else BatchStep.CONTINUE
        }
        if (!keepRunning) return false
        val now = System.nanoTime()
        if (streamPacer.hasPending() && (sawTick || now - lastPaintNanos >= STREAM_FRAME_INTERVAL_NANOS)) {
            if (streamPacer.drainFrame(now, model::onPacedTraceEvent)) dirtyFrame = true
        }
        if (forceFull || immediate || (dirtyFrame && now - lastPaintNanos >= STREAM_FRAME_INTERVAL_NANOS)) {
            repaint(forceFull = forceFull)
        }
        syncTickerNeeded()
        return true
    }

    private fun syncTickerNeeded() {
        tickerNeeded.set(model.turnRunning || model.modal is FullScreenModal.Loading || streamPacer.hasPending() || dirtyFrame)
    }

    private fun applyAction(action: UiAction): Boolean {
        when (action) {
            UiAction.Quit -> return false
            UiAction.Resize -> dirtyFrame = true
            UiAction.Tick -> applyTickAction()
            is UiAction.Trace -> applyTraceAction(action.event)
            is UiAction.TurnFinished -> return applyTurnFinishedAction(action.summary)
            is UiAction.TurnError -> {
                streamPacer.flushAll(model::onPacedTraceEvent)
                activeTurnIdRef.set(null); model.turnRunning = false
                model.appendNotice(action.message, NoticeKind.ERROR); dirtyFrame = true
            }
            is UiAction.ApprovalPrompt -> enqueueOrOpenApproval(action)
            is UiAction.RunUi -> { action.block(); dirtyFrame = true }
            is UiAction.Key -> return applyKeyAction(action)
        }
        return true
    }

    private fun enqueueOrOpenApproval(prompt: UiAction.ApprovalPrompt) {
        if (model.activeApproval != null) {
            pendingApprovals.addLast(prompt)
            return
        }
        openApprovalModal(prompt)
    }

    private fun openApprovalModal(prompt: UiAction.ApprovalPrompt) {
        streamPacer.flushAll(model::onPacedTraceEvent)
        val allowRemember = !prompt.request.alwaysAsk && prompt.request.domain.isNotBlank()
        val denyIndex = if (allowRemember) 2 else 1
        activeApprovalPaintedAtNanos = 0L
        model.openApproval(
            FullScreenModal.Approval(prompt.request, allowRemember, selectedIndex = denyIndex) { decision ->
                model.clearApproval()
                activeApprovalPaintedAtNanos = 0L
                prompt.decision.complete(decision)
                pendingApprovals.removeFirstOrNull()?.let(::openApprovalModal)
            },
        )
        dirtyFrame = true
    }

    private fun applyKeyAction(action: UiAction.Key): Boolean {
        if (model.activeApproval != null) {
            val paintedAt = activeApprovalPaintedAtNanos
            val stalePrePaint = paintedAt == 0L || action.atNanos < paintedAt || !model.lastApprovalOptionsVisible
            if (stalePrePaint && action.event != TuiKeyEvent.Escape && action.event != TuiKeyEvent.CtrlC) {
                return true // ignore stale keys queued before approval modal was visibly painted on screen
            }
        }
        if (!handleKey(action.event)) return false
        dirtyFrame = true
        return true
    }

    private fun applyTickAction() {
        frameTickCount++
        val spinDue = (frameTickCount % 5 == 0) && (model.turnRunning || model.modal is FullScreenModal.Loading)
        if (spinDue) {
            model.spinnerTick++
            dirtyFrame = true
        }
    }

    private fun applyTraceAction(event: TuiTraceEvent) {
        when (event) {
            is TuiTraceEvent.TextDelta -> {
                if (!model.isTextDeltaAccepted(event)) return
                model.recordArrivalDelta(event.text.length)
                streamPacer.enqueue(event)
                if (!model.turnRunning) {
                    if (streamPacer.flushAll(model::onPacedTraceEvent)) dirtyFrame = true
                }
            }
            is TuiTraceEvent.OutputInvalidated -> {
                streamPacer.invalidate(event.attemptId, event.itemIds)
                model.onTraceEvent(event)
                dirtyFrame = true
            }
            is TuiTraceEvent.UsageSnapshot -> {
                model.onTraceEvent(event)
                dirtyFrame = true
            }
            else -> {
                streamPacer.flushAll(model::onPacedTraceEvent)
                model.onTraceEvent(event)
                dirtyFrame = true
            }
        }
    }

    private fun applyTurnFinishedAction(summary: TuiTurnSummary): Boolean {
        streamPacer.flushAll(model::onPacedTraceEvent)
        activeTurnIdRef.set(null); model.finishTurnUi(summary)
        dirtyFrame = true
        if (summary.status == TurnStatus.INTERRUPTED) {
            val dropped = model.clearFollowUps()
            if (dropped > 0) model.appendNotice("Cleared $dropped queued follow-up(s) after interrupt.", NoticeKind.INFO)
        } else if (!drainQueuedFollowUps()) {
            return false
        }
        return true
    }

    private fun handleKey(ev: TuiKeyEvent): Boolean {
        if (handleMouseSelection(ev)) return true
        if (model.selection != null) model.clearSelection()
        val activeModal = model.modal
        if (activeModal != null) { handleModalKey(activeModal, ev); return true }
        when (ev) {
            is TuiKeyEvent.MouseWheelUp -> { model.scrollUp(ev.lines); return true }
            is TuiKeyEvent.MouseWheelDown -> { model.scrollDown(ev.lines); return true }
            TuiKeyEvent.PageUp -> { model.scrollUp(10); return true }
            TuiKeyEvent.PageDown -> { model.scrollDown(10); return true }
            TuiKeyEvent.CtrlL -> { repaint(forceFull = true); return true }
            TuiKeyEvent.CtrlO -> { model.toggleDetails(); return true }
            TuiKeyEvent.CtrlB -> { swarmFlows.handleSwarmCommand(""); return true }
            TuiKeyEvent.CtrlT -> { model.todoCollapsed = !model.todoCollapsed; return true }
            else -> Unit
        }
        if (model.isSlashPopupOpen && handleSlashPopupKey(ev)) return true
        if (model.isFilePopupOpen && handleFilePopupKey(ev)) return true
        return handleComposerKey(ev)
    }

    private fun handleFilePopupKey(ev: TuiKeyEvent): Boolean {
        if (ev == TuiKeyEvent.Escape) { model.dismissFilePopup(); return true }
        val matches = model.fileMatches()
        if (matches.isEmpty()) return false
        when (ev) {
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP -> model.fileSelectedIndex = if (model.fileSelectedIndex <= 0) matches.lastIndex else model.fileSelectedIndex - 1
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN -> model.fileSelectedIndex = (model.fileSelectedIndex + 1) % matches.size
            TuiKeyEvent.Tab, TuiKeyEvent.Enter -> model.acceptFileSelection()
            else -> return false
        }
        return true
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
                if (TuiSlashCommands.insertsDraftOnSelect(picked, model.discoveredSkills)) {
                    model.inputText = "$picked "; model.cursorIndex = model.inputText.length; model.slashDismissed = false
                } else {
                    model.clearInput()
                    if (!dispatchInput(picked)) actions.trySend(UiAction.Quit)
                }
            }
            TuiKeyEvent.Escape -> model.slashDismissed = true
            else -> return false
        }
        return true
    }

    private fun handleComposerKey(ev: TuiKeyEvent): Boolean {
        when (ev) {
            TuiKeyEvent.CtrlC -> {
                if (model.turnRunning) { interruptActiveTurn(); return true }
                if (model.inputText.isNotEmpty()) { model.clearInput(); return true }
                val now = System.currentTimeMillis()
                if (now - ctrlCNoticeTime < 2000L) return false
                ctrlCNoticeTime = now
                model.appendNotice("Press Ctrl+C again (or type /exit) to quit.", NoticeKind.INFO)
            }
            TuiKeyEvent.CtrlD -> return model.inputText.isNotEmpty() || model.turnRunning
            TuiKeyEvent.Tab -> if (model.inputText.isEmpty()) cycleAgentView()
            TuiKeyEvent.Escape -> when {
                model.inputText.isNotEmpty() -> model.clearInput()
                model.inspectedAgent != null -> { stopAgentInspection(); model.selectMainView() }
                model.swarmPanelOpen -> { model.swarmPanelOpen = false; model.scrollToBottom() }
                model.turnRunning -> interruptActiveTurn()
                else -> model.scrollToBottom()
            }
            TuiKeyEvent.Enter -> return submitComposerInput()
            TuiKeyEvent.NewLine -> model.insertInput("\n")
            TuiKeyEvent.Backspace -> model.backspaceInput()
            TuiKeyEvent.Delete -> model.deleteForwardInput()
            TuiKeyEvent.Left -> model.moveCursorLeft()
            TuiKeyEvent.Right -> model.moveCursorRight()
            TuiKeyEvent.Home, TuiKeyEvent.CtrlA -> model.moveCursorHome()
            TuiKeyEvent.End, TuiKeyEvent.CtrlE -> if (model.inputText.isEmpty() && model.scrollOffset > 0) model.scrollToBottom() else model.moveCursorEnd()
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP -> model.moveCursorUpOrHistory()
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN -> model.moveCursorDownOrHistory()
            TuiKeyEvent.CtrlU -> model.clearInput()
            TuiKeyEvent.CtrlW -> model.deleteWordBackward()
            is TuiKeyEvent.CharInput -> model.insertInput(ev.ch.toString())
            is TuiKeyEvent.Paste -> model.insertInput(ev.text)
            else -> Unit
        }
        return true
    }

    private fun submitComposerInput(): Boolean {
        val raw = model.inputText; model.clearInput()
        if (raw.isBlank()) return true
        val text = if ('\n' in raw) raw.trim('\r', '\n') else raw.trim()
        if (model.turnRunning) return dispatchWhileTurnRunning(text)
        model.recordHistory(text)
        return dispatchInput(text)
    }

    private fun dispatchWhileTurnRunning(text: String): Boolean {
        TuiSwarmCommandParser.parseDirectWorkerPost(text, session.swarmState.snapshot().members)?.let { post ->
            swarmFlows.postSwarmMessage(post.body, post.directedTo)
            return true
        }
        val parts = text.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()
        return when {
            cmd == "/steer" -> { extraFlows.handleSteerCommand(arg, activeTurnIdRef.get()); true }
            cmd == "/agents" || cmd == "/agent" -> { swarmFlows.handleSwarmCommand(""); true }
            cmd == "/swarm" -> {
                when (TuiSwarmCommandParser.parseSwarm(arg)) {
                    is ParsedSwarmCommand.LaunchTask -> model.enqueueFollowUp(text)
                    else -> swarmFlows.handleSwarmCommand(arg)
                }
                true
            }
            cmd == "/tasks" || cmd == "/task" -> { extraFlows.handleTasksCommand(arg); true }
            cmd == "/plan" -> { extraFlows.handlePlanCommand(arg); true }
            cmd == "/status" -> { flows.handleStatusCommand(); true }
            cmd == "/skills" -> { extraFlows.handleSkillsCommand(); true }
            cmd == "/reload-skills" -> { extraFlows.handleReloadSkillsCommand(); true }
            cmd == "/usage" -> { model.appendInfoCard("Token Usage", model.buildUsageCardLines()); true }
            cmd == "/help" -> { model.appendInfoCard("Help", model.buildHelpCardLines()); true }
            cmd == "/clear" -> { streamPacer.clear(); model.clearTranscript(); true }
            cmd == "/exit" || cmd == "/quit" -> false
            else -> { model.enqueueFollowUp(text); true }
        }
    }

    private fun drainQueuedFollowUps(): Boolean {
        while (!model.turnRunning) {
            val next = model.dequeueFollowUp() ?: break
            model.recordHistory(next)
            if (!dispatchInput(next)) return false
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
        val canApprove = model.lastApprovalOptionsVisible
        when (ev) {
            TuiKeyEvent.Up, TuiKeyEvent.CtrlP -> model.updateApproval(active.copy(selectedIndex = if (active.selectedIndex <= 0) options.lastIndex else active.selectedIndex - 1))
            TuiKeyEvent.Down, TuiKeyEvent.CtrlN -> model.updateApproval(active.copy(selectedIndex = (active.selectedIndex + 1) % options.size))
            TuiKeyEvent.Enter -> {
                val chosen = options.getOrElse(active.selectedIndex) { ApprovalDecision.DENY }
                if (chosen == ApprovalDecision.DENY || canApprove) active.onDecide(chosen)
            }
            TuiKeyEvent.Escape, TuiKeyEvent.CtrlC -> active.onDecide(ApprovalDecision.DENY)
            is TuiKeyEvent.CharInput -> when (ev.ch.lowercaseChar()) {
                'y' -> if (canApprove) active.onDecide(ApprovalDecision.APPROVE_ONCE)
                's' -> if (canApprove) active.onDecide(if (active.allowSessionRemember) ApprovalDecision.APPROVE_SESSION else ApprovalDecision.APPROVE_ONCE)
                'n' -> active.onDecide(ApprovalDecision.DENY)
            }
            else -> Unit
        }
    }

    private fun dispatchInput(text: String): Boolean {
        if (!text.startsWith("/")) {
            TuiSwarmCommandParser.parseDirectWorkerPost(text, session.swarmState.snapshot().members)?.let { post ->
                swarmFlows.postSwarmMessage(post.body, post.directedTo)
                return true
            }
            launchUserTurn(text)
            return true
        }
        val parts = text.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()
        return when (cmd) {
            "/exit", "/quit" -> false
            "/clear" -> { streamPacer.clear(); model.clearTranscript(); true }
            "/help" -> { model.appendInfoCard("Help", model.buildHelpCardLines()); true }
            "/connect" -> { flows.openConnectFlow(arg); true }
            "/models", "/model" -> { flows.openModelsFlow(arg); true }
            "/reasoning", "/effort", "/thinking" -> { flows.openReasoningFlow(arg); true }
            "/endpoint", "/api", "/protocol" -> { flows.openEndpointFlow(arg); true }
            "/config" -> { flows.handleConfigCommand(arg); true }
            "/status" -> { flows.handleStatusCommand(); true }
            "/skills" -> { extraFlows.handleSkillsCommand(); true }
            "/reload-skills" -> { extraFlows.handleReloadSkillsCommand(); true }
            "/agents", "/agent" -> { model.toggleSwarmPanel(); true }
            "/swarm" -> { swarmFlows.handleSwarmCommand(arg); true }
            "/worktrees", "/worktree" -> { swarmFlows.handleWorktreeCommand(cmd, arg); true }
            "/new" -> { flows.launchNewSession(); true }
            "/fork" -> { extraFlows.launchForkSession(arg); true }
            "/plan" -> { extraFlows.handlePlanCommand(arg); true }
            "/tasks", "/task" -> { extraFlows.handleTasksCommand(arg); true }
            "/compact" -> { extraFlows.handleCompactCommand(arg); true }
            "/sessions" -> { flows.launchListSessions(); true }
            "/resume" -> { flows.openResumeFlow(arg); true }
            "/undo" -> { flows.launchUndoTurn(arg.takeIf { it.isNotBlank() }); true }
            "/checkpoints" -> { flows.launchListCheckpoints(); true }
            "/approval" -> { flows.openApprovalFlow(arg); true }
            "/usage" -> { model.appendInfoCard("Token Usage", model.buildUsageCardLines()); true }
            "/steer" -> { extraFlows.handleSteerCommand(arg, activeTurnIdRef.get()); true }
            else -> dispatchDynamicSkillOrUnknown(cmd, arg, text)
        }
    }

    private fun dispatchDynamicSkillOrUnknown(cmd: String, arg: String, rawText: String): Boolean {
        val skill = TuiSlashCommands.resolveSkillCommand(cmd, model.discoveredSkills)
        if (skill != null) {
            launchUserTurn(TuiSlashCommands.buildSkillInvocationPrompt(skill.name, arg), displayPrompt = rawText)
            return true
        }
        model.appendNotice("Unknown command '$cmd'. Type / for commands.", NoticeKind.WARN)
        return true
    }

    private fun launchSwarmTask(task: String) {
        val displayPrompt = "/swarm $task"
        model.appendUserMessage(displayPrompt)
        model.startTurnUi()
        val pol = model.approvalMode
        val effort = model.reasoningEffort
        scope.launch {
            try {
                val summary = session.runSwarmLaunch(
                    task = task,
                    listener = TuiTurnListener { ev -> actions.trySend(UiAction.Trace(ev)) },
                    approvalMode = pol,
                    interactive = true,
                    reasoningEffort = effort,
                    titleHint = displayPrompt,
                    onStarted = { tid -> if (tid.isNotBlank()) activeTurnIdRef.set(tid) },
                )
                actions.trySend(UiAction.TurnFinished(summary))
            } catch (e: Exception) {
                actions.trySend(UiAction.TurnError(e.message ?: e::class.simpleName ?: "Swarm launch error"))
            }
        }
    }

    private fun launchUserTurn(prompt: String, displayPrompt: String = prompt) {
        val qid = model.pendingQuestionId
        if (qid != null) {
            model.pendingQuestionId = null
            model.appendUserMessage(displayPrompt)
            scope.launch { runCatching { session.client.answerQuestion(QuestionAnswerParams(session.focusedSessionId, qid, prompt)) } }
            return
        }
        model.appendUserMessage(displayPrompt)
        model.startTurnUi()
        val pol = model.approvalMode
        val effort = model.reasoningEffort
        scope.launch {
            try {
                val summary = session.runTurn(
                    prompt = prompt,
                    listener = TuiTurnListener { ev -> actions.trySend(UiAction.Trace(ev)) },
                    approvalMode = pol,
                    interactive = true,
                    reasoningEffort = effort,
                    titleHint = displayPrompt,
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
        val paintedAt = System.nanoTime()
        lastPaintNanos = paintedAt
        if (model.activeApproval != null && model.lastApprovalOptionsVisible && activeApprovalPaintedAtNanos == 0L) {
            activeApprovalPaintedAtNanos = paintedAt
        }
        dirtyFrame = false
    }

    private fun handleMouseSelection(ev: TuiKeyEvent): Boolean = when (ev) {
        is TuiKeyEvent.MouseLeftPress -> {
            copyFeedbackJob?.cancel()
            // JLine NativeWinSysTerminal emits repeated left-press (without 0x20 motion bit) during Windows drag.
            if (model.selection?.dragging == true) model.updateSelection(ev.col, ev.row)
            else model.beginSelection(ev.col, ev.row)
            true
        }
        is TuiKeyEvent.MouseLeftDrag -> {
            model.updateSelection(ev.col, ev.row)
            true
        }
        is TuiKeyEvent.MouseLeftRelease -> {
            val copied = model.finishSelection(ev.col, ev.row)
            if (copied != null) triggerAutoCopy(copied)
            else if (model.modal == null) model.hitZoneAt(ev.row, ev.col)?.let(::handleClickAction)
            true
        }
        else -> false
    }

    private fun handleClickAction(action: TuiClickAction) {
        when (action) {
            TuiClickAction.SelectMain -> { stopAgentInspection(); model.selectMainView() }
            is TuiClickAction.InspectAgent -> openAgentInspection(action.agent)
            TuiClickAction.ToggleBoard -> { stopAgentInspection(); model.inspectedAgent = null; swarmFlows.handleSwarmCommand("") }
            TuiClickAction.ToggleTodoCollapse -> { model.todoCollapsed = !model.todoCollapsed }
            TuiClickAction.ToggleDetails -> { model.toggleDetails() }
        }
    }

    private fun cycleAgentView() {
        val agents = model.dockAgents()
        if (agents.isEmpty()) { model.toggleSwarmPanel(); return }
        if (model.swarmPanelOpen) { stopAgentInspection(); model.selectMainView(); return }
        val cur = model.inspectedAgent
        if (cur == null) { openAgentInspection(agents.first()); return }
        val idx = agents.indexOfFirst { it.sessionId == cur.sessionId }
        if (idx in 0 until agents.lastIndex) openAgentInspection(agents[idx + 1])
        else { stopAgentInspection(); model.inspectedAgent = null; swarmFlows.handleSwarmCommand("") }
    }

    private fun openAgentInspection(agent: TuiDockAgent) = childInspector.open(agent)

    private fun stopAgentInspection() = childInspector.stop()

    private fun triggerAutoCopy(copied: String) {
        val toastText = TuiSelection.formatCopyToast(copied)
        model.transientToast = toastText
        TuiClipboard.buildOsc52Sequence(copied)?.let { seq ->
            runCatching { terminal.writer().apply { print(seq); flush() } }
        }
        scope.launch { TuiClipboard.copyToSystemClipboard(copied) }
        copyFeedbackJob?.cancel()
        copyFeedbackJob = scope.launch {
            delay(450L)
            actions.trySend(UiAction.RunUi { if (model.selection?.dragging == false) model.clearSelection() })
            delay(1_550L)
            actions.trySend(UiAction.RunUi { if (model.transientToast == toastText) model.transientToast = null })
        }
    }

    private fun enterFullScreen(writer: PrintWriter) {
        writer.print("\u001B[?1049h\u001B[?7l\u001B[?2004h\u001B[?1002h\u001B[?1006h\u001B[2J\u001B[H"); writer.flush()
    }

    private fun leaveFullScreen(writer: PrintWriter) {
        writer.print("\u001B[?1006l\u001B[?1002l\u001B[?1000l\u001B[?2004l\u001B[?7h\u001B[?25h\u001B[?1049l"); writer.flush()
    }

    private fun redirectStderrForFullScreen(): AutoCloseable {
        val prev = System.err
        val sink = runCatching {
            val logPath = tuiLogPath()
            Files.createDirectories(logPath.parent)
            PrintStream(Files.newOutputStream(logPath, StandardOpenOption.CREATE, StandardOpenOption.APPEND), true, Charsets.UTF_8)
        }.getOrElse { PrintStream(OutputStream.nullOutputStream()) }
        System.setErr(sink)
        return AutoCloseable {
            System.setErr(prev)
            runCatching { sink.flush(); sink.close() }
        }
    }

    private fun appendTuiLog(line: String) {
        runCatching {
            val logPath = tuiLogPath()
            Files.createDirectories(logPath.parent)
            Files.writeString(logPath, "$line\n", Charsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        }
    }

    private fun tuiLogPath(): Path {
        val bothyHome = System.getenv("BOTHY_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
            ?: Path.of(System.getenv("HOME")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home", "."), ".bothy")
        return bothyHome.resolve("logs").resolve("tui.log")
    }

    companion object {
        private const val STREAM_FRAME_INTERVAL_NANOS = 18_000_000L
        internal const val MAX_BATCH_EVENTS = 64
    }
}

internal enum class BatchStep { CONTINUE, STOP_BATCH, EXIT }

internal inline fun <T> runBoundedBatch(
    first: T,
    maxBatch: Int,
    tryReceive: () -> T?,
    handle: (T) -> BatchStep,
): Boolean {
    var cur: T? = first
    var processed = 0
    while (cur != null) {
        processed++
        when (handle(cur)) {
            BatchStep.EXIT -> return false
            BatchStep.STOP_BATCH -> return true
            BatchStep.CONTINUE -> Unit
        }
        if (processed >= maxBatch) return true
        cur = tryReceive()
    }
    return true
}
