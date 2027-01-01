package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Pure protocol line-mode TUI frontend communicating strictly via canonical [TuiClientSession] / `AppClient`.
 * Supports client-local `focusedSessionId`, `session/resyncRequired` recovery, `SessionPage.partial`,
 * `turn/undo`, `checkpoint/list`, fail-closed non-TTY approvals, and Ctrl+C `turn/interrupt`.
 */
class InteractiveTuiApp(
    private val session: TuiClientSession,
    private val console: TuiConsole,
    private val initialSessionId: String? = null,
    private val endpointLabel: String = "in-process",
    private val requestedPolicy: ApprovalMode? = null,
) {
    private val renderer = TuiRenderer(console, session.redactor)
    private val theme get() = renderer.theme
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeTurnIdRef = AtomicReference<String?>(null)
    private var currentPolicy: ApprovalMode = ApprovalMode.ASK
    private var lastSnapshot: TuiHostSnapshot? = null
    private var activeProvider: String = ""
    private var activeModel: String = ""
    private var reasoningEffort: String? = null
    private var modelReady: Boolean = true
    private var anyFailure = false
    private var pendingQuestionId: String? = null
    private var discoveredSkills: List<DesktopSkillItemDto> = emptyList()

    private val configCommands = TuiConfigCommands(session, console, renderer) { updated ->
        syncFromConfig(updated, updatePolicy = true)
    }
    private val swarmCommands = InteractiveSwarmCommands(
        session, console, theme, FullScreenSwarmPanel(theme, session.redactor), onLaunchSwarm = ::executeSwarmLaunch,
    )

    suspend fun runLoop(): Int {
        val ceiling = if (console.isInteractiveTty) ApprovalMode.APPROVE_ALL else (requestedPolicy ?: ApprovalMode.ASK)
        val snapshot = session.initialize(interactive = console.isInteractiveTty, maxApprovalMode = ceiling)
        lastSnapshot = snapshot
        discoveredSkills = runCatching { session.listDesktopSkills(refresh = false).skills }.getOrDefault(emptyList())
        syncFromConfig(snapshot.config, updatePolicy = false)
        currentPolicy = if (console.isInteractiveTty) {
            requestedPolicy ?: snapshot.config.approvalMode
        } else {
            requestedPolicy?.let { stricterApprovalMode(it, snapshot.init.approvalMode) } ?: snapshot.init.approvalMode
        }
        attachInitialSession()
        session.startResyncWatcher(scope) { read, reason ->
            console.printlnStyled(theme.warn("  [resynced ${read.items.size} items (${sanitizeTerminalText(reason)})]"))
        }
        session.startSwarmWatcher(scope)
        renderer.renderBanner(snapshot, session.focusedSessionId, currentPolicy, endpointLabel)
        console.setInterruptHandler { handleCtrlC() }
        return runInputLoop()
    }

    internal fun promptApproval(request: ApprovalRequestParams): ApprovalRespondParams {
        console.stopSpinner()
        console.printlnRaw()
        if (!console.isInteractiveTty) {
            console.printlnStyled(theme.warn("  [non-interactive terminal: auto-denying approval for ${sanitizeTerminalText(request.tool)}]"))
            return ApprovalRespondParams(request.sessionId, request.approvalId, ApprovalDecision.DENY)
        }
        val allowSession = !request.alwaysAsk && request.domain.isNotBlank()
        renderer.renderApprovalCard(request, currentPolicy, allowSession)
        val decision = if (console.ansiEnabled) selectApprovalAnsi(request, allowSession) else selectApprovalPlain(request, allowSession)
        return ApprovalRespondParams(request.sessionId, request.approvalId, decision)
    }

    private suspend fun attachInitialSession() {
        if (!initialSessionId.isNullOrBlank()) {
            session.openAndFocusSession(initialSessionId)
        } else {
            session.createAndFocusSession(approvalMode = if (console.isInteractiveTty) null else currentPolicy)
        }
    }

    private suspend fun runInputLoop(): Int {
        try {
            while (true) {
                if (console.ansiEnabled) console.printlnStyled(theme.rule(console.terminalWidth.coerceIn(60, 88)))
                when (val read = console.readInputLine(buildPrompt(), buildRightPrompt())) {
                    ConsoleReadResult.Eof -> break
                    ConsoleReadResult.Interrupted -> continue
                    is ConsoleReadResult.Line -> if (!dispatchLine(read.text.trim())) break
                }
            }
        } finally {
            session.stopResyncWatcher()
            session.stopSwarmWatcher()
            console.stopSpinner()
            scope.cancel()
        }
        return if (anyFailure && !console.isInteractiveTty) 1 else 0
    }

    private fun buildPrompt(): String = when {
        pendingQuestionId != null -> if (console.ansiEnabled) theme.warn("answer ❯ ") else "answer> "
        console.ansiEnabled -> theme.accentBold("❯ ")
        else -> "bothy> "
    }

    private fun buildRightPrompt(): String? {
        if (!console.ansiEnabled || activeProvider.isBlank()) return null
        val dot = if (modelReady) theme.ok("●") else theme.warn("○")
        val modelShort = TuiTheme.truncatePlain("$activeProvider/$activeModel", 36)
        return "$dot ${theme.dim("$modelShort · ${currentPolicy.wireLabel()}")}"
    }

    private fun syncFromConfig(cfg: ConfigSnapshotDto, updatePolicy: Boolean) {
        activeProvider = cfg.providerId
        activeModel = cfg.model
        reasoningEffort = cfg.reasoningEffort
        modelReady = cfg.model.isNotBlank() && (cfg.hasApiKey || isLocalOrMock(cfg))
        if (updatePolicy) currentPolicy = cfg.approvalMode
        lastSnapshot = lastSnapshot?.copy(config = cfg)
        refreshCompletions()
    }

    private fun refreshCompletions() {
        val skillItems = TuiSlashCommands.mergeWithSkills(SLASH_COMMANDS, discoveredSkills)
            .drop(SLASH_COMMANDS.size)
            .map { (cmd, desc) -> TuiCompletion(cmd, desc, "Skills") }
        val items = SLASH_COMMANDS.map { (cmd, desc) -> TuiCompletion(cmd, desc, "Commands") } +
            skillItems +
            listOf("ask", "approve_all", "deny_all").map { TuiCompletion("/approval $it", "Set approval mode", "Policy") } +
            listOf(
                TuiCompletion("/config reload", "Reload config.json from disk", "Config"),
                TuiCompletion("/config set ", "Update an option in config.json", "Config"),
                TuiCompletion("/swarm post ", "Post a message to the Swarm Board", "Swarm"),
                TuiCompletion("/swarm close ", "Close a Swarm member", "Swarm"),
                TuiCompletion("/worktree diff ", "Inspect diff for a managed worktree", "Worktree"),
                TuiCompletion("/worktree merge ", "Merge a worktree (--confirm)", "Worktree"),
                TuiCompletion("/worktree discard ", "Discard a worktree (--confirm)", "Worktree"),
            )
        console.setCompletions(items)
    }

    private suspend fun dispatchLine(trimmed: String): Boolean = when {
        trimmed.isEmpty() -> true
        trimmed == "/" -> openCommandPalette()
        trimmed.startsWith("/") -> handleSlashCommand(trimmed)
        else -> {
            val directPost = TuiSwarmCommandParser.parseDirectWorkerPost(trimmed, session.swarmState.snapshot().members)
            if (directPost != null) swarmCommands.runSwarmPost(directPost.body, directPost.directedTo)
            else executeUserTurn(trimmed)
            true
        }
    }

    private suspend fun openCommandPalette(): Boolean {
        val items = TuiSlashCommands.mergeWithSkills(SLASH_COMMANDS, discoveredSkills)
            .map { (cmd, desc) -> TuiSelectItem(cmd, cmd, desc) }
        val picked = console.selectOption("Command Palette", items, placeholder = "Command [number or /cmd, Enter to cancel]: ")
            ?: return true
        return handleSlashCommand(picked)
    }

    private fun handleCtrlC() {
        val turnId = activeTurnIdRef.get() ?: return
        console.stopSpinner(); console.printlnRaw()
        console.printlnStyled(theme.warn("  [interrupting active turn ${sanitizeTerminalText(turnId.take(8))}…]"))
        scope.launch { runCatching { session.interruptTurn("user_interrupt") } }
    }

    private suspend fun executeSwarmLaunch(task: String) {
        try {
            console.startSpinner("Launching swarm...")
            val summary = session.runSwarmLaunch(
                task = task,
                listener = renderer,
                approvalMode = currentPolicy,
                interactive = console.isInteractiveTty,
                reasoningEffort = reasoningEffort,
                onStarted = { tid -> if (tid.isNotBlank()) activeTurnIdRef.set(tid) },
            )
            if (!summary.succeeded) anyFailure = true
            pendingQuestionId = summary.pendingQuestionId
            renderer.renderTurnFooter(summary)
        } finally {
            console.stopSpinner()
            activeTurnIdRef.set(null)
        }
    }

    private suspend fun executeUserTurn(prompt: String) {
        val qid = pendingQuestionId
        if (qid != null) {
            pendingQuestionId = null
            runCatching { session.client.answerQuestion(QuestionAnswerParams(session.focusedSessionId, qid, prompt)) }
            return
        }
        try {
            console.startSpinner("Thinking...")
            val summary = session.runTurn(
                prompt = prompt,
                listener = renderer,
                approvalMode = currentPolicy,
                interactive = console.isInteractiveTty,
                reasoningEffort = reasoningEffort,
                onStarted = { tid -> if (tid.isNotBlank()) activeTurnIdRef.set(tid) },
            )
            if (!summary.succeeded) anyFailure = true
            pendingQuestionId = summary.pendingQuestionId
            renderer.renderTurnFooter(summary)
        } finally {
            console.stopSpinner()
            activeTurnIdRef.set(null)
        }
    }

    private fun selectApprovalAnsi(request: ApprovalRequestParams, allowSession: Boolean): ApprovalDecision {
        val options = buildList {
            add(TuiSelectItem(ApprovalDecision.APPROVE_ONCE, "Allow once", badge = "y", badgeOk = true))
            if (allowSession) {
                add(TuiSelectItem(ApprovalDecision.APPROVE_SESSION, "Allow & remember '${sanitizeTerminalText(request.domain)}' for session", badge = "s", badgeOk = true))
            }
            add(TuiSelectItem(ApprovalDecision.DENY, "Deny", badge = "n"))
        }
        val hotkeys = buildMap {
            put('y', ApprovalDecision.APPROVE_ONCE)
            if (allowSession) put('s', ApprovalDecision.APPROVE_SESSION)
            put('n', ApprovalDecision.DENY)
        }
        return console.selectOption("Decision", options, hotkeys = hotkeys) ?: run {
            console.printlnStyled(theme.dim("  [approval cancelled -> denied]"))
            ApprovalDecision.DENY
        }
    }

    private fun selectApprovalPlain(request: ApprovalRequestParams, allowSession: Boolean): ApprovalDecision {
        val choicesText = if (allowSession) {
            "[y] allow once / [s] allow & remember '${sanitizeTerminalText(request.domain)}' for session / [n] deny"
        } else {
            "[y] allow once / [n] deny"
        }
        return when (val read = console.readInputLine("Approve ($choicesText)? ")) {
            ConsoleReadResult.Eof, ConsoleReadResult.Interrupted -> {
                console.printlnStyled("[approval cancelled -> denied]"); ApprovalDecision.DENY
            }
            is ConsoleReadResult.Line -> when (read.text.trim().lowercase()) {
                "y", "yes" -> ApprovalDecision.APPROVE_ONCE
                "s", "session" -> if (allowSession) ApprovalDecision.APPROVE_SESSION else ApprovalDecision.APPROVE_ONCE
                else -> ApprovalDecision.DENY
            }
        }
    }

    private suspend fun handleSlashCommand(raw: String): Boolean {
        val parts = raw.split(Regex("\\s+"), limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim().orEmpty()
        return when (cmd) {
            "/exit", "/quit" -> false
            "/help" -> { renderer.renderHelpCard(); true }
            "/clear" -> { console.clearScreen(); lastSnapshot?.let { renderer.renderBanner(it, session.focusedSessionId, currentPolicy, endpointLabel) }; true }
            "/connect" -> { configCommands.handleConnect(arg); true }
            "/models", "/model" -> { configCommands.handleModels(arg); true }
            "/reasoning", "/effort", "/thinking" -> { configCommands.handleReasoning(arg); true }
            "/endpoint", "/api", "/protocol" -> { configCommands.handleEndpoint(arg); true }
            "/config" -> { configCommands.handleConfig(arg); true }
            "/status" -> { configCommands.handleStatus(session.focusedSessionId); true }
            "/skills" -> { showSkills(refresh = false); true }
            "/reload-skills" -> { showSkills(refresh = true); true }
            "/swarm" -> { swarmCommands.handleSwarm(arg); true }
            "/worktrees", "/worktree" -> { swarmCommands.handleWorktree(cmd, arg); true }
            "/new" -> { startFreshSession(); true }
            "/sessions" -> { renderer.renderSessions(session.listSessions(), session.focusedSessionId); true }
            "/resume" -> { resumeSession(arg); true }
            "/undo" -> { handleUndo(arg); true }
            "/checkpoints" -> { renderer.renderCheckpoints(session.listCheckpoints().checkpoints); true }
            "/approval" -> { updateApprovalPolicy(arg); true }
            "/steer" -> { console.printlnStyled(theme.dim("Live steering is unavailable in line chat. Enter a follow-up as a normal message.")); true }
            "/usage" -> { console.printlnStyled(theme.dim("Token usage is shown in each turn footer.")); true }
            else -> handleDynamicSkillOrUnknown(cmd, arg)
        }
    }

    private suspend fun showSkills(refresh: Boolean) {
        val res = runCatching { session.listDesktopSkills(refresh = refresh) }.getOrElse { err ->
            console.printlnStyled(theme.err("Skills error: ${sanitizeTerminalText(err.message.orEmpty())}"))
            return
        }
        discoveredSkills = res.skills
        refreshCompletions()
        if (refresh) {
            console.printlnStyled("${theme.ok("✓")} Reloaded ${res.skills.size} skill(s) from disk.")
            return
        }
        if (res.skills.isEmpty()) {
            console.printlnStyled(theme.dim("No skills discovered."))
            return
        }
        res.skills.forEach { s ->
            val scopeTag = if (s.scope == "workspace") theme.ok("[workspace]") else theme.info("[global]")
            console.printlnStyled("  ${theme.accent("/${sanitizeTerminalText(s.name)}".padEnd(18))} $scopeTag ${theme.subtle(sanitizeTerminalText(s.description))}")
        }
    }

    private suspend fun handleDynamicSkillOrUnknown(cmd: String, arg: String): Boolean {
        val skill = TuiSlashCommands.resolveSkillCommand(cmd, discoveredSkills, SLASH_COMMANDS)
        if (skill != null) {
            executeUserTurn(TuiSlashCommands.buildSkillInvocationPrompt(skill.name, arg))
            return true
        }
        console.printlnStyled(theme.warn("Unknown command: ${sanitizeTerminalText(cmd)}") + theme.dim(" (type / or /help)"))
        return true
    }

    private suspend fun startFreshSession() {
        val created = session.createAndFocusSession(approvalMode = if (console.isInteractiveTty) null else currentPolicy)
        pendingQuestionId = null
        console.printlnStyled("${theme.ok("✓")} Started new session: ${theme.bold(sanitizeTerminalText(created.sessionId.take(8)))} ${theme.dim("(${sanitizeTerminalText(created.sessionId)})")}")
    }

    private suspend fun resumeSession(prefix: String) {
        val page = session.listSessions()
        val all = page.items
        if (prefix.isBlank()) {
            if (all.isEmpty()) { console.printlnStyled(theme.dim("No saved sessions.")); return }
            val items = all.take(20).map { s ->
                TuiSelectItem(s.sessionId, s.sessionId.take(8), s.title ?: "(untitled)", badge = s.status.name, active = s.sessionId == session.focusedSessionId)
            }
            val title = if (page.partial) "Resume Session (partial)" else "Resume Session"
            val picked = console.selectOption(title, items, placeholder = "Session [number or prefix, Enter to cancel]: ") ?: return
            session.openAndFocusSession(picked); pendingQuestionId = null
            console.printlnStyled("${theme.ok("✓")} Resumed session: ${theme.bold(sanitizeTerminalText(picked.take(8)))}")
            return
        }
        val matches = all.filter { it.sessionId == prefix || it.sessionId.startsWith(prefix) }
        when {
            matches.isEmpty() -> console.printlnStyled(theme.warn("No session matching '${sanitizeTerminalText(prefix)}'."))
            matches.size > 1 -> console.printlnStyled(theme.warn("Ambiguous prefix '${sanitizeTerminalText(prefix)}' (${matches.size} matches)."))
            else -> {
                val id = matches.first().sessionId
                session.openAndFocusSession(id); pendingQuestionId = null
                console.printlnStyled("${theme.ok("✓")} Resumed session: ${theme.bold(sanitizeTerminalText(id.take(8)))}")
            }
        }
    }

    private suspend fun handleUndo(arg: String) {
        val tokens = arg.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val res = if (tokens.firstOrNull() in setOf("--confirm", "confirm") && tokens.size >= 3) {
            session.undoTurn(turnId = tokens[1], confirmationToken = tokens[2], confirmedPaths = tokens.drop(3))
        } else {
            session.undoTurn(turnId = arg.takeIf { it.isNotBlank() })
        }
        if (res.ok) {
            console.printlnStyled(theme.ok("✓ ${sanitizeTerminalText(res.message)}"))
        } else {
            val details = if (res.conflicts.isNotEmpty()) "\n  Conflicts: ${res.conflicts.joinToString("; ")}" else ""
            val hint = if (res.unattributedPaths.isNotEmpty() && !res.turnId.isNullOrBlank() && !res.confirmationToken.isNullOrBlank()) {
                "\n  Confirm with: /undo --confirm ${res.turnId} ${res.confirmationToken}"
            } else ""
            console.printlnStyled(theme.warn("! ${sanitizeTerminalText(res.message + details + hint)}"))
        }
    }

    private suspend fun updateApprovalPolicy(rawPolicy: String) {
        if (rawPolicy.isBlank()) {
            console.printlnStyled("Current approval mode: ${currentPolicy.wireLabel()}")
            return
        }
        if (!console.isInteractiveTty) {
            console.printlnStyled("Policy changes via /approval are disabled in non-interactive mode.")
            return
        }
        try {
            val parsed = parseApprovalModeStrict(rawPolicy)
            val updated = session.setConfigOption("approvalMode", parsed.name)
            syncFromConfig(updated, updatePolicy = true)
            console.printlnStyled("${theme.ok("✓")} Approval mode updated to: ${theme.bold(currentPolicy.wireLabel())}")
        } catch (e: Exception) {
            console.printlnStyled(theme.err("Invalid approval policy: ${sanitizeTerminalText(e.message.orEmpty())}"))
        }
    }

    private companion object {
        val SLASH_COMMANDS = TuiSlashCommands.INTERACTIVE
    }
}
