package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.state.TodoItem
import cc.noharry.bothy.client.state.TodoStatus
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.BothyPhoneMargin
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/** Progress summary derived from [cc.noharry.bothy.client.state.BothyState.todos] for [PinnedTodoBar]. */
data class MobileTodoSummary(
    val total: Int,
    val completed: Int,
    val inProgress: Int,
    val pending: Int,
    val activeItem: TodoItem?,
) {
    val allCompleted: Boolean get() = total > 0 && completed == total
    val fraction: Float get() = if (total <= 0) 0f else (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

/** Summarizes checklist counts and selects the active (`in_progress`) or next `pending` item. */
fun summarizeMobileTodos(todos: List<TodoItem>): MobileTodoSummary {
    val completed = todos.count { it.status == TodoStatus.COMPLETED }
    val inProgress = todos.count { it.status == TodoStatus.IN_PROGRESS }
    val pending = todos.count { it.status == TodoStatus.PENDING }
    val active = todos.firstOrNull { it.status == TodoStatus.IN_PROGRESS }
        ?: todos.firstOrNull { it.status == TodoStatus.PENDING }
    return MobileTodoSummary(
        total = todos.size,
        completed = completed,
        inProgress = inProgress,
        pending = pending,
        activeItem = active,
    )
}

/** Formats the compact pinned todo header progress text (`Tasks · done/total` or `任务 · done/total`). */
fun formatTodoHeaderTitle(summary: MobileTodoSummary, isZh: Boolean): String {
    val label = if (isZh) "任务" else "Tasks"
    return "$label · ${summary.completed}/${summary.total}"
}

/** Resolves the single-line preview shown while [PinnedTodoBar] is collapsed. */
fun resolveTodoCollapsedPreview(summary: MobileTodoSummary, isZh: Boolean): String? = when {
    summary.total <= 0 -> null
    summary.allCompleted -> if (isZh) "全部已完成" else "All completed"
    else -> summary.activeItem?.content
}

/** Canonical status symbol rendered beside each checklist row (`✓`, `●`, `○`). */
fun todoStatusIndicator(status: TodoStatus): String = when (status) {
    TodoStatus.COMPLETED -> "✓"
    TodoStatus.IN_PROGRESS -> "●"
    TodoStatus.PENDING -> "○"
}

/**
 * Compact, mobile-friendly collapsible todo checklist card anchored above the transcript
 * whenever `state.todos` is non-empty.
 */
@Composable
fun PinnedTodoBar(
    todos: List<TodoItem>,
    modifier: Modifier = Modifier,
    isExpanded: Boolean = false,
) {
    if (todos.isEmpty()) return
    val colors = LocalBothyColors.current
    var expanded by remember { mutableStateOf(false) }
    val summary = remember(todos) { summarizeMobileTodos(todos) }
    val borderColor = when {
        summary.inProgress > 0 -> colors.accent.copy(alpha = 0.42f)
        summary.allCompleted -> colors.success.copy(alpha = 0.36f)
        else -> colors.border
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = BothyPhoneMargin, vertical = 6.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = if (isExpanded) 860.dp else 640.dp),
            shape = RoundedCornerShape(12.dp),
            color = colors.elevated,
            border = BorderStroke(1.dp, borderColor),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                PinnedTodoBarHeader(summary = summary, expanded = expanded, onToggle = { expanded = !expanded })
                if (expanded) {
                    BothyDivider()
                    PinnedTodoBarList(todos = todos)
                }
            }
        }
    }
}

@Composable
private fun PinnedTodoBarHeader(
    summary: MobileTodoSummary,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val preview = if (!expanded) resolveTodoCollapsedPreview(summary, isZh) else null
    val chevronLabel = if (expanded) {
        if (isZh) "收起任务" else "Collapse tasks"
    } else {
        if (isZh) "展开任务" else "Expand tasks"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PinnedTodoLeadSymbol(summary = summary)
        Text(
            text = formatTodoHeaderTitle(summary, isZh),
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
            ),
            color = if (summary.allCompleted) colors.success else colors.text,
            maxLines = 1,
        )
        PinnedTodoProgressBar(fraction = summary.fraction, allCompleted = summary.allCompleted)
        PinnedTodoPreviewSlot(preview = preview, modifier = Modifier.weight(1f))
        Icon(
            imageVector = if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
            contentDescription = chevronLabel,
            tint = colors.muted,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun PinnedTodoLeadSymbol(summary: MobileTodoSummary) {
    val colors = LocalBothyColors.current
    val (symbol, tint) = when {
        summary.allCompleted -> todoStatusIndicator(TodoStatus.COMPLETED) to colors.success
        summary.inProgress > 0 -> todoStatusIndicator(TodoStatus.IN_PROGRESS) to colors.accent
        else -> todoStatusIndicator(TodoStatus.PENDING) to colors.muted
    }
    Text(
        text = symbol,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
        color = tint,
    )
}

@Composable
private fun PinnedTodoPreviewSlot(preview: String?, modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    if (preview.isNullOrBlank()) {
        Spacer(modifier = modifier)
    } else {
        Text(
            text = preview,
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

@Composable
private fun PinnedTodoProgressBar(fraction: Float, allCompleted: Boolean) {
    val colors = LocalBothyColors.current
    val fill = if (allCompleted) colors.success else colors.accent
    Box(
        modifier = Modifier
            .width(36.dp)
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(colors.borderSubtle),
    ) {
        if (fraction > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(fill),
            )
        }
    }
}

@Composable
private fun PinnedTodoBarList(todos: List<TodoItem>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 200.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        todos.forEach { item -> PinnedTodoBarRow(item = item) }
    }
}

@Composable
private fun PinnedTodoBarRow(item: TodoItem) {
    val colors = LocalBothyColors.current
    val isActive = item.status == TodoStatus.IN_PROGRESS
    val isDone = item.status == TodoStatus.COMPLETED
    val symbolColor = when (item.status) {
        TodoStatus.COMPLETED -> colors.success
        TodoStatus.IN_PROGRESS -> colors.accent
        TodoStatus.PENDING -> colors.tertiary
    }
    val textColor = when {
        isActive -> colors.text
        isDone -> colors.tertiary
        else -> colors.muted
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isActive) colors.accentSoft.copy(alpha = 0.36f) else Color.Transparent)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = todoStatusIndicator(item.status),
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
            color = symbolColor,
        )
        Text(
            text = item.content,
            style = MaterialTheme.typography.bodySmall.copy(
                fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
            ),
            color = textColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
