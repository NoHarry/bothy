package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.ui.chat.DrawnPageCard
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.design.ShimmerActivityText

private val CLUSTER_SPACE_RE = Regex("\\s+")

/**
 * Antigravity / Codex-style ultra-clean collapsible activity cluster:
 * renders all consecutive thinking and tool-call steps as ONE whisper-quiet single line by default,
 * expanding into a tight hairline-railed vertical step timeline on click.
 */
@Composable
internal fun DesktopActivityClusterRow(
    store: BothyStore,
    state: BothyState,
    cluster: DesktopTranscriptEntry.ActivityCluster,
    isActiveTurnTail: Boolean,
    onOpenFileInInspector: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    var expanded by remember(cluster.id) { mutableStateOf(false) }
    val summary = remember(cluster.steps, isZh, isActiveTurnTail) {
        summarizeActivityCluster(cluster.steps, isZh, turnStillRunning = isActiveTurnTail)
    }
    val surfacedPages = remember(cluster.steps) {
        cluster.steps.filterIsInstance<ToolCallItem>().mapNotNull { it.shownPage() }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        ActivityClusterSummaryLine(
            summary = summary,
            expanded = expanded,
            onToggle = { expanded = !expanded },
        )
        if (expanded) {
            ActivityClusterExpandedTimeline(
                store = store,
                state = state,
                cluster = cluster,
                allowRunningState = isActiveTurnTail,
                onOpenFileInInspector = onOpenFileInInspector,
            )
        }
        surfacedPages.forEach { page ->
            Spacer(modifier = Modifier.height(8.dp))
            DrawnPageCard(store = store, page = page)
        }
    }
}

@Composable
private fun ActivityClusterSummaryLine(
    summary: ActivityClusterSummary,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val textColor = if (hovered || expanded) colors.text else colors.muted

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .hoverable(interaction)
            .background(if (hovered) colors.panel.copy(alpha = 0.65f) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ClusterSummaryLabel(summary.label, summary.isRunning, textColor, Modifier.weight(1f, fill = false))
        summary.durationLabel?.let { dur ->
            Text(text = dur, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = colors.tertiary, maxLines = 1)
        }
        Icon(
            imageVector = if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = if (hovered) colors.muted else colors.tertiary,
            modifier = Modifier.size(13.dp),
        )
    }
}

@Composable
private fun ClusterSummaryLabel(text: String, isRunning: Boolean, color: Color, modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp)
    if (isRunning) {
        ShimmerActivityText(text = text, style = style, baseColor = colors.muted, highlightColor = colors.text, modifier = modifier)
    } else {
        Text(text = text, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
    }
}

@Composable
private fun ActivityClusterExpandedTimeline(
    store: BothyStore,
    state: BothyState,
    cluster: DesktopTranscriptEntry.ActivityCluster,
    allowRunningState: Boolean,
    onOpenFileInInspector: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .padding(start = 7.dp, top = 4.dp, bottom = 2.dp),
    ) {
        Box(
            modifier = Modifier
                .width(1.5.dp)
                .fillMaxHeight()
                .background(colors.borderSubtle),
        )
        Column(
            modifier = Modifier.weight(1f).padding(start = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            cluster.steps.forEach { step ->
                when (step) {
                    is ToolCallItem -> DesktopToolCallRow(
                        store = store,
                        item = step,
                        folded = state.isFolded(step),
                        onToggleFold = { store.toggleItemFold(step) },
                        onOpenFileInInspector = onOpenFileInInspector,
                        renderShownPage = false,
                        allowRunningState = allowRunningState,
                    )
                    is MessageItem -> ClusterThinkingStepRow(
                        item = step,
                        folded = state.isFolded(step),
                        onToggle = { store.toggleItemFold(step) },
                    )
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun ClusterThinkingStepRow(
    item: MessageItem,
    folded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val preview = remember(item.content) { item.content.replace(CLUSTER_SPACE_RE, " ").trim() }
    val title = if (isZh) "思考" else "Thought"

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .hoverable(interaction)
                .background(if (hovered) colors.panel.copy(alpha = 0.65f) else Color.Transparent)
                .clickable(interactionSource = interaction, indication = null, onClick = onToggle)
                .padding(horizontal = 4.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (folded && preview.isNotEmpty()) "$title · $preview" else title,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                color = if (hovered) colors.text else colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(
                imageVector = if (folded) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = colors.tertiary,
                modifier = Modifier.size(13.dp),
            )
        }
        if (!folded && item.content.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = item.content,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 18.sp),
                    color = colors.muted,
                    modifier = Modifier.padding(start = 6.dp, top = 2.dp, bottom = 4.dp),
                )
            }
        }
    }
}
