package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.AssignmentDto
import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.SwarmMemberDto
import cc.noharry.bothy.desktop.protocol.WorktreeDiffResult
import cc.noharry.bothy.desktop.protocol.WorktreeSummaryDto

/**
 * Antigravity-style live Swarm Board panel renderer for Bothy's full-screen and line-mode TUIs.
 * Renders the roster header strip (member, preset, honest assignment status, worktree branch),
 * one-shot subagent assignments, structured task cards, and ordered board message feed.
 */
internal class FullScreenSwarmPanel(
    private val theme: TuiTheme,
    private val redactor: TuiRedactor,
) {
    fun renderLines(
        snapshot: TuiSwarmSnapshot,
        contentWidth: Int,
        subagents: List<TuiSubagentRecord> = emptyList(),
        warningBanner: String? = null,
    ): List<String> {
        val w = contentWidth.coerceAtLeast(40)
        val oneShots = snapshot.oneShotAssignments()
        return buildList {
            add(renderTitleRow(snapshot, subagents, oneShots, w))
            add(theme.border("─".repeat(w)))
            warningBanner?.trim()?.takeIf { it.isNotEmpty() }?.let { warn ->
                val clipped = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(warn)), (w - 4).coerceAtLeast(16))
                add("  ${theme.warn("! $clipped")}")
                add("")
            }
            if (subagents.isNotEmpty() || oneShots.isNotEmpty() || snapshot.members.isEmpty()) {
                addAll(renderSubagentsSection(snapshot, subagents, oneShots, w))
                add("")
            }
            addAll(renderRosterSection(snapshot, w))
            add("")
            addAll(renderTasksSection(snapshot.tasks, w))
            add("")
            addAll(renderMessagesSection(snapshot.messages, w))
        }
    }

    fun renderSummaryCardLines(snapshot: TuiSwarmSnapshot, contentWidth: Int = 72): List<String> {
        val w = contentWidth.coerceAtLeast(40)
        val oneShots = snapshot.oneShotAssignments()
        return buildList {
            val statusTag = if (snapshot.stalled) " ${theme.err("[STALLED]")}" else ""
            val missingTag = if (snapshot.missingResultCount > 0) " · ${theme.warn("${snapshot.missingResultCount} missing result")}" else ""
            val reportedTag = if (snapshot.reportedCount > 0) " · ${snapshot.reportedCount} reported" else ""
            val subTag = if (oneShots.isNotEmpty()) " · ${oneShots.size} subagent${if (oneShots.size == 1) "" else "s"}" else ""
            add("${theme.bold("Swarm")} head #${snapshot.headSeq} · ${snapshot.runningCount} running$reportedTag · ${snapshot.parkedCount} parked$missingTag · ${snapshot.members.size} total$subTag$statusTag")
            if (oneShots.isNotEmpty()) {
                add(theme.dim("Subagents (${oneShots.size}):"))
                oneShots.forEach { add(formatOneShotRow(snapshot, it, w)) }
            }
            if (snapshot.members.isEmpty()) {
                add(theme.dim("No active swarm members in this session."))
            } else {
                snapshot.members.forEach { add(formatMemberRow(snapshot, it, snapshot.branchFor(it), w)) }
            }
            if (snapshot.tasks.isNotEmpty()) {
                add(theme.dim("Tasks (${snapshot.tasks.size}):"))
                snapshot.tasks.take(8).forEach { add(formatTaskRow(it, w)) }
            }
            if (snapshot.messages.isNotEmpty()) {
                add(theme.dim("Recent Messages (${snapshot.messages.size}):"))
                snapshot.messages.takeLast(8).forEach { addAll(formatMessageRows(it, w)) }
            }
        }
    }

    private fun formatOneShotRow(snapshot: TuiSwarmSnapshot, assign: AssignmentDto, width: Int): String {
        val honest = snapshot.honestStatusForAssignment(assign)
        val badge = styleHonestBadge(honest)
        val name = theme.bold(sanitizeTerminalText(redactor.clean(assign.label?.ifBlank { null } ?: assign.displayName.ifBlank { assign.handle })))
        val preset = theme.dim("[${sanitizeTerminalText(assign.preset.uppercase())}]")
        val detail = honest.detail?.takeIf { it.isNotBlank() }?.let {
            val clean = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(it)), 34)
            if (honest.tone == HonestAssignmentTone.MISSING_RESULT) " ${theme.warn(clean)}" else " ${theme.err(clean)}"
        }.orEmpty()
        val id = theme.dim(sanitizeTerminalText(assign.childSessionId.take(8)))
        val raw = "  $badge $name $preset  $id$detail"
        return if (TuiTheme.visibleWidth(raw) <= width) raw else TuiTheme.truncatePlain(TuiTheme.stripAnsi(raw), width)
    }

    private fun renderTitleRow(
        snapshot: TuiSwarmSnapshot,
        subagents: List<TuiSubagentRecord>,
        oneShots: List<AssignmentDto>,
        width: Int,
    ): String {
        val stallPill = if (snapshot.stalled) " ${theme.err("[STALLED]")}" else ""
        val oneShotIds = oneShots.mapTo(HashSet()) { it.childSessionId }
        val legacyOnly = subagents.filter { it.childSessionId !in oneShotIds }
        val activeOneShots = oneShots.count { snapshot.honestStatusForAssignment(it).tone == HonestAssignmentTone.RUNNING }
        val activeSubs = activeOneShots + legacyOnly.count { it.isRunning }
        val totalSubs = oneShots.size + legacyOnly.size
        val missingPart = if (snapshot.missingResultCount > 0) " · ${snapshot.missingResultCount} missing" else ""
        val stats = "${activeSubs + snapshot.runningCount} running$missingPart · $totalSubs subagents · ${snapshot.members.size} swarm"
        val left = "${theme.brand("◆ Agents & Swarm Board")}  ${theme.dim(stats)}$stallPill"
        val hint = theme.dim("Tab / esc back · @worker <msg>")
        val gap = (width - TuiTheme.visibleWidth(left) - TuiTheme.visibleWidth(hint)).coerceAtLeast(1)
        return if (TuiTheme.visibleWidth(left) + TuiTheme.visibleWidth(hint) + 1 <= width) {
            left + " ".repeat(gap) + hint
        } else {
            left
        }
    }

    private fun renderSubagentsSection(
        snapshot: TuiSwarmSnapshot,
        subagents: List<TuiSubagentRecord>,
        oneShots: List<AssignmentDto>,
        width: Int,
    ): List<String> = buildList {
        val oneShotIds = oneShots.mapTo(HashSet()) { it.childSessionId }
        val legacyOnly = subagents.filter { it.childSessionId !in oneShotIds }
        val total = oneShots.size + legacyOnly.size
        add("${theme.bold("Subagents")} ${theme.dim("($total)")}")
        if (total == 0) {
            add(theme.dim("  No subagents spawned in this session yet."))
            return@buildList
        }
        oneShots.forEach { assign ->
            val honest = snapshot.honestStatusForAssignment(assign)
            val badge = styleHonestBadge(honest)
            val name = theme.bold(sanitizeTerminalText(redactor.clean(assign.label?.ifBlank { null } ?: assign.displayName.ifBlank { assign.handle })))
            val preset = theme.dim("[${sanitizeTerminalText(assign.preset.uppercase())}]")
            val detail = honest.detail?.takeIf { it.isNotBlank() }?.let {
                val clean = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(it)), 34)
                if (honest.tone == HonestAssignmentTone.MISSING_RESULT) " ${theme.warn(clean)}" else " ${theme.err(clean)}"
            }.orEmpty()
            val id = theme.dim(sanitizeTerminalText(assign.childSessionId.take(8)))
            val raw = "  $badge $name $preset  $id$detail"
            add(if (TuiTheme.visibleWidth(raw) <= width) raw else TuiTheme.truncatePlain(TuiTheme.stripAnsi(raw), width))
        }
        legacyOnly.forEach { sa ->
            val badge = when (sa.status) {
                "RUNNING" -> theme.accent("[RUNNING]")
                "MISSING_RESULT" -> theme.warn("[MISSING RESULT]")
                "FAILED" -> theme.err("[FAILED]")
                "INTERRUPTED" -> theme.warn("[INTERRUPTED]")
                "CANCELLED" -> theme.dim("[CANCELLED]")
                else -> theme.ok("[REPORTED]")
            }
            val dur = String.format(java.util.Locale.US, "%.1fs", sa.durationSecs())
            val label = theme.bold(sanitizeTerminalText(redactor.clean(sa.label)))
            val id = theme.dim(sanitizeTerminalText(sa.childSessionId.take(8)))
            val raw = "  $badge $label  ${theme.dim(dur)}  $id"
            add(if (TuiTheme.visibleWidth(raw) <= width) raw else TuiTheme.truncatePlain(TuiTheme.stripAnsi(raw), width))
        }
    }

    private fun renderRosterSection(snapshot: TuiSwarmSnapshot, width: Int): List<String> = buildList {
        add("${theme.bold("Roster")} ${theme.dim("(${snapshot.members.size})")}")
        if (snapshot.members.isEmpty()) {
            add(theme.dim("  No swarm members registered yet. Run /swarm <task> or /swarm post <msg>."))
            return@buildList
        }
        snapshot.members.forEach { member -> add(formatMemberRow(snapshot, member, snapshot.branchFor(member), width)) }
    }

    private fun renderTasksSection(tasks: List<BoardTaskDto>, width: Int): List<String> = buildList {
        add("${theme.bold("Tasks")} ${theme.dim("(${tasks.size})")}")
        if (tasks.isEmpty()) {
            add(theme.dim("  No board tasks."))
            return@buildList
        }
        tasks.forEach { task -> add(formatTaskRow(task, width)) }
    }

    private fun renderMessagesSection(messages: List<BoardMessageDto>, width: Int): List<String> = buildList {
        add("${theme.bold("Board Feed")} ${theme.dim("(${messages.size})")}")
        if (messages.isEmpty()) {
            add(theme.dim("  No messages posted yet. Send one with: @worker <msg> or /swarm post <msg>"))
            return@buildList
        }
        messages.forEach { msg -> addAll(formatMessageRows(msg, width)) }
    }

    private fun formatMemberRow(snapshot: TuiSwarmSnapshot, member: SwarmMemberDto, branch: String?, width: Int): String {
        val honest = snapshot.honestStatusFor(member)
        val stateBadge = styleHonestBadge(honest)
        val name = theme.accentBold("@${sanitizeTerminalText(redactor.clean(member.name))}")
        val preset = theme.dim("[${sanitizeTerminalText(redactor.clean(member.preset.uppercase()))}]")
        val branchPart = branch?.takeIf { it.isNotBlank() }?.let { " ${theme.subtle("⎇ ${sanitizeTerminalText(redactor.clean(it))}")}" }.orEmpty()
        val detailText = honest.detail ?: member.lastError
        val detailPart = detailText?.takeIf { it.isNotBlank() }?.let {
            val clipped = TuiTheme.truncatePlain(sanitizeTerminalText(redactor.clean(it)), 36)
            when (honest.tone) {
                HonestAssignmentTone.MISSING_RESULT, HonestAssignmentTone.INTERRUPTED -> " ${theme.warn(clipped)}"
                HonestAssignmentTone.CANCELLED -> " ${theme.dim(clipped)}"
                else -> " ${theme.err(clipped)}"
            }
        }.orEmpty()
        val raw = "  $stateBadge $name $preset$branchPart$detailPart"
        return if (TuiTheme.visibleWidth(raw) <= width) raw else TuiTheme.truncatePlain(TuiTheme.stripAnsi(raw), width)
    }

    private fun formatTaskRow(task: BoardTaskDto, width: Int): String {
        val statusTag = styleTaskStatus(task.status)
        val owner = task.ownerMemberId?.takeIf { it.isNotBlank() }?.let { " ${theme.accent("@${sanitizeTerminalText(redactor.clean(it))}")}" }.orEmpty()
        val title = sanitizeTerminalText(redactor.clean(task.title))
        val summary = task.summary?.takeIf { it.isNotBlank() }?.let { " — ${theme.dim(sanitizeTerminalText(redactor.clean(it)))}" }.orEmpty()
        val line = "  $statusTag ${theme.bold(sanitizeTerminalText(redactor.clean(task.taskId)))}$owner $title$summary"
        return if (TuiTheme.visibleWidth(line) <= width) line else TuiTheme.truncatePlain(TuiTheme.stripAnsi(line), width)
    }

    private fun formatMessageRows(msg: BoardMessageDto, width: Int): List<String> {
        val from = sanitizeTerminalText(redactor.clean(msg.fromName.ifBlank { msg.fromMemberId }))
        val targetTag = formatMessageTargets(msg)
        val header = "  ${theme.dim("#${msg.seq}")} ${theme.accent("@$from")}$targetTag:"
        val cleanBody = sanitizeTerminalText(redactor.clean(msg.body)).replace('\n', ' ').trim()
        val bodyWidth = (width - 4).coerceAtLeast(24)
        val single = "$header $cleanBody"
        if (TuiTheme.visibleWidth(single) <= width) return listOf(single)
        val wrapped = wrapPlain(cleanBody, bodyWidth).map { "    $it" }
        return listOf(header) + wrapped
    }

    private fun wrapPlain(text: String, maxCols: Int): List<String> {
        if (text.isBlank()) return emptyList()
        val limit = maxCols.coerceAtLeast(12)
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in text.split(Regex("\\s+"))) {
            if (word.isEmpty()) continue
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (TuiTheme.displayWidth(candidate) <= limit) {
                current = StringBuilder(candidate)
            } else {
                if (current.isNotEmpty()) lines += current.toString()
                current = StringBuilder(if (TuiTheme.displayWidth(word) <= limit) word else TuiTheme.truncatePlain(word, limit))
            }
        }
        if (current.isNotEmpty()) lines += current.toString()
        return lines
    }

    private fun formatMessageTargets(msg: BoardMessageDto): String = when {
        !msg.directedTo.isNullOrBlank() -> " ${theme.warn("-> [direct @${sanitizeTerminalText(redactor.clean(msg.directedTo!!))}]")}"
        msg.broadcastAll -> " ${theme.subtle("-> @all")}"
        msg.mentions.isNotEmpty() -> {
            val formatted = msg.mentions.joinToString(", ") { "@${sanitizeTerminalText(redactor.clean(it))}" }
            " ${theme.subtle("-> $formatted")}"
        }
        else -> ""
    }

    private fun styleHonestBadge(honest: HonestStatusDisplay): String = when (honest.tone) {
        HonestAssignmentTone.RUNNING -> theme.accent("[${honest.badge}]")
        HonestAssignmentTone.REPORTED -> theme.ok("[${honest.badge}]")
        HonestAssignmentTone.MISSING_RESULT, HonestAssignmentTone.INTERRUPTED -> theme.warn("[${honest.badge}]")
        HonestAssignmentTone.FAILED -> theme.err("[${honest.badge}]")
        HonestAssignmentTone.CANCELLED -> theme.dim("[${honest.badge}]")
        HonestAssignmentTone.IDLE -> if (honest.badge == "PARKED") theme.ok("[PARKED]") else theme.dim("[${honest.badge}]")
    }

    private fun styleTaskStatus(status: String): String = when (status.trim().uppercase()) {
        "DONE", "COMPLETED" -> theme.ok("[DONE]")
        "IN_PROGRESS" -> theme.accent("[IN_PROGRESS]")
        "BLOCKED" -> theme.err("[BLOCKED]")
        "CANCELLED" -> theme.dim("[CANCELLED]")
        else -> theme.warn("[OPEN]")
    }

    fun formatWorktreeListLines(worktrees: List<WorktreeSummaryDto>): List<String> {
        if (worktrees.isEmpty()) return listOf(theme.dim("No managed git worktrees active."))
        return worktrees.map { wt ->
            val dirtyTag = if (wt.dirty) theme.warn("[DIRTY:${wt.changedFiles.size}]") else theme.ok("[CLEAN]")
            val branch = redactor.clean(wt.branch?.takeIf { it.isNotBlank() } ?: "detached@${wt.baseSha.take(7)}")
            val stateTag = theme.dim("[${sanitizeTerminalText(wt.state)}]")
            "${theme.accent(sanitizeTerminalText(redactor.clean(wt.workspaceId)))} $dirtyTag $stateTag ${theme.subtle("⎇ ${sanitizeTerminalText(branch)}")} ${theme.dim("(${sanitizeTerminalText(redactor.clean(wt.memberId))} · ${sanitizeTerminalText(redactor.clean(wt.role))})")}"
        }
    }

    fun formatWorktreeDiffLines(diff: WorktreeDiffResult): List<String> = buildList {
        if (!diff.ok) {
            add(theme.err(sanitizeTerminalText(redactor.clean(diff.message.ifBlank { "Worktree diff unavailable." }))))
            return@buildList
        }
        val branch = diff.branch?.takeIf { it.isNotBlank() } ?: "detached@${diff.baseSha.take(7)}"
        add("${theme.bold(sanitizeTerminalText(diff.workspaceId))} · ${theme.subtle("⎇ ${sanitizeTerminalText(branch)}")} · ${diff.changedFiles.size} file(s)")
        if (diff.changedFiles.isNotEmpty()) {
            add(theme.dim("Changed: ${diff.changedFiles.joinToString(", ") { sanitizeTerminalText(it) }}"))
        }
        val body = redactor.clean(diff.diff).trimEnd()
        if (body.isEmpty()) {
            add(theme.dim("(no diff against base ${diff.baseSha.take(7)})"))
        } else {
            body.lineSequence().take(60).forEach { line ->
                val clean = sanitizeTerminalText(line)
                val styled = when {
                    clean.startsWith("+") && !clean.startsWith("+++") -> theme.ok(clean)
                    clean.startsWith("-") && !clean.startsWith("---") -> theme.err(clean)
                    clean.startsWith("@@") -> theme.accent(clean)
                    else -> theme.dim(clean)
                }
                add(styled)
            }
            if (diff.truncated) add(theme.warn("… diff truncated by server limit"))
        }
    }
}
