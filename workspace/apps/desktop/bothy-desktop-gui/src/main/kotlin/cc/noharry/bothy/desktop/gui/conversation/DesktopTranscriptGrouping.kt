package cc.noharry.bothy.desktop.gui.conversation

import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.RuntimePhaseItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.protocol.UnknownConversationItem

/** Grouped transcript entry rendered inside [DesktopConversationPane]. */
internal sealed interface DesktopTranscriptEntry {
    val key: String

    data class Single(val item: ConversationItem) : DesktopTranscriptEntry {
        override val key: String = "item:${item.id}"
    }

    data class ActivityCluster(
        val id: String,
        val steps: List<ConversationItem>,
    ) : DesktopTranscriptEntry {
        override val key: String = "cluster:$id"
        val isRunning: Boolean
            get() = steps.any { it is ToolCallItem && it.status == ToolCallStatus.RUNNING }
        val failedCount: Int
            get() = steps.count { it is ToolCallItem && it.status == ToolCallStatus.FAILED }
    }
}

/** Human-readable single-line summary for a collapsed [DesktopTranscriptEntry.ActivityCluster]. */
internal data class ActivityClusterSummary(
    val label: String,
    val durationLabel: String?,
    val isRunning: Boolean,
    val hasFailed: Boolean,
)

/**
 * Projects raw [ConversationItem]s into frontier-agent grouped entries:
 * - Hides internal runtime/phase/status plumbing noise from the main chat canvas.
 * - Collapses consecutive [ToolCallItem] and [TranscriptRole.THINKING] steps into one
 *   quiet collapsible [DesktopTranscriptEntry.ActivityCluster].
 */
internal fun groupDesktopTranscriptEntries(items: List<ConversationItem>): List<DesktopTranscriptEntry> {
    val result = ArrayList<DesktopTranscriptEntry>(items.size)
    val pendingSteps = mutableListOf<ConversationItem>()

    fun flushCluster() {
        if (pendingSteps.isEmpty()) return
        val firstId = pendingSteps.first().id
        result += DesktopTranscriptEntry.ActivityCluster(
            id = firstId.toString(),
            steps = pendingSteps.toList(),
        )
        pendingSteps.clear()
    }

    for (item in items) {
        when {
            isHiddenRuntimePlumbing(item) -> Unit
            isClusterStep(item) -> pendingSteps += item
            else -> {
                flushCluster()
                result += DesktopTranscriptEntry.Single(item)
            }
        }
    }
    flushCluster()
    return result
}

/** Whether the bottommost grouped entry is already an actively running cluster. */
internal fun hasBottomRunningCluster(items: List<ConversationItem>): Boolean {
    val last = groupDesktopTranscriptEntries(items).lastOrNull()
    return last is DesktopTranscriptEntry.ActivityCluster && last.isRunning
}

private fun isHiddenRuntimePlumbing(item: ConversationItem): Boolean = when (item) {
    is RuntimePhaseItem, is UnknownConversationItem -> true
    is MessageItem -> item.role == TranscriptRole.RUNTIME || item.role == TranscriptRole.STATUS
    else -> false
}

private fun isClusterStep(item: ConversationItem): Boolean = when (item) {
    is ToolCallItem -> true
    is MessageItem -> item.role == TranscriptRole.THINKING
    else -> false
}

/** Builds an Antigravity/Codex-style concise single-line label for an [DesktopTranscriptEntry.ActivityCluster]. */
internal fun summarizeActivityCluster(
    steps: List<ConversationItem>,
    isZh: Boolean,
    turnStillRunning: Boolean = false,
): ActivityClusterSummary {
    val tools = steps.filterIsInstance<ToolCallItem>()
    val runningTool = if (turnStillRunning) tools.lastOrNull { it.status == ToolCallStatus.RUNNING } else null
    val failedCount = tools.count { it.status == ToolCallStatus.FAILED }
    val duration = computeClusterDurationLabel(tools)
    val active = turnStillRunning
    val label = when {
        runningTool != null -> formatRunningClusterLabel(runningTool, tools.size, isZh)
        turnStillRunning -> formatBetweenToolsLabel(tools, isZh)
        tools.isEmpty() -> if (isZh) "已思考" else "Thought"
        else -> formatCompletedClusterLabel(tools, failedCount, isZh)
    }
    return ActivityClusterSummary(
        label = label,
        durationLabel = if (!active) duration else null,
        isRunning = active,
        hasFailed = failedCount > 0,
    )
}

private fun formatBetweenToolsLabel(tools: List<ToolCallItem>, isZh: Boolean): String {
    if (tools.isEmpty()) return if (isZh) "思考中…" else "Thinking…"
    val counts = countToolCategories(tools)
    val parts = buildCategoryPhrases(counts, isZh)
    return if (parts.isNotEmpty()) {
        if (isZh) "思考中（已${parts.joinToString("、")}）…" else "Thinking (${parts.joinToString(", ")})…"
    } else {
        if (isZh) "思考中（已执行 ${tools.size} 步）…" else "Thinking (${tools.size} steps)…"
    }
}

private fun formatRunningClusterLabel(
    runningTool: ToolCallItem,
    totalTools: Int,
    isZh: Boolean,
): String {
    val summary = extractToolCallSummary(runningTool.toolName, runningTool.argumentsJson)
    val base = formatToolCallCollapsedLabel(runningTool.toolName, summary, isRunning = true, isZh = isZh)
    if (totalTools <= 1) return "$base…"
    return if (isZh) "$base（第 $totalTools 步）…" else "$base (step $totalTools)…"
}

private fun formatCompletedClusterLabel(
    tools: List<ToolCallItem>,
    failedCount: Int,
    isZh: Boolean,
): String {
    val counts = countToolCategories(tools)
    val parts = buildCategoryPhrases(counts, isZh)
    val base = when {
        parts.isNotEmpty() -> if (isZh) "已${parts.joinToString("、")}" else parts.joinToString(", ").replaceFirstChar { it.uppercase() }
        isZh -> "已执行 ${tools.size} 个步骤"
        else -> if (tools.size == 1) "Ran 1 step" else "Ran ${tools.size} steps"
    }
    val allFailed = failedCount > 0 && failedCount == tools.size
    if (!allFailed) return base
    return if (isZh) "$base · 失败" else "$base · failed"
}

private data class ToolCategoryCounts(
    val explored: Int,
    val edited: Int,
    val commands: Int,
    val other: Int,
)

private fun countToolCategories(tools: List<ToolCallItem>): ToolCategoryCounts {
    var explored = 0
    var edited = 0
    var commands = 0
    var other = 0
    for (tool in tools) {
        val name = tool.toolName.trim().lowercase()
        when {
            name.contains("read") || name.contains("list") || name.contains("glob") ||
                name.contains("grep") || name.contains("find") || name.contains("search") ||
                name.contains("stat") || name.contains("view") -> explored += 1
            name.contains("edit") || name.contains("write") || name.contains("patch") ||
                name.contains("delete") || name.contains("move") -> edited += 1
            name.contains("exec") || name.contains("shell") || name.contains("bash") ||
                name.contains("run") || name.contains("command") || name.contains("terminal") -> commands += 1
            else -> other += 1
        }
    }
    return ToolCategoryCounts(explored, edited, commands, other)
}

private fun buildCategoryPhrases(counts: ToolCategoryCounts, isZh: Boolean): List<String> = buildList {
    if (counts.explored > 0) {
        add(if (isZh) "查阅 ${counts.explored} 项" else plural(counts.explored, "explored 1 file", "explored ${counts.explored} files"))
    }
    if (counts.edited > 0) {
        add(if (isZh) "编辑 ${counts.edited} 处" else plural(counts.edited, "edited 1 file", "edited ${counts.edited} files"))
    }
    if (counts.commands > 0) {
        add(if (isZh) "运行 ${counts.commands} 条命令" else plural(counts.commands, "ran 1 command", "ran ${counts.commands} commands"))
    }
    if (counts.other > 0) {
        add(if (isZh) "调用 ${counts.other} 个工具" else plural(counts.other, "used 1 tool", "used ${counts.other} tools"))
    }
}

private fun plural(count: Int, singular: String, plural: String): String = if (count == 1) singular else plural

private fun computeClusterDurationLabel(tools: List<ToolCallItem>): String? {
    val start = tools.mapNotNull { it.startedAt.takeIf { ts -> ts > 0L } }.minOrNull() ?: return null
    val end = tools.mapNotNull { it.finishedAt?.takeIf { ts -> ts >= start } }.maxOrNull() ?: return null
    return formatDesktopToolDuration(start, end)
}
