package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.formatLosslessJson
import cc.noharry.bothy.ui.chat.DrawnPageCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.BreathingStatusDot
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.design.ShimmerActivityText
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.coroutines.delay

private const val DEFAULT_DIFF_PREVIEW_LINES: Int = 36
private const val DEFAULT_OUTPUT_PREVIEW_LINES: Int = 22

/**
 * Compact Codex/DSH-style single-line collapsible tool-call bar with clickable relative file path,
 * syntax-tinted inline diff preview, horizontal-only code blocks (zero vertical scroll traps),
 * and inline [DrawnPageCard] rendering when `show_html` produces a page.
 */
@Composable
fun DesktopToolCallRow(
    store: BothyStore,
    item: ToolCallItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
    onOpenFileInInspector: (String) -> Unit,
    modifier: Modifier = Modifier,
    renderShownPage: Boolean = true,
    allowRunningState: Boolean = true,
) {
    val displayItem = remember(item, allowRunningState) {
        if (!allowRunningState && item.status == ToolCallStatus.RUNNING) {
            val settled = if (!item.resultJson.isNullOrBlank() || item.finishedAt != null) ToolCallStatus.DONE else ToolCallStatus.UNKNOWN
            item.copy(status = settled)
        } else {
            item
        }
    }
    val summary = remember(displayItem.toolName, displayItem.argumentsJson) {
        extractToolCallSummary(displayItem.toolName, displayItem.argumentsJson)
    }
    val diffLines = remember(displayItem.argumentsJson, displayItem.resultJson) {
        extractToolCallDiffLines(displayItem.argumentsJson, displayItem.resultJson)
    }
    val shownPage = remember(displayItem.status, displayItem.toolName, displayItem.resultJson, renderShownPage) {
        if (renderShownPage) displayItem.shownPage() else null
    }

    Column(modifier = modifier.fillMaxWidth()) {
        if (folded) {
            ToolCallWhisperCollapsedLine(item = displayItem, summary = summary, onExpand = onToggleFold)
        } else {
            ToolCallExpandedCard(displayItem, summary, diffLines, onToggleFold, onOpenFileInInspector)
        }
        if (shownPage != null) {
            Spacer(modifier = Modifier.height(8.dp))
            DrawnPageCard(store = store, page = shownPage)
        }
    }
}

@Composable
private fun ToolCallExpandedCard(
    item: ToolCallItem,
    summary: ToolCallSummary,
    diffLines: List<ToolDiffLine>,
    onToggleFold: () -> Unit,
    onOpenFileInInspector: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.panel.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ToolCallCompactHeader(item, summary, folded = false, onToggleFold, onOpenFileInInspector)
            BothyDivider()
            ToolCallExpandedDetails(item, summary, diffLines, onOpenFileInInspector)
        }
    }
}

@Composable
private fun ToolCallWhisperCollapsedLine(
    item: ToolCallItem,
    summary: ToolCallSummary,
    onExpand: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val label = remember(item.toolName, summary, item.status, isZh) {
        formatToolCallCollapsedLabel(item.toolName, summary, item.status == ToolCallStatus.RUNNING, isZh)
    }
    val duration = remember(item.startedAt, item.finishedAt) { formatDesktopToolDuration(item.startedAt, item.finishedAt) }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .hoverable(interactionSource)
            .background(if (hovered) colors.panel.copy(alpha = 0.65f) else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onExpand)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ToolStatusIndicator(status = item.status, quiet = true)
        ToolCallCollapsedLabelText(label, item.status == ToolCallStatus.RUNNING, hovered, Modifier.weight(1f, fill = false))
        if (duration != null) {
            Text(text = duration, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = colors.tertiary, maxLines = 1)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = if (hovered) colors.muted else colors.tertiary, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun ToolCallCollapsedLabelText(label: String, running: Boolean, hovered: Boolean, modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    val style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp)
    if (running) {
        ShimmerActivityText(text = label, style = style, baseColor = colors.muted, highlightColor = colors.text, modifier = modifier)
    } else {
        Text(text = label, style = style, color = if (hovered) colors.text else colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
    }
}

@Composable
private fun ToolCallCompactHeader(
    item: ToolCallItem,
    summary: ToolCallSummary,
    folded: Boolean,
    onToggleFold: () -> Unit,
    onOpenFileInInspector: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val duration = remember(item.startedAt, item.finishedAt) { formatDesktopToolDuration(item.startedAt, item.finishedAt) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleFold)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ToolStatusIndicator(status = item.status)
        Text(
            text = item.toolName.ifBlank { "tool" },
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            ),
            color = colors.text,
            maxLines = 1,
        )
        ToolCallHeaderSummary(
            summary = summary,
            onOpenFileInInspector = onOpenFileInInspector,
            modifier = Modifier.weight(1f),
        )
        if (duration != null) {
            Text(
                text = duration,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = colors.tertiary,
                maxLines = 1,
            )
        }
        Icon(
            imageVector = if (folded) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            tint = colors.muted,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun ToolStatusIndicator(status: ToolCallStatus, quiet: Boolean = false) {
    val colors = LocalBothyColors.current
    when (status) {
        ToolCallStatus.RUNNING -> BreathingStatusDot(
            color = if (quiet) colors.muted else colors.activity,
            size = 6.dp,
        )
        ToolCallStatus.DONE -> Icon(
            imageVector = Icons.Rounded.Check,
            contentDescription = null,
            tint = if (quiet) colors.tertiary else colors.success,
            modifier = Modifier.size(if (quiet) 12.dp else 14.dp),
        )
        ToolCallStatus.FAILED -> Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = null,
            tint = colors.danger,
            modifier = Modifier.size(if (quiet) 13.dp else 14.dp),
        )
        ToolCallStatus.UNKNOWN -> Icon(
            imageVector = Icons.Outlined.Build,
            contentDescription = null,
            tint = colors.tertiary,
            modifier = Modifier.size(12.dp),
        )
    }
}

@Composable
private fun ToolCallHeaderSummary(
    summary: ToolCallSummary,
    onOpenFileInInspector: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val filePath = summary.filePath
    val monoStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (filePath != null && summary.displayText == filePath) {
            ClickableToolPathChip(filePath = filePath, style = monoStyle, onClick = { onOpenFileInInspector(filePath) })
        } else {
            summary.displayText?.let { text ->
                Text(
                    text = text,
                    style = monoStyle,
                    color = colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (filePath != null) {
                ClickableToolPathChip(filePath = filePath, style = monoStyle, onClick = { onOpenFileInInspector(filePath) })
            }
        }
    }
}

@Composable
private fun ClickableToolPathChip(
    filePath: String,
    style: TextStyle,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Text(
        text = filePath,
        style = style.copy(textDecoration = TextDecoration.Underline),
        color = colors.accent,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 3.dp, vertical = 1.dp),
    )
}

@Composable
private fun ToolCallExpandedDetails(
    item: ToolCallItem,
    summary: ToolCallSummary,
    diffLines: List<ToolDiffLine>,
    onOpenFileInInspector: (String) -> Unit,
) {
    val strings = LocalAppStrings.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        summary.filePath?.let { path ->
            ToolCallFileActionBar(path = path, onOpenFileInInspector = onOpenFileInInspector)
        }
        if (summary.command != null) {
            DesktopMonoBlock(
                label = if (strings.isZh) "命令" else "Command",
                text = "$ ${summary.command}",
                copyValue = summary.command,
                previewLineLimit = DEFAULT_OUTPUT_PREVIEW_LINES,
            )
        }
        if (diffLines.isNotEmpty()) {
            ToolCallInlineDiffBlock(diffLines = diffLines)
        }
        val rawArgs = item.argumentsJson?.takeIf { it.isNotBlank() }
        if (rawArgs != null && diffLines.isEmpty() && summary.command == null) {
            val formattedArgs = remember(rawArgs) { formatLosslessJson(rawArgs) }
            DesktopMonoBlock(
                label = strings.toolArguments,
                text = formattedArgs,
                copyValue = formattedArgs,
                previewLineLimit = DEFAULT_OUTPUT_PREVIEW_LINES,
            )
        }
        val rawResult = item.resultJson?.takeIf { it.isNotBlank() }
        if (rawResult != null) {
            val formattedResult = remember(rawResult) { formatLosslessJson(rawResult) }
            DesktopMonoBlock(
                label = strings.toolResult,
                text = formattedResult,
                copyValue = formattedResult,
                previewLineLimit = DEFAULT_OUTPUT_PREVIEW_LINES,
            )
        }
    }
}

@Composable
private fun ToolCallFileActionBar(
    path: String,
    onOpenFileInInspector: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = path,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = colors.inkSoft,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onOpenFileInInspector(path) }
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = colors.accent, modifier = Modifier.size(13.dp))
            Text(
                text = if (isZh) "在侧栏打开" else "Open in Inspector",
                style = MaterialTheme.typography.labelSmall,
                color = colors.accent,
            )
        }
    }
}

@Composable
private fun ToolCallInlineDiffBlock(diffLines: List<ToolDiffLine>) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    var showAll by remember(diffLines) { mutableStateOf(false) }
    val visible = if (showAll || diffLines.size <= DEFAULT_DIFF_PREVIEW_LINES) {
        diffLines
    } else {
        diffLines.take(DEFAULT_DIFF_PREVIEW_LINES)
    }
    val rawDiffText = remember(diffLines) { diffLines.joinToString("\n") { it.text } }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DesktopBlockHeaderRow(
            label = if (isZh) "内联变更预览" else "Diff preview",
            copyText = rawDiffText,
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.codeBg,
            border = BorderStroke(1.dp, colors.borderSubtle),
        ) {
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                SelectionContainer {
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        visible.forEach { line -> ToolDiffLineRow(line = line) }
                    }
                }
            }
        }
        if (diffLines.size > DEFAULT_DIFF_PREVIEW_LINES) {
            ExpandLinesToggle(
                expanded = showAll,
                totalLines = diffLines.size,
                onToggle = { showAll = !showAll },
            )
        }
    }
}

@Composable
private fun ToolDiffLineRow(line: ToolDiffLine) {
    val colors = LocalBothyColors.current
    val (bg, fg) = when (line.kind) {
        ToolDiffLineKind.ADDED -> colors.success.copy(alpha = 0.14f) to colors.success
        ToolDiffLineKind.REMOVED -> colors.danger.copy(alpha = 0.14f) to colors.danger
        ToolDiffLineKind.HEADER -> colors.accentSoft.copy(alpha = 0.50f) to colors.accent
        ToolDiffLineKind.CONTEXT -> Color.Transparent to colors.muted
    }
    Text(
        text = line.text.ifEmpty { " " },
        style = TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = fg,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 1.dp),
    )
}

@Composable
private fun DesktopMonoBlock(
    label: String,
    text: String,
    copyValue: String,
    previewLineLimit: Int,
) {
    val colors = LocalBothyColors.current
    val allLines = remember(text) { text.lines() }
    var showAll by remember(text) { mutableStateOf(false) }
    val truncated = !showAll && allLines.size > previewLineLimit
    val displayed = remember(text, showAll) {
        if (truncated) allLines.take(previewLineLimit).joinToString("\n") else text
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DesktopBlockHeaderRow(label = label, copyText = copyValue)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.codeBg,
            border = BorderStroke(1.dp, colors.borderSubtle),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                SelectionContainer {
                    Text(
                        text = displayed,
                        style = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            color = colors.text,
                        ),
                    )
                }
            }
        }
        if (allLines.size > previewLineLimit) {
            ExpandLinesToggle(
                expanded = showAll,
                totalLines = allLines.size,
                onToggle = { showAll = !showAll },
            )
        }
    }
}

@Composable
private fun DesktopBlockHeaderRow(
    label: String,
    copyText: String,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val copyToClipboard = rememberCopyToClipboard()
    var copied by remember(copyText) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200L)
            copied = false
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = colors.muted)
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable {
                    copyToClipboard(copyText)
                    copied = true
                }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                contentDescription = strings.copy,
                tint = if (copied) colors.success else colors.muted,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = if (copied) strings.copied else strings.copy,
                style = MaterialTheme.typography.labelSmall,
                color = if (copied) colors.success else colors.muted,
            )
        }
    }
}

@Composable
private fun ExpandLinesToggle(
    expanded: Boolean,
    totalLines: Int,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val label = if (expanded) {
        if (isZh) "收起输出" else "Show less"
    } else {
        if (isZh) "展开全部（共 $totalLines 行）" else "Show full output ($totalLines lines)"
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = colors.accent,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    )
}

internal fun formatDesktopToolDuration(startedAt: Long, finishedAt: Long?): String? {
    if (startedAt <= 0L || finishedAt == null || finishedAt < startedAt) return null
    val ms = finishedAt - startedAt
    if (ms < 1_000L) return "${ms}ms"
    val tenths = (ms + 50L) / 100L
    return "${tenths / 10L}.${tenths % 10L}s"
}
