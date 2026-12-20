package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Single live task item rendered in the Grok Build-style pinned top dock. */
internal data class TuiTodoItem(
    val id: String,
    val content: String,
    val status: String, // pending, in_progress, completed
)

/** Unified representation of a clickable child agent (Swarm member or standalone subagent). */
internal data class TuiDockAgent(
    val id: String,
    val sessionId: String,
    val label: String,
    val role: String,
    val running: Boolean,
    val failed: Boolean,
    val stateLabel: String,
    val isSwarm: Boolean,
)

/** Interactive action dispatched on a zero-drag mouse click in [FullScreenTuiApp]. */
internal sealed interface TuiClickAction {
    data object SelectMain : TuiClickAction
    data class InspectAgent(val agent: TuiDockAgent) : TuiClickAction
    data object ToggleBoard : TuiClickAction
    data object ToggleTodoCollapse : TuiClickAction
    data object ToggleDetails : TuiClickAction
}

/** 1-based terminal hit rectangle for clickable TUI controls. */
internal data class TuiHitZone(
    val row: Int,
    val startCol: Int,
    val endCol: Int,
    val action: TuiClickAction,
) {
    fun contains(r: Int, c: Int): Boolean = r == row && c in startCol..endCol
}

internal data class TuiTopDockRender(
    val rows: List<String>,
    val hitZones: List<TuiHitZone>,
)

/** Tracks live checklist items emitted via `update_todo` (and falls back to Swarm board tasks). */
internal class TuiTodoTracker {
    private val json = Json { ignoreUnknownKeys = true }
    private var explicitTodos: List<TuiTodoItem> = emptyList()

    fun updateFromToolArgs(tool: String, rawArgs: String): Boolean {
        if (tool.substringAfterLast("__").lowercase() != "update_todo") return false
        val parsed = parseTodosJson(rawArgs) ?: return false
        explicitTodos = parsed
        return true
    }

    fun updateFromToolCompletion(tool: String, status: String, output: String?, rawArgs: String): Boolean {
        if (tool.substringAfterLast("__").lowercase() != "update_todo") return false
        if (!isSuccessfulTodoCompletion(status, output)) return false
        val parsed = output?.let(::parseTodosJson) ?: parseTodosJson(rawArgs) ?: return false
        explicitTodos = parsed
        return true
    }

    private fun isSuccessfulTodoCompletion(status: String, output: String?): Boolean {
        val norm = status.trim().uppercase()
        if (norm !in setOf("COMPLETED", "OK", "SUCCEEDED")) return false
        val obj = output?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return true
        val okFlag = (obj["ok"] as? JsonPrimitive)?.contentOrNull?.lowercase()
        if (okFlag == "false") return false
        val errField = (obj["error"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return errField.isNullOrBlank()
    }

    fun clear() {
        explicitTodos = emptyList()
    }

    fun activeTodos(boardTasks: List<BoardTaskDto>): List<TuiTodoItem> {
        if (explicitTodos.isNotEmpty()) return explicitTodos
        return boardTasks.map { t ->
            val st = when (t.status.trim().uppercase()) {
                "DONE", "COMPLETED", "CANCELLED" -> "completed"
                "IN_PROGRESS", "BLOCKED" -> "in_progress"
                else -> "pending"
            }
            val owner = t.ownerMemberId?.takeIf { it.isNotBlank() }?.let { " (@$it)" }.orEmpty()
            TuiTodoItem(id = t.taskId, content = "${t.title}$owner", status = st)
        }
    }

    private fun parseTodosJson(rawArgs: String): List<TuiTodoItem>? {
        val obj = runCatching { json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull() ?: return null
        val arr = obj["todos"] as? JsonArray ?: return null
        return arr.mapIndexedNotNull { idx, elem ->
            val item = elem as? JsonObject ?: return@mapIndexedNotNull null
            val content = (item["content"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapIndexedNotNull null
            val rawStatus = (item["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val status = when (rawStatus) {
                "completed", "done" -> "completed"
                "in_progress", "active", "running" -> "in_progress"
                else -> "pending"
            }
            val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "t${idx + 1}"
            TuiTodoItem(id = id, content = content, status = status)
        }
    }
}

/**
 * Renders the Grok Build-style pinned top dock card containing clickable Agents tabs (Main + child
 * agents) and a collapsible live Tasks / Todo checklist, outputting exact 1-based [TuiHitZone]s.
 */
internal class TuiTopDockRenderer(private val theme: TuiTheme) {
    fun collectAgents(swarm: TuiSwarmSnapshot, subagents: List<TuiSubagentRecord>): List<TuiDockAgent> {
        val out = ArrayList<TuiDockAgent>(swarm.members.size + subagents.size)
        val seenSessions = HashSet<String>()
        for (m in swarm.members) {
            seenSessions += m.sessionId
            val running = m.state == SwarmMemberStateDto.RUNNING || m.state == SwarmMemberStateDto.READY || m.state == SwarmMemberStateDto.PARKING
            val failed = m.state == SwarmMemberStateDto.FAILED || m.state == SwarmMemberStateDto.BLOCKED
            out += TuiDockAgent(
                id = m.memberId, sessionId = m.sessionId, label = "@${sanitizeTerminalText(m.name)}",
                role = m.preset.lowercase(), running = running, failed = failed,
                stateLabel = m.state.name.lowercase(), isSwarm = true,
            )
        }
        for (sa in subagents) {
            if (sa.childSessionId in seenSessions) continue
            out += TuiDockAgent(
                id = sa.childSessionId, sessionId = sa.childSessionId, label = sanitizeTerminalText(sa.label),
                role = "subagent", running = sa.isRunning, failed = sa.status == "FAILED",
                stateLabel = sa.status.lowercase(), isSwarm = false,
            )
        }
        return out
    }

    fun render(
        agents: List<TuiDockAgent>,
        todos: List<TuiTodoItem>,
        inspectedAgent: TuiDockAgent?,
        swarmPanelOpen: Boolean,
        todoCollapsed: Boolean,
        width: Int,
        screenHeight: Int,
        cardWidth: Int,
        leftPad: Int,
        startRow: Int,
    ): TuiTopDockRender {
        if (swarmPanelOpen || (agents.isEmpty() && todos.isEmpty())) return TuiTopDockRender(emptyList(), emptyList())
        val inner = (cardWidth - 4).coerceAtLeast(36)
        val pad = " ".repeat(leftPad)
        val rows = mutableListOf<String>()
        val hits = mutableListOf<TuiHitZone>()
        val hasAgents = agents.isNotEmpty()
        val hasTodos = todos.isNotEmpty()
        val compactTodos = todoCollapsed || screenHeight < 18

        if (hasAgents) {
            appendAgentsSection(rows, hits, agents, inspectedAgent, swarmPanelOpen, inner, pad, leftPad, startRow)
        }
        if (hasTodos) {
            appendTodoSection(rows, hits, todos, hasAgents, compactTodos, screenHeight, inner, pad, leftPad, startRow)
        }
        rows += pad + theme.border("╰" + "─".repeat(inner + 2) + "╯")
        rows += "" // clean breathing row separating pinned dock from transcript
        return TuiTopDockRender(rows, hits)
    }

    private fun appendAgentsSection(
        rows: MutableList<String>,
        hits: MutableList<TuiHitZone>,
        agents: List<TuiDockAgent>,
        inspectedAgent: TuiDockAgent?,
        swarmPanelOpen: Boolean,
        inner: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
    ) {
        val runCount = agents.count { it.running }
        val summary = if (runCount > 0) "Agents (${agents.size}) · $runCount active" else "Agents (${agents.size})"
        val rightLabel = if (swarmPanelOpen) "click Main" else "Tab board"
        val headerRowIdx = startRow + rows.size
        rows += buildSectionBorder(pad, inner, summary, rightLabel, isTop = true)
        val rightEnd = leftPad + inner + 2
        val rightStart = (rightEnd - TuiTheme.displayWidth(rightLabel) - 1).coerceAtLeast(leftPad + 2)
        hits += TuiHitZone(headerRowIdx, rightStart, rightEnd, if (swarmPanelOpen) TuiClickAction.SelectMain else TuiClickAction.ToggleBoard)

        appendAgentChipRows(rows, hits, agents, inspectedAgent, swarmPanelOpen, inner, pad, leftPad, startRow)
        if (inspectedAgent != null && !swarmPanelOpen) {
            val viewText = TuiTheme.truncatePlain(
                "Viewing ${inspectedAgent.label} (${inspectedAgent.role} · ${inspectedAgent.stateLabel}) · click Main or Esc",
                inner,
            )
            rows += framedLine(pad, inner, theme.dim(viewText))
        }
    }

    private fun appendAgentChipRows(
        rows: MutableList<String>,
        hits: MutableList<TuiHitZone>,
        agents: List<TuiDockAgent>,
        inspectedAgent: TuiDockAgent?,
        swarmPanelOpen: Boolean,
        inner: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
    ) {
        val chips = buildList {
            val mainActive = inspectedAgent == null && !swarmPanelOpen
            add(Triple(formatChip("●", "Main", mainActive, isRunning = false, isFailed = false), mainActive, TuiClickAction.SelectMain as TuiClickAction))
            agents.forEach { ag ->
                val active = inspectedAgent?.sessionId == ag.sessionId && !swarmPanelOpen
                val glyph = when { ag.failed -> "✗"; ag.running -> "●"; else -> "✓" }
                val shortLabel = TuiTheme.truncatePlain(ag.label, 18)
                add(Triple(formatChip(glyph, shortLabel, active, ag.running, ag.failed), active, TuiClickAction.InspectAgent(ag)))
            }
        }
        val lineBuf = StringBuilder()
        var used = 0
        var rowCount = 0
        val currentRow = { startRow + rows.size }
        for ((styled, _, action) in chips) {
            val w = TuiTheme.visibleWidth(styled)
            val sep = if (used == 0) 0 else 2
            if (used > 0 && used + sep + w > inner) {
                if (rowCount >= 1) break
                rows += framedLine(pad, inner, lineBuf.toString())
                lineBuf.setLength(0); used = 0; rowCount++
            }
            if (used > 0) { lineBuf.append("  "); used += 2 }
            val hitStart = leftPad + 3 + used
            lineBuf.append(styled)
            hits += TuiHitZone(currentRow(), hitStart, hitStart + w - 1, action)
            used += w
        }
        if (lineBuf.isNotEmpty()) rows += framedLine(pad, inner, lineBuf.toString())
    }

    private fun formatChip(glyph: String, label: String, selected: Boolean, isRunning: Boolean, isFailed: Boolean): String {
        if (selected) return theme.selectedRow(" $glyph $label ")
        val iconStyled = when {
            isFailed -> theme.err(glyph)
            isRunning -> theme.accent(glyph)
            glyph == "●" -> theme.dim(glyph)
            else -> theme.ok(glyph)
        }
        return "$iconStyled ${theme.subtle(label)}"
    }

    private fun appendTodoSection(
        rows: MutableList<String>,
        hits: MutableList<TuiHitZone>,
        todos: List<TuiTodoItem>,
        hasAgentsAbove: Boolean,
        collapsed: Boolean,
        screenHeight: Int,
        inner: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
    ) {
        val done = todos.count { it.status == "completed" }
        val title = "Tasks ($done/${todos.size})"
        val rightLabel = if (collapsed) "▸ click expand" else "▾ click collapse"
        val headerRow = startRow + rows.size
        rows += buildSectionBorder(pad, inner, title, rightLabel, isTop = !hasAgentsAbove)
        hits += TuiHitZone(headerRow, leftPad + 1, leftPad + inner + 4, TuiClickAction.ToggleTodoCollapse)

        if (collapsed) {
            val current = todos.firstOrNull { it.status == "in_progress" } ?: todos.firstOrNull { it.status == "pending" } ?: todos.last()
            val prefix = when (current.status) { "completed" -> theme.ok("✓"); "in_progress" -> theme.accentBold("▸"); else -> theme.dim("○") }
            val text = TuiTheme.truncatePlain(sanitizeTerminalText(current.content), (inner - 4).coerceAtLeast(12))
            rows += framedLine(pad, inner, "$prefix ${if (current.status == "in_progress") theme.subtle(text) else theme.dim(text)}")
            return
        }
        val maxVisible = if (screenHeight >= 30) 5 else 3
        val window = selectTodoWindow(todos, maxVisible)
        window.forEach { item ->
            val clean = TuiTheme.truncatePlain(sanitizeTerminalText(item.content), (inner - 3).coerceAtLeast(12))
            val rendered = when (item.status) {
                "completed" -> "${theme.ok("✓")} ${theme.dim(clean)}"
                "in_progress" -> "${theme.accentBold("▸")} ${theme.bold(clean)}"
                else -> "${theme.dim("○")} ${theme.subtle(clean)}"
            }
            rows += framedLine(pad, inner, rendered)
        }
        val hidden = todos.size - window.size
        if (hidden > 0) rows += framedLine(pad, inner, theme.dim("  … +$hidden more (click header to fold)"))
    }

    private fun selectTodoWindow(todos: List<TuiTodoItem>, maxVisible: Int): List<TuiTodoItem> {
        if (todos.size <= maxVisible) return todos
        val activeIdx = todos.indexOfFirst { it.status == "in_progress" }.takeIf { it >= 0 }
            ?: todos.indexOfFirst { it.status == "pending" }.takeIf { it >= 0 }
            ?: (todos.size - maxVisible).coerceAtLeast(0)
        val start = (activeIdx - 1).coerceIn(0, (todos.size - maxVisible).coerceAtLeast(0))
        return todos.subList(start, (start + maxVisible).coerceAtMost(todos.size))
    }

    private fun buildSectionBorder(pad: String, inner: Int, leftTitle: String, rightHint: String, isTop: Boolean): String {
        val leftCorner = if (isTop) "╭─ " else "├─ "
        val rightCorner = if (isTop) " ─╮" else " ─┤"
        val cleanLeft = sanitizeTerminalText(leftTitle)
        val cleanRight = sanitizeTerminalText(rightHint)
        val leftW = TuiTheme.displayWidth(cleanLeft)
        val rightW = TuiTheme.displayWidth(cleanRight)
        val showRight = leftW + rightW + 5 <= inner
        val fill = if (showRight) (inner - leftW - rightW - 2).coerceAtLeast(1) else (inner - leftW).coerceAtLeast(1)
        return buildString {
            append(pad).append(theme.border(leftCorner)).append(theme.bold(cleanLeft))
            append(theme.border(" " + "─".repeat(fill)))
            if (showRight) append(" ").append(theme.dim(cleanRight))
            append(theme.border(rightCorner))
        }
    }

    private fun framedLine(pad: String, inner: Int, content: String): String {
        val vis = TuiTheme.visibleWidth(content)
        val clipped = if (vis > inner) TuiTheme.truncatePlain(TuiTheme.stripAnsi(content), inner) else content
        val rightPad = (inner - TuiTheme.visibleWidth(clipped)).coerceAtLeast(0)
        return pad + theme.border("│ ") + clipped + " ".repeat(rightPad) + theme.border(" │")
    }
}

/** Projects a child session's persisted items + swarm board posts into [TranscriptEntry] items for inspection. */
internal fun projectInspectedAgentEntries(
    agent: TuiDockAgent,
    items: List<SessionItemDto>,
    boardMessages: List<BoardMessageDto>,
    chrome: FullScreenChrome,
    redactor: TuiRedactor,
): List<TranscriptEntry> {
    val out = mutableListOf<TranscriptEntry>()
    val toolsById = LinkedHashMap<String, TranscriptEntry.ToolBlock>()
    items.forEach { appendProjectedItem(it, out, toolsById, chrome, redactor) }
    buildInspectedBoardCard(agent, boardMessages, redactor)?.let { out += it }
    return out
}

internal fun projectInspectedSessionItems(
    items: List<SessionItemDto>,
    chrome: FullScreenChrome,
    redactor: TuiRedactor,
): MutableList<TranscriptEntry> {
    val out = mutableListOf<TranscriptEntry>()
    val toolsById = LinkedHashMap<String, TranscriptEntry.ToolBlock>()
    items.forEach { appendProjectedItem(it, out, toolsById, chrome, redactor) }
    return out
}

internal fun buildInspectedBoardCard(
    agent: TuiDockAgent,
    boardMessages: List<BoardMessageDto>,
    redactor: TuiRedactor,
): TranscriptEntry.InfoCard? {
    if (!agent.isSwarm) return null
    val ownMsgs = boardMessages.filter { it.fromMemberId == agent.id || "@${it.fromName}".equals(agent.label, ignoreCase = true) }
    if (ownMsgs.isEmpty()) return null
    return TranscriptEntry.InfoCard(
        "Board Posts (${ownMsgs.size})",
        ownMsgs.takeLast(5).map { "#${it.seq} ${redactor.clean(it.body.replace(Regex("\\s+"), " ").take(140))}" },
    )
}

private fun appendProjectedItem(
    item: SessionItemDto,
    out: MutableList<TranscriptEntry>,
    toolsById: MutableMap<String, TranscriptEntry.ToolBlock>,
    chrome: FullScreenChrome,
    redactor: TuiRedactor,
) {
    when (item.kind) {
        "user_message", "user_steer" -> item.text?.takeIf { it.isNotBlank() }?.let { out += TranscriptEntry.UserMessage(redactor.clean(it)) }
        "reasoning" -> item.text?.takeIf { it.isNotBlank() }?.let {
            out += TranscriptEntry.AssistantBlock(item.itemId, completed = true, reasoningCompleted = true).apply { reasoning.append(redactor.clean(it)) }
        }
        "agent_message", "assistant_message" -> item.text?.takeIf { it.isNotBlank() }?.let {
            out += TranscriptEntry.AssistantBlock(item.itemId, completed = true, reasoningCompleted = true).apply { text.append(redactor.clean(it)) }
        }
        "tool_call" -> {
            val name = item.tool ?: "tool"
            val cleanOut = item.output?.let(redactor::clean)
            val tb = TranscriptEntry.ToolBlock(
                itemId = item.itemId,
                tool = name,
                argsPreview = chrome.compactToolArgs(name, redactor.clean(item.argumentsJson.orEmpty())),
                status = item.status.uppercase().ifBlank { "COMPLETED" },
                finalOutput = cleanOut,
                diff = cleanOut?.let(chrome::extractDiffField),
            )
            toolsById[item.itemId] = tb; out += tb
        }
        "file_change" -> item.text?.takeIf { it.isNotBlank() }?.let { out += TranscriptEntry.FileChange(redactor.clean(it), added = 0, removed = 0) }
        "notice" -> item.text?.takeIf { it.isNotBlank() }?.let { out += TranscriptEntry.Notice(redactor.clean(it), NoticeKind.INFO) }
    }
}
