package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Protocol renderer displaying banners, streaming thinking/Markdown, tool rows, diffs, and session telemetry. */
class TuiRenderer(
    private val console: TuiConsole,
    private val redactor: TuiRedactor = TuiRedactor(),
) : TuiTurnListener {
    internal val theme = TuiTheme(console.ansiEnabled)
    private val markdown = TuiMarkdown(theme)
    private val stream = redactor.Stream(::renderEvent)
    private val internalTools = mutableSetOf<String>()
    private val json = Json { ignoreUnknownKeys = true }
    private val streamedItemsByAttempt = mutableMapOf<String, MutableSet<String>>()
    private val streamedItemIds = mutableSetOf<String>()
    private var openTextStream = false
    private var openReasoning = false
    private var errorShownThisTurn = false

    fun renderBanner(
        snapshot: TuiHostSnapshot,
        sessionId: String,
        policy: ApprovalMode,
        endpointLabel: String,
    ) {
        val width = console.terminalWidth.coerceIn(62, 86)
        val inner = width - 4
        val leftHeader = theme.brand("◆ Bothy") + " " + theme.dim("v${sanitizeTerminalText(snapshot.init.serverVersion)}")
        val statusBadge = if (snapshot.modelReady) theme.ok("● ready") else theme.warn("○ setup required")
        val headerGap = (inner - TuiTheme.visibleWidth(leftHeader) - TuiTheme.visibleWidth(statusBadge)).coerceAtLeast(2)
        val modelSpec = TuiTheme.truncatePlain(
            sanitizeTerminalText(TuiConfigCommands.formatModelDisplay(snapshot.config.providerId, snapshot.config.model, snapshot.config.baseUrl)),
            (inner - 16).coerceAtLeast(18),
        )
        val dirDisplay = TuiTheme.shortenPath(sanitizeTerminalText(snapshot.workspaceDir), (inner - 14).coerceAtLeast(20))
        val rows = listOf(
            leftHeader + " ".repeat(headerGap) + statusBadge,
            "",
            kvRow("directory", theme.subtle(dirDisplay)),
            kvRow("model", if (snapshot.modelReady) theme.accentBold(modelSpec) else theme.bold(modelSpec) + "  " + theme.warn("(setup required)")),
            kvRow("session", "${theme.subtle(sanitizeTerminalText(sessionId.take(8)))}  ${theme.dim("·")}  ${theme.dim("approval")} ${theme.subtle(policy.wireLabel())}  ${theme.dim("·")}  ${theme.dim(sanitizeTerminalText(endpointLabel))}"),
            "",
            bannerTip(snapshot.modelReady),
        )
        console.printlnRaw()
        theme.box(lines = rows, width = width).forEach(console::printlnStyled)
        console.printlnRaw()
    }

    fun renderConfigView(config: ConfigSnapshotDto, workspace: WorkspaceStatusResult? = null) {
        val width = console.terminalWidth.coerceIn(62, 86)
        val inner = width - 4
        val ready = config.model.isNotBlank() && (config.hasApiKey || isLocalOrMock(config))
        val readyBadge = if (ready) theme.ok("● ready") else theme.warn("○ not ready")
        val modelLabel = TuiConfigCommands.formatModelDisplay(config.providerId, config.model, config.baseUrl)
        val rows = mutableListOf(
            kvRow("model", "${theme.accentBold(sanitizeTerminalText(modelLabel))}  $readyBadge"),
            kvRow("auth", theme.subtle(if (config.hasApiKey) "configured" else if (isLocalOrMock(config)) "local" else "none")),
            kvRow("wire api", theme.subtle(sanitizeTerminalText(config.wire.ifBlank { "default" }))),
        )
        if (config.baseUrl.isNotBlank()) {
            rows += kvRow("baseURL", theme.subtle(TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(config.baseUrl)), inner - 14)))
        }
        rows += kvRow("effort", theme.accent(sanitizeTerminalText(config.reasoningEffort ?: workspace?.reasoningEffort ?: "auto")))
        val sandboxPart = if (config.sandboxMode.name == "STRICT") " · sandbox=strict" else ""
        rows += kvRow("runtime", theme.subtle("approval=${config.approvalMode.wireLabel()}$sandboxPart · shell=${config.shellEnabled} · edit=${config.fileEditEnabled}"))
        workspace?.storageDir?.takeIf { it.isNotBlank() }?.let { rows += kvRow("storage", theme.dim(TuiTheme.shortenPath(sanitizeTerminalText(it), inner - 14))) }
        workspace?.mcpServerIds?.takeIf { it.isNotEmpty() }?.let { rows += kvRow("mcp", theme.subtle(sanitizeTerminalText(it.joinToString(", ")))) }
        theme.box(title = "Configuration (rev ${config.revision})", lines = rows, width = width).forEach(console::printlnStyled)
        console.printlnRaw()
    }

    fun renderApprovalCard(request: ApprovalRequestParams, policy: ApprovalMode, remembersOnApprove: Boolean) {
        val width = console.terminalWidth.coerceIn(62, 86)
        val inner = width - 4
        val rows = mutableListOf(
            kvRow("tool", "${theme.accentBold(sanitizeTerminalText(request.tool))}  ${theme.dim("[${sanitizeTerminalText(request.domain)} · ${policy.wireLabel()}]")}"),
        )
        if (request.reason.isNotBlank()) {
            rows += kvRow("reason", theme.subtle(TuiTheme.truncatePlain(sanitizeTerminalText(request.reason), inner - 14)))
        }
        val preview = summarizeArgsForApproval(sanitizeTerminalText(request.argumentsJson))
        val shown = if (preview.length > MAX_APPROVAL_ARG_CHARS) preview.take(MAX_APPROVAL_ARG_CHARS) + "\n… (truncated)" else preview
        rows += ""
        shown.lineSequence().take(18).forEach { line ->
            rows += theme.border("│ ") + theme.code(TuiTheme.truncatePlain(line, inner - 3))
        }
        if (remembersOnApprove) {
            rows += ""
            rows += theme.warn("note: allow-session will remember '${sanitizeTerminalText(request.domain)}' for this session.")
        }
        theme.box(title = "Approval Required", lines = rows, width = width).forEach(console::printlnStyled)
    }

    fun renderHelpCard() {
        val width = console.terminalWidth.coerceIn(62, 86)
        val rows = listOf(
            theme.dim("Setup & Models"),
            cmdRow("/connect [provider]", "Connect provider, baseURL, API key & model"),
            cmdRow("/models [p/m]", "Switch active model or fetch live models"),
            cmdRow("/effort [level]", "Adjust thinking effort (off..max)"),
            cmdRow("/endpoint [wire]", "Switch wire protocol endpoint & baseURL"),
            cmdRow("/config [reload|set]", "View config, edit options, or reload config.json"),
            cmdRow("/status", "Check model readiness, profile & session"),
            "",
            theme.dim("Session & Controls"),
            cmdRow("/", "Open interactive command palette"),
            cmdRow("/new", "Start a fresh session"),
            cmdRow("/sessions", "List saved sessions"),
            cmdRow("/resume [id]", "Interactive picker or resume session by ID/prefix"),
            cmdRow("/undo [turnId]", "Revert workspace files from a turn checkpoint"),
            cmdRow("/checkpoints", "List recorded workspace checkpoints"),
            cmdRow("/swarm [post|close]", "Show Swarm Board, post to board, or close member"),
            cmdRow("/worktrees", "List active managed git worktrees"),
            cmdRow("/worktree diff|merge|discard", "Inspect, merge, or discard a git worktree"),
            cmdRow("/approval [mode]", "Pick or set mode (ask|approve_all|deny_all)"),
            cmdRow("/usage", "Show cumulative token & cache telemetry"),
            cmdRow("/clear", "Clear screen and redraw header"),
            cmdRow("/exit", "Quit Bothy"),
        )
        theme.box(title = "Commands", lines = rows, width = width).forEach(console::printlnStyled)
        console.printlnRaw()
    }

    fun renderTurnFooter(summary: TuiTurnSummary) {
        console.stopSpinner()
        stream.finish()
        closeOpenStreams()
        val secs = String.format(Locale.US, "%.1fs", summary.durationMs / 1000.0)
        val cache = String.format(Locale.US, "%.1f%%", summary.usage.cacheHitRatePercent())
        val inTok = TuiTheme.formatTokens(summary.usage.inputTokens)
        val outTok = TuiTheme.formatTokens(summary.usage.outputTokens)
        val statusIcon = if (summary.succeeded) theme.ok("✓") else theme.err("✗")
        val statusText = sanitizeTerminalText(summary.status.name)
        console.printlnStyled("  $statusIcon ${theme.dim("$statusText · $secs · tools=${summary.toolCallCount} · in=$inTok · out=$outTok · cache=$cache")}")
        if (summary.errorMessage != null && !errorShownThisTurn) {
            val err = sanitizeTerminalText("  error [${summary.errorCode.orEmpty()}]: ${summary.errorMessage}")
            console.printlnStyled(theme.err(redactor.clean(err)))
        }
        console.printlnRaw()
    }

    fun renderSessions(page: SessionPageDto, activeId: String) {
        if (page.items.isEmpty()) {
            console.printlnStyled(theme.dim(if (page.partial) "Loading sessions (partial)…" else "No saved sessions."))
            return
        }
        val width = console.terminalWidth.coerceIn(62, 86)
        val inner = width - 4
        val rows = page.items.take(15).map { s ->
            val mark = if (s.sessionId == activeId) theme.accent("★") else theme.dim("·")
            val shortId = sanitizeTerminalText(s.sessionId.take(8))
            val title = TuiTheme.truncatePlain(sanitizeTerminalText(s.title?.takeIf { it.isNotBlank() } ?: "(untitled)"), (inner - 26).coerceAtLeast(16))
            "$mark ${theme.bold(shortId)}  ${theme.dim("[${sanitizeTerminalText(s.status.name)}]")}  $title"
        } + if (page.partial) listOf(theme.warn("  … partial list (more sessions available)")) else emptyList()
        val suffix = if (page.partial) " · partial" else ""
        theme.box(title = "Saved Sessions (${page.items.size}$suffix)", lines = rows, width = width).forEach(console::printlnStyled)
        console.printlnRaw()
    }

    fun renderCheckpoints(checkpoints: List<CheckpointSummaryDto>) {
        if (checkpoints.isEmpty()) {
            console.printlnStyled(theme.dim("No workspace checkpoints recorded for this session."))
            return
        }
        val width = console.terminalWidth.coerceIn(62, 86)
        val rows = checkpoints.take(15).map { cp ->
            val tag = if (cp.undone) theme.dim("[undone]") else theme.ok("[active]")
            val files = cp.files.take(3).joinToString(", ") + if (cp.files.size > 3) " +${cp.files.size - 3}" else ""
            "  ${theme.bold(sanitizeTerminalText(cp.turnId.take(12)))}  $tag  ${theme.subtle(sanitizeTerminalText(files.ifBlank { "(no files)" }))}"
        }
        theme.box(title = "Workspace Checkpoints (${checkpoints.size})", lines = rows, width = width).forEach(console::printlnStyled)
        console.printlnRaw()
    }

    fun renderUsage(usage: UsageDto) {
        val hit = String.format(Locale.US, "%.1f%%", usage.cacheHitRatePercent())
        val width = console.terminalWidth.coerceIn(58, 80)
        val rows = listOf(
            kvRow("input", theme.bold(TuiTheme.formatTokens(usage.inputTokens)) + theme.dim(" (${usage.inputTokens})")),
            kvRow("output", theme.bold(TuiTheme.formatTokens(usage.outputTokens)) + theme.dim(" (${usage.outputTokens})")),
            kvRow("reasoning", theme.subtle(formatReasoningUsage(usage))),
            kvRow("cache read", theme.ok(TuiTheme.formatTokens(usage.cacheReadTokens)) + theme.dim(" (hit $hit)")),
            kvRow("cache write", theme.subtle(TuiTheme.formatTokens(usage.cacheWriteTokens))),
        )
        theme.box(title = "Token Usage", lines = rows, width = width).forEach(console::printlnStyled)
        console.printlnRaw()
    }

    fun renderDiff(diff: String) {
        diff.lineSequence().take(80).forEach { rawLine ->
            val line = sanitizeTerminalText(rawLine)
            val styled = when {
                line.startsWith("+++") || line.startsWith("---") -> theme.dim(line)
                line.startsWith("@@") -> theme.accent(line)
                line.startsWith("+") -> theme.ok(line)
                line.startsWith("-") -> theme.err(line)
                else -> theme.subtle(line)
            }
            console.printlnStyled("    ${theme.border("│")} $styled")
        }
    }

    fun resetTurnState() {
        internalTools.clear(); streamedItemsByAttempt.clear(); streamedItemIds.clear()
        openTextStream = false; openReasoning = false; errorShownThisTurn = false
    }

    override fun onEvent(event: TuiTraceEvent) = stream.onEvent(event)

    private fun renderEvent(event: TuiTraceEvent) {
        when (event) {
            is TuiTraceEvent.TurnStarted -> { resetTurnState(); console.startSpinner("Thinking...") }
            is TuiTraceEvent.ReasoningDelta -> handleReasoningDelta(event)
            is TuiTraceEvent.TextDelta -> handleTextDelta(event)
            is TuiTraceEvent.ReasoningCompleted -> closeReasoningStream()
            is TuiTraceEvent.ToolOutputDelta -> handleToolOutputDelta(event)
            is TuiTraceEvent.SubagentEvent -> {
                console.stopSpinner(); closeOpenStreams()
                val label = sanitizeTerminalText(event.label?.ifBlank { null } ?: event.childSessionId.take(8))
                val state = event.status?.name?.lowercase() ?: event.kind
                console.printlnStyled("  ${theme.accent("◇")} ${theme.bold("Subagent")} ${theme.subtle(label)} ${theme.dim("[$state]")}")
            }
            is TuiTraceEvent.TurnFinished -> { console.stopSpinner(); closeOpenStreams() }
            is TuiTraceEvent.OutputInvalidated -> handleInvalidated(event)
            is TuiTraceEvent.AssistantMessage -> handleAssistantMessage(event)
            is TuiTraceEvent.ToolStarted -> handleToolStarted(event)
            is TuiTraceEvent.ToolCompleted -> handleToolCompleted(event)
            is TuiTraceEvent.FileChanged -> renderFileChanged(event)
            is TuiTraceEvent.Notice -> renderNotice(event)
            is TuiTraceEvent.QuestionAsked -> renderQuestion(event)
            is TuiTraceEvent.TurnFailed -> renderTurnFailed(event)
            else -> Unit
        }
    }

    private fun handleReasoningDelta(event: TuiTraceEvent.ReasoningDelta) {
        console.stopSpinner()
        if (!openReasoning) {
            closeTextStream()
            console.printRaw("${theme.border("┊ ")}${theme.italicDim("thinking: ")}")
            openReasoning = true
        }
        console.printRaw(theme.italicDim(sanitizeTerminalText(event.text)))
    }

    private fun handleTextDelta(event: TuiTraceEvent.TextDelta) {
        console.stopSpinner(); closeReasoningStream()
        streamedItemIds += event.itemId
        event.attemptId?.let { att -> streamedItemsByAttempt.getOrPut(att) { mutableSetOf() }.add(event.itemId) }
        openTextStream = true
        console.printRaw(sanitizeTerminalText(event.text))
    }

    private fun handleToolOutputDelta(event: TuiTraceEvent.ToolOutputDelta) {
        if (event.itemId in internalTools) return
        console.stopSpinner(); closeReasoningStream(); openTextStream = true
        console.printRaw(theme.dim(sanitizeTerminalText(event.text)))
    }

    private fun handleInvalidated(event: TuiTraceEvent.OutputInvalidated) {
        console.stopSpinner(); closeOpenStreams()
        val toRemove = event.itemIds.toSet() + streamedItemsByAttempt.remove(event.attemptId).orEmpty()
        streamedItemIds.removeAll(toRemove)
        streamedItemsByAttempt.values.forEach { it.removeAll(toRemove) }
        console.printlnStyled(theme.warn("  [Provisional output discarded for invalidated attempt ${sanitizeTerminalText(event.attemptId)} (${sanitizeTerminalText(event.reason)})]"))
    }

    private fun handleAssistantMessage(event: TuiTraceEvent.AssistantMessage) {
        console.stopSpinner(); closeReasoningStream()
        if (event.itemId in streamedItemIds) { closeTextStream(); return }
        closeTextStream()
        if (event.text.isNotBlank()) console.printlnStyled(markdown.renderBlock(event.text))
    }

    private fun handleToolStarted(event: TuiTraceEvent.ToolStarted) {
        if (event.internal) { internalTools += event.itemId; return }
        console.stopSpinner(); closeOpenStreams()
        val preview = TuiTheme.truncatePlain(sanitizeTerminalText(event.arguments.replace('\n', ' ')), 84)
        console.printlnStyled("  ${theme.accent("●")} ${theme.bold(sanitizeTerminalText(event.tool))} ${theme.dim(preview)}")
        console.startSpinner("Running ${sanitizeTerminalText(event.tool)}...")
    }

    private fun handleToolCompleted(event: TuiTraceEvent.ToolCompleted) {
        internalTools.remove(event.itemId)
        if (event.internal) return
        console.stopSpinner(); closeOpenStreams()
        val icon = if (event.status == "COMPLETED") theme.ok("✓") else theme.err("✗")
        console.printlnStyled("  $icon ${theme.subtle(sanitizeTerminalText(event.tool))} ${theme.dim("[${sanitizeTerminalText(event.status)}]")}")
        val output = event.output ?: return
        val diff = extractDiffField(output)
        if (!diff.isNullOrBlank()) renderDiff(diff) else summarizeToolOutput(output).takeIf { it.isNotBlank() }?.let { console.printlnStyled("    ${theme.dim(it)}") }
    }

    private fun renderFileChanged(event: TuiTraceEvent.FileChanged) {
        console.stopSpinner(); closeOpenStreams()
        console.printlnStyled("  ${theme.accent("✎")} ${theme.bold(sanitizeTerminalText(event.path))} ${theme.ok("+${event.added}")}${theme.dim("/")}${theme.err("-${event.removed}")}")
    }

    private fun renderNotice(event: TuiTraceEvent.Notice) {
        if (event.noticeKind.equals("workspace_changed", ignoreCase = true)) return
        console.stopSpinner(); closeOpenStreams()
        console.printlnStyled("  ${theme.dim("[${sanitizeTerminalText(event.noticeKind.lowercase())}] ${sanitizeTerminalText(event.message)}")}")
    }

    private fun renderQuestion(event: TuiTraceEvent.QuestionAsked) {
        console.stopSpinner(); closeOpenStreams()
        console.printlnStyled("  ${theme.warn("?")} ${theme.bold(sanitizeTerminalText(event.text))}")
    }

    private fun renderTurnFailed(event: TuiTraceEvent.TurnFailed) {
        errorShownThisTurn = true; console.stopSpinner(); closeOpenStreams()
        console.printlnStyled("  ${theme.err("✗ Turn failed [${sanitizeTerminalText(event.code)}]: ${sanitizeTerminalText(event.message)}")}")
    }

    internal fun extractDiffField(output: String): String? {
        val obj = runCatching { json.parseToJsonElement(output) as? JsonObject }.getOrNull() ?: return null
        val diffEl = obj["diff"] as? JsonPrimitive ?: return null
        return if (diffEl.isString) diffEl.contentOrNull else null
    }

    private fun summarizeToolOutput(output: String): String {
        val single = sanitizeTerminalText(output.replace(Regex("\\s+"), " ").trim())
        return if (single.length > 180) single.take(180) + "…" else single
    }

    private fun summarizeArgsForApproval(sanitizedArgs: String): String {
        val obj = runCatching { json.parseToJsonElement(sanitizedArgs) as? JsonObject }.getOrNull() ?: return sanitizedArgs
        val cmd = (obj["command"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (!cmd.isNullOrBlank()) return "$ $cmd"
        val patch = (obj["patch"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return if (!patch.isNullOrBlank()) patch else sanitizedArgs
    }

    private fun bannerTip(ready: Boolean): String = if (ready) {
        theme.dim("Tip: type ") + theme.accent("/") + theme.dim(" for commands · ") + theme.accent("/models") + theme.dim(" to switch · ") + theme.accent("Tab") + theme.dim(" autocomplete")
    } else {
        theme.warn("Action: ") + theme.accent("/connect") + theme.subtle(" to add provider/key · ") + theme.accent("/models") + theme.subtle(" to switch · ") + theme.accent("/") + theme.subtle(" menu")
    }

    private fun kvRow(label: String, value: String): String = "${theme.dim(label.padEnd(11))} $value"
    private fun cmdRow(cmd: String, desc: String): String = "  ${theme.accent(cmd.padEnd(22))} ${theme.subtle(desc)}"
    private fun closeOpenStreams() { closeReasoningStream(); closeTextStream() }
    private fun closeTextStream() { if (openTextStream) { console.printlnRaw(); openTextStream = false } }
    private fun closeReasoningStream() { if (openReasoning) { console.printlnRaw(); openReasoning = false } }

    private companion object {
        const val MAX_APPROVAL_ARG_CHARS = 4096
    }
}
