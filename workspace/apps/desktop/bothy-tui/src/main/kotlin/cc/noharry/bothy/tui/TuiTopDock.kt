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
    val parked: Boolean = false,
    val missingResult: Boolean = false,
    val reported: Boolean = false,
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
internal class TuiTopDockRenderer(
    private val theme: TuiTheme,
    private val redactor: TuiRedactor = TuiRedactor(),
) {
    fun collectAgents(swarm: TuiSwarmSnapshot, subagents: List<TuiSubagentRecord>): List<TuiDockAgent> {
        val out = ArrayList<TuiDockAgent>(swarm.members.size + swarm.assignments.size + subagents.size)
        val seenSessions = HashSet<String>()
        for (m in swarm.members) {
            seenSessions += m.sessionId
            val honest = swarm.honestStatusFor(m)
            out += TuiDockAgent(
                id = m.memberId,
                sessionId = m.sessionId,
                label = "@${sanitizeTerminalText(redactor.clean(m.name))}",
                role = m.preset.lowercase(),
                running = honest.tone == HonestAssignmentTone.RUNNING,
                failed = honest.tone == HonestAssignmentTone.FAILED,
                stateLabel = honest.label,
                isSwarm = true,
                parked = honest.tone == HonestAssignmentTone.IDLE && m.state == SwarmMemberStateDto.PARKED,
                missingResult = honest.tone == HonestAssignmentTone.MISSING_RESULT,
                reported = honest.tone == HonestAssignmentTone.REPORTED,
            )
        }
        for (a in swarm.oneShotAssignments()) {
            if (!seenSessions.add(a.childSessionId)) continue
            val honest = swarm.honestStatusForAssignment(a)
            val display = a.label?.takeIf { it.isNotBlank() } ?: a.displayName.ifBlank { a.handle }
            out += TuiDockAgent(
                id = a.assignmentId,
                sessionId = a.childSessionId,
                label = sanitizeTerminalText(redactor.clean(display)),
                role = a.preset.lowercase(),
                running = honest.tone == HonestAssignmentTone.RUNNING,
                failed = honest.tone == HonestAssignmentTone.FAILED,
                stateLabel = honest.label,
                isSwarm = false,
                missingResult = honest.tone == HonestAssignmentTone.MISSING_RESULT,
                reported = honest.tone == HonestAssignmentTone.REPORTED,
            )
        }
        for (sa in subagents) {
            if (!seenSessions.add(sa.childSessionId)) continue
            out += legacyAgent(sa)
        }
        return out
    }

    private fun legacyAgent(sa: TuiSubagentRecord): TuiDockAgent = TuiDockAgent(
        id = sa.childSessionId,
        sessionId = sa.childSessionId,
        label = sanitizeTerminalText(redactor.clean(sa.label)),
        role = "subagent",
        running = sa.isRunning,
        failed = sa.status == "FAILED",
        stateLabel = sa.status.lowercase().replace('_', ' '),
        isSwarm = false,
        missingResult = sa.status == "MISSING_RESULT",
        reported = sa.status == "COMPLETED" || sa.status == "REPORTED",
    )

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
        latestBoardMessage: BoardMessageDto? = null,
        maxRows: Int = (screenHeight - 10).coerceAtLeast(0),
        streamingCompact: Boolean = false,
        inspectedBoardPostCount: Int = 0,
    ): TuiTopDockRender {
        if (swarmPanelOpen || (agents.isEmpty() && todos.isEmpty()) || maxRows < 1) return TuiTopDockRender(emptyList(), emptyList())
        val pad = " ".repeat(leftPad)
        val rows = mutableListOf<String>()
        val hits = mutableListOf<TuiHitZone>()
        val hasAgents = agents.isNotEmpty()
        val hasTodos = todos.isNotEmpty()

        // Ultra-slim 1-row hairline summary while streaming final prose so reading viewport stays huge.
        if (streamingCompact && todoCollapsed && inspectedAgent == null) {
            appendStreamingCompactStrip(rows, hits, agents, todos, cardWidth, pad, leftPad, startRow)
            return TuiTopDockRender(rows, hits)
        }
        if (maxRows < 2) {
            appendStreamingCompactStrip(rows, hits, agents, todos, cardWidth, pad, leftPad, startRow)
            return TuiTopDockRender(rows, hits)
        }

        if (hasAgents) {
            val todoReserve = if (hasTodos && inspectedAgent == null) if (todoCollapsed) 1 else minOf(4, maxRows - 2).coerceAtLeast(1) else 0
            val agentBudget = (maxRows - todoReserve).coerceAtLeast(2)
            appendAgentsSection(rows, hits, agents, inspectedAgent, swarmPanelOpen, cardWidth, pad, leftPad, startRow, latestBoardMessage, hasTodos, inspectedBoardPostCount, agentBudget)
        }
        if (hasTodos && inspectedAgent == null && rows.size < maxRows) {
            appendTodoSection(rows, hits, todos, hasAgents, todoCollapsed, screenHeight, cardWidth, pad, leftPad, startRow, latestBoardMessage, maxRows - rows.size)
        }
        return TuiTopDockRender(rows, hits)
    }

    private fun appendStreamingCompactStrip(
        rows: MutableList<String>,
        hits: MutableList<TuiHitZone>,
        agents: List<TuiDockAgent>,
        todos: List<TuiTodoItem>,
        cardWidth: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
    ) {
        val leftParts = buildList {
            if (agents.isNotEmpty()) add(formatAgentsSummary(agents))
            if (todos.isNotEmpty()) add("Tasks (${todos.count { it.status == "completed" }}/${todos.size})")
        }.joinToString(" · ")
        val rightLabel = when {
            agents.isNotEmpty() && todos.isNotEmpty() -> "Ctrl+T tasks · Ctrl+B board"
            agents.isNotEmpty() -> "Ctrl+B board"
            else -> "Ctrl+T expand"
        }
        val rowIdx = startRow + rows.size
        rows += buildHairlineHeader(pad, cardWidth, leftParts, rightLabel)
        val rightW = TuiTheme.displayWidth(rightLabel)
        val rightEnd = leftPad + cardWidth
        val rightStart = (rightEnd - rightW - 2).coerceAtLeast(leftPad + 2)
        if (agents.isNotEmpty()) {
            hits += TuiHitZone(rowIdx, rightStart, rightEnd, TuiClickAction.ToggleBoard)
        }
        if (todos.isNotEmpty()) {
            val taskEnd = if (agents.isNotEmpty()) (rightStart - 1).coerceAtLeast(leftPad + 2) else rightEnd
            hits += TuiHitZone(rowIdx, leftPad + 1, taskEnd, TuiClickAction.ToggleTodoCollapse)
        }
    }

    private fun formatAgentsSummary(agents: List<TuiDockAgent>): String {
        val runCount = agents.count { it.running }
        val reportedCount = agents.count { it.reported }
        val missingCount = agents.count { it.missingResult }
        val parkedCount = agents.count { it.parked }
        val failedCount = agents.count { it.failed }
        val otherCount = agents.count { !it.running && !it.reported && !it.missingResult && !it.parked && !it.failed }
        val stats = buildList {
            if (runCount > 0) add("$runCount running")
            if (reportedCount > 0) add("$reportedCount reported")
            if (missingCount > 0) add("$missingCount missing result")
            if (parkedCount > 0) add("$parkedCount parked")
            if (failedCount > 0) add("$failedCount failed")
            if (otherCount > 0) add("$otherCount done")
        }.joinToString(" · ")
        return if (stats.isNotEmpty()) "Agents (${agents.size}) · $stats" else "Agents (${agents.size})"
    }

    private fun appendAgentsSection(
        rows: MutableList<String>,
        hits: MutableList<TuiHitZone>,
        agents: List<TuiDockAgent>,
        inspectedAgent: TuiDockAgent?,
        swarmPanelOpen: Boolean,
        cardWidth: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
        latestBoardMessage: BoardMessageDto?,
        hasTodosBelow: Boolean,
        inspectedBoardPostCount: Int,
        rowBudget: Int,
    ) {
        val summary = if (inspectedAgent != null && !swarmPanelOpen) {
            val postTag = if (inspectedBoardPostCount > 0) " · $inspectedBoardPostCount board post${if (inspectedBoardPostCount == 1) "" else "s"}" else ""
            "Viewing ${inspectedAgent.label} (${inspectedAgent.role} · ${inspectedAgent.stateLabel})$postTag"
        } else {
            formatAgentsSummary(agents)
        }
        val rightLabel = when {
            swarmPanelOpen -> "click Main"
            inspectedAgent != null -> "click Main / Esc · Ctrl+B"
            else -> "Ctrl+B board"
        }
        val headerRowIdx = startRow + rows.size
        rows += buildHairlineHeader(pad, cardWidth, summary, rightLabel)
        val rightEnd = leftPad + cardWidth
        val rightStart = (rightEnd - TuiTheme.displayWidth(rightLabel) - 2).coerceAtLeast(leftPad + 2)
        hits += TuiHitZone(headerRowIdx, rightStart, rightEnd, if (swarmPanelOpen) TuiClickAction.SelectMain else TuiClickAction.ToggleBoard)

        val chipMaxRows = if (!hasTodosBelow && latestBoardMessage != null && inspectedAgent == null && rowBudget >= 3) 1 else (rowBudget - 1).coerceIn(1, 2)
        appendAgentChipRows(rows, hits, agents, inspectedAgent, swarmPanelOpen, cardWidth, pad, leftPad, startRow, maxRows = chipMaxRows)
        if (!hasTodosBelow && inspectedAgent == null && !swarmPanelOpen && latestBoardMessage != null && rows.size < rowBudget) {
            val preview = formatBoardPreview(latestBoardMessage, (cardWidth - 2).coerceAtLeast(16))
            rows += pad + " " + theme.dim(preview)
        }
    }

    private fun formatBoardPreview(msg: BoardMessageDto, maxCols: Int): String {
        val who = sanitizeTerminalText(redactor.clean(msg.fromName.ifBlank { msg.fromMemberId }))
        val body = sanitizeTerminalText(redactor.clean(msg.body)).replace(Regex("\\s+"), " ").trim()
        return TuiTheme.truncatePlain("#${msg.seq} @$who: $body", maxCols)
    }

    private fun appendAgentChipRows(
        rows: MutableList<String>,
        hits: MutableList<TuiHitZone>,
        agents: List<TuiDockAgent>,
        inspectedAgent: TuiDockAgent?,
        swarmPanelOpen: Boolean,
        cardWidth: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
        maxRows: Int = 2,
    ) {
        val avail = (cardWidth - 2).coerceAtLeast(16)
        val chips = buildList {
            val mainActive = inspectedAgent == null && !swarmPanelOpen
            add(Triple(formatChip("●", "Main", mainActive, isRunning = false, isFailed = false), mainActive, TuiClickAction.SelectMain as TuiClickAction))
            agents.forEach { ag ->
                val active = inspectedAgent?.sessionId == ag.sessionId && !swarmPanelOpen
                val glyph = when {
                    ag.failed || ag.missingResult -> "!"
                    ag.running -> "●"
                    ag.reported -> "✓"
                    else -> "○"
                }
                val shortLabel = TuiTheme.truncatePlain(ag.label, 18)
                add(Triple(formatChip(glyph, shortLabel, active, ag.running, ag.failed, ag.missingResult), active, TuiClickAction.InspectAgent(ag)))
            }
        }
        val lineBuf = StringBuilder()
        var used = 0
        var rowCount = 0
        val currentRow = { startRow + rows.size }
        for ((styled, _, action) in chips) {
            val w = TuiTheme.visibleWidth(styled)
            val sep = if (used == 0) 0 else 2
            if (used > 0 && used + sep + w > avail) {
                if (rowCount + 1 >= maxRows) break
                rows += pad + " " + lineBuf.toString()
                lineBuf.setLength(0); used = 0; rowCount++
            }
            if (used > 0) { lineBuf.append("  "); used += 2 }
            val hitStart = leftPad + 2 + used
            lineBuf.append(styled)
            hits += TuiHitZone(currentRow(), hitStart, hitStart + w - 1, action)
            used += w
        }
        if (lineBuf.isNotEmpty()) rows += pad + " " + lineBuf.toString()
    }

    private fun formatChip(
        glyph: String,
        label: String,
        selected: Boolean,
        isRunning: Boolean,
        isFailed: Boolean,
        isMissingResult: Boolean = false,
    ): String {
        if (selected) return theme.selectedRow(" $glyph $label ")
        val iconStyled = when {
            isFailed -> theme.err(glyph)
            isMissingResult -> theme.warn(glyph)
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
        cardWidth: Int,
        pad: String,
        leftPad: Int,
        startRow: Int,
        latestBoardMessage: BoardMessageDto?,
        rowBudget: Int,
    ) {
        val done = todos.count { it.status == "completed" }
        val title = "Tasks ($done/${todos.size})"
        if (collapsed || rowBudget <= 1) {
            val rowIdx = startRow + rows.size
            val rowText = buildCompactTaskTickerRow(title, todos, latestBoardMessage, cardWidth)
            rows += pad + rowText
            hits += TuiHitZone(rowIdx, leftPad + 1, leftPad + cardWidth, TuiClickAction.ToggleTodoCollapse)
            return
        }
        val headerRow = startRow + rows.size
        rows += buildHairlineHeader(pad, cardWidth, title, "▾ Ctrl+T collapse")
        hits += TuiHitZone(headerRow, leftPad + 1, leftPad + cardWidth, TuiClickAction.ToggleTodoCollapse)

        val maxItems = minOf(if (screenHeight >= 30) 5 else 3, (rowBudget - 1).coerceAtLeast(1))
        val window = selectTodoWindow(todos, if (todos.size > maxItems && maxItems > 1) maxItems - 1 else maxItems)
        window.forEach { item ->
            val clean = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(item.content)), (cardWidth - 4).coerceAtLeast(12))
            val rendered = when (item.status) {
                "completed" -> "${theme.ok("✓")} ${theme.dim(clean)}"
                "in_progress" -> "${theme.accentBold("▸")} ${theme.bold(clean)}"
                else -> "${theme.dim("○")} ${theme.subtle(clean)}"
            }
            rows += pad + " " + rendered
        }
        val hidden = todos.size - window.size
        if (hidden > 0 && window.size + 2 <= rowBudget) rows += pad + " " + theme.dim("  … +$hidden more (Ctrl+T to fold)")
    }

    private fun buildCompactTaskTickerRow(
        title: String,
        todos: List<TuiTodoItem>,
        latestBoardMessage: BoardMessageDto?,
        cardWidth: Int,
    ): String {
        val current = todos.firstOrNull { it.status == "in_progress" } ?: todos.firstOrNull { it.status == "pending" } ?: todos.last()
        val prefix = when (current.status) { "completed" -> theme.ok("✓"); "in_progress" -> theme.accentBold("▸"); else -> theme.dim("○") }
        val hintPlain = "Ctrl+T expand"
        val hintW = TuiTheme.displayWidth(hintPlain)
        val availLeft = (cardWidth - hintW - 4).coerceAtLeast(16)
        val taskRaw = sanitizeTerminalText(redactor.clean(current.content))
        val titlePrefix = "$title "
        val leftStyled = if (latestBoardMessage != null && availLeft >= 48) {
            val taskCap = (availLeft / 2).coerceAtLeast(18)
            val taskClip = TuiTheme.truncatePlain(taskRaw, (taskCap - titlePrefix.length - 3).coerceAtLeast(10))
            val leftTask = " $prefix ${theme.bold(title)} ${if (current.status == "in_progress") theme.subtle(taskClip) else theme.dim(taskClip)}"
            val rem = (availLeft - TuiTheme.visibleWidth(leftTask) - 3).coerceAtLeast(12)
            val boardClip = formatBoardPreview(latestBoardMessage, rem)
            "$leftTask ${theme.border("·")} ${theme.dim(boardClip)}"
        } else {
            val taskClip = TuiTheme.truncatePlain(taskRaw, (availLeft - titlePrefix.length - 3).coerceAtLeast(10))
            " $prefix ${theme.bold(title)} ${if (current.status == "in_progress") theme.subtle(taskClip) else theme.dim(taskClip)}"
        }
        val gap = (cardWidth - TuiTheme.visibleWidth(leftStyled) - hintW - 1).coerceAtLeast(1)
        return "$leftStyled${" ".repeat(gap)}${theme.dim(hintPlain)} "
    }

    private fun selectTodoWindow(todos: List<TuiTodoItem>, maxVisible: Int): List<TuiTodoItem> {
        if (todos.size <= maxVisible) return todos
        val activeIdx = todos.indexOfFirst { it.status == "in_progress" }.takeIf { it >= 0 }
            ?: todos.indexOfFirst { it.status == "pending" }.takeIf { it >= 0 }
            ?: (todos.size - maxVisible).coerceAtLeast(0)
        val start = (activeIdx - 1).coerceIn(0, (todos.size - maxVisible).coerceAtLeast(0))
        return todos.subList(start, (start + maxVisible).coerceAtMost(todos.size))
    }

    private fun buildHairlineHeader(pad: String, width: Int, leftTitle: String, rightHint: String): String {
        val cleanRight = sanitizeTerminalText(rightHint)
        val rightW = TuiTheme.displayWidth(cleanRight)
        val cleanLeft = TuiTheme.truncatePlain(sanitizeTerminalText(leftTitle), (width - 6).coerceAtLeast(8))
        val leftW = TuiTheme.displayWidth(cleanLeft)
        val showRight = leftW + rightW + 10 <= width
        return buildString {
            append(pad).append(theme.border("── ")).append(theme.bold(cleanLeft))
            if (showRight) {
                val fill = (width - leftW - rightW - 8).coerceAtLeast(1)
                append(theme.border(" " + "─".repeat(fill) + " ")).append(theme.dim(cleanRight)).append(theme.border(" ──"))
            } else {
                val fill = (width - leftW - 4).coerceAtLeast(1)
                append(theme.border(" " + "─".repeat(fill)))
            }
        }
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
        ownMsgs.takeLast(5).map {
            val cleanBody = sanitizeTerminalText(redactor.clean(it.body)).replace(Regex("\\s+"), " ").trim()
            "#${it.seq} ${TuiTheme.truncatePlain(cleanBody, 140)}"
        },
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
