package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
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
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.TodoItem
import cc.noharry.bothy.client.state.TodoStatus
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/** Pure progress summary derived from [BothyState.todos] for the pinned todo bar header. */
data class TodoProgressSummary(
    val total: Int,
    val completed: Int,
    val inProgress: Int,
    val pending: Int,
    val activeItem: TodoItem?,
) {
    val allCompleted: Boolean get() = total > 0 && completed == total
    val fraction: Float get() = if (total <= 0) 0f else (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
}

/** Summarizes checklist progress and identifies the primary active or next-pending item. */
fun summarizeTodoProgress(todos: List<TodoItem>): TodoProgressSummary {
    val completed = todos.count { it.status == TodoStatus.COMPLETED }
    val inProgress = todos.count { it.status == TodoStatus.IN_PROGRESS }
    val pending = todos.count { it.status == TodoStatus.PENDING }
    val active = todos.firstOrNull { it.status == TodoStatus.IN_PROGRESS }
        ?: todos.firstOrNull { it.status == TodoStatus.PENDING }
    return TodoProgressSummary(
        total = todos.size,
        completed = completed,
        inProgress = inProgress,
        pending = pending,
        activeItem = active,
    )
}

/**
 * Grok Build-inspired pinned collapsible checklist card anchored at the top of
 * [DesktopConversationPane] whenever `update_todo` or Swarm board tasks are active.
 */
@Composable
fun DesktopPinnedTodoBar(
    todos: List<TodoItem>,
    modifier: Modifier = Modifier,
) {
    if (todos.isEmpty()) return
    val colors = LocalBothyColors.current
    var collapsed by remember { mutableStateOf(false) }
    val summary = remember(todos) { summarizeTodoProgress(todos) }
    val borderColor = when {
        summary.inProgress > 0 -> colors.accent.copy(alpha = 0.36f)
        summary.allCompleted -> colors.success.copy(alpha = 0.32f)
        else -> colors.border
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 2.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
            shape = RoundedCornerShape(10.dp),
            color = colors.elevated,
            border = BorderStroke(1.dp, borderColor),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                PinnedTodoHeaderRow(summary = summary, collapsed = collapsed, onToggle = { collapsed = !collapsed })
                if (!collapsed) {
                    BothyDivider()
                    PinnedTodoItemList(todos = todos)
                }
            }
        }
    }
}

@Composable
private fun PinnedTodoHeaderRow(
    summary: TodoProgressSummary,
    collapsed: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val preview = resolvePinnedTodoPreview(summary, collapsed, isZh)
    val chevronDesc = if (collapsed) (if (isZh) "展开任务" else "Expand tasks") else (if (isZh) "折叠任务" else "Collapse tasks")
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PinnedTodoHeaderGlyph(summary = summary)
        Text(
            text = if (isZh) "任务清单" else "Tasks",
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            maxLines = 1,
        )
        Text(
            text = "${summary.completed}/${summary.total}",
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
            color = if (summary.allCompleted) colors.success else colors.muted,
            maxLines = 1,
        )
        PinnedTodoProgressMeter(fraction = summary.fraction, allCompleted = summary.allCompleted)
        PinnedTodoHeaderSpacerOrPreview(preview = preview, modifier = Modifier.weight(1f))
        Icon(
            imageVector = if (collapsed) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
            contentDescription = chevronDesc,
            tint = colors.muted,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun PinnedTodoHeaderSpacerOrPreview(preview: String?, modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    if (preview.isNullOrBlank()) {
        Spacer(modifier = modifier)
    } else {
        Text(
            text = "· $preview",
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
            color = colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
    }
}

private fun resolvePinnedTodoPreview(summary: TodoProgressSummary, collapsed: Boolean, isZh: Boolean): String? = when {
    !collapsed -> null
    summary.allCompleted -> if (isZh) "全部已完成" else "All completed"
    else -> summary.activeItem?.content
}

@Composable
private fun PinnedTodoHeaderGlyph(summary: TodoProgressSummary) {
    val colors = LocalBothyColors.current
    when {
        summary.allCompleted -> Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            tint = colors.success,
            modifier = Modifier.size(13.dp),
        )
        summary.inProgress > 0 -> Box(
            modifier = Modifier.size(8.dp).clip(CircleShape).background(colors.accent),
        )
        else -> Box(
            modifier = Modifier.size(8.dp).clip(CircleShape).border(1.5.dp, colors.muted, CircleShape),
        )
    }
}

@Composable
private fun PinnedTodoProgressMeter(fraction: Float, allCompleted: Boolean) {
    val colors = LocalBothyColors.current
    val fillColor = if (allCompleted) colors.success else colors.accent
    Box(
        modifier = Modifier
            .width(44.dp)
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
                    .background(fillColor),
            )
        }
    }
}

@Composable
private fun PinnedTodoItemList(todos: List<TodoItem>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 176.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        todos.forEach { item ->
            PinnedTodoItemRow(item = item)
        }
    }
}

@Composable
private fun PinnedTodoItemRow(item: TodoItem) {
    val colors = LocalBothyColors.current
    val isActive = item.status == TodoStatus.IN_PROGRESS
    val isDone = item.status == TodoStatus.COMPLETED
    val rowBg = if (isActive) colors.accentSoft.copy(alpha = 0.34f) else Color.Transparent
    val textColor = when {
        isActive -> colors.text
        isDone -> colors.tertiary
        else -> colors.muted
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(rowBg)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PinnedTodoStatusGlyph(status = item.status)
        Text(
            text = item.content,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.5.sp,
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

@Composable
private fun PinnedTodoStatusGlyph(status: TodoStatus) {
    val colors = LocalBothyColors.current
    Box(modifier = Modifier.size(14.dp), contentAlignment = Alignment.Center) {
        when (status) {
            TodoStatus.COMPLETED -> Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = colors.success,
                modifier = Modifier.size(13.dp),
            )
            TodoStatus.IN_PROGRESS -> Box(
                modifier = Modifier.size(7.dp).clip(CircleShape).background(colors.accent),
            )
            TodoStatus.PENDING -> Box(
                modifier = Modifier.size(7.dp).clip(CircleShape).border(1.2.dp, colors.tertiary, CircleShape),
            )
        }
    }
}
