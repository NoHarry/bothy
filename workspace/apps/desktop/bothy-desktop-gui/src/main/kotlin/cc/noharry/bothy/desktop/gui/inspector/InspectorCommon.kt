package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.defaultScrollbarStyle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.coroutines.delay

/** Thin macOS-inspired scrollbar style matching the active [BothyColors] palette. */
@Composable
internal fun inspectorScrollbarStyle(colors: BothyColors = LocalBothyColors.current): ScrollbarStyle =
    defaultScrollbarStyle().copy(
        minimalHeight = 24.dp,
        thickness = 6.dp,
        shape = RoundedCornerShape(3.dp),
        hoverDurationMillis = 200,
        unhoverColor = colors.muted.copy(alpha = 0.25f),
        hoverColor = colors.muted.copy(alpha = 0.55f),
    )

/** Lazy list with a docked thin desktop [VerticalScrollbar] on the trailing edge. */
@Composable
internal fun InspectorScrollableList(
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(vertical = 4.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    content: LazyListScope.() -> Unit,
) {
    val style = inspectorScrollbarStyle()
    Box(modifier = modifier) {
        LazyColumn(
            state = listState,
            contentPadding = contentPadding,
            verticalArrangement = verticalArrangement,
            modifier = Modifier.fillMaxSize().padding(end = 8.dp),
            content = content,
        )
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            style = style,
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 2.dp, horizontal = 1.dp),
        )
    }
}

/** Syntax-tinted monospace unified diff viewer with native text selection and desktop scrollbar. */
@Composable
internal fun UnifiedDiffViewer(
    lines: List<DiffLine>,
    emptyMessage: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    if (lines.isEmpty()) {
        InspectorEmptyState(title = emptyMessage, modifier = modifier)
        return
    }
    val listState = rememberLazyListState()
    SelectionContainer(modifier = modifier.background(colors.codeBg)) {
        InspectorScrollableList(
            listState = listState,
            contentPadding = PaddingValues(vertical = 6.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                UnifiedDiffLineRow(lineNumber = index + 1, line = line, colors = colors)
            }
        }
    }
}

@Composable
private fun UnifiedDiffLineRow(
    lineNumber: Int,
    line: DiffLine,
    colors: BothyColors,
) {
    val (bg, fg) = diffLinePalette(line.kind, colors)
    val weight = if (line.kind == DiffLineKind.HUNK) FontWeight.SemiBold else FontWeight.Normal
    Row(
        modifier = Modifier.fillMaxWidth().background(bg).padding(horizontal = 8.dp, vertical = 1.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = lineNumber.toString(),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 16.sp,
            color = colors.tertiary.copy(alpha = 0.7f),
            modifier = Modifier.width(30.dp),
        )
        Text(
            text = line.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            fontWeight = weight,
            color = fg,
            modifier = Modifier.weight(1f),
        )
    }
}

internal fun diffLinePalette(kind: DiffLineKind, colors: BothyColors): Pair<Color, Color> = when (kind) {
    DiffLineKind.ADDED -> if (colors.isDark) {
        Color(0xFF183326) to Color(0xFF8BE2B0)
    } else {
        Color(0xFFE6F4EA) to Color(0xFF135B35)
    }
    DiffLineKind.REMOVED -> if (colors.isDark) {
        Color(0xFF3A1D1E) to Color(0xFFFFB4AB)
    } else {
        Color(0xFFFCE8E6) to Color(0xFF9E1C1C)
    }
    DiffLineKind.HUNK -> colors.accentSoft.copy(alpha = 0.65f) to colors.accent
    DiffLineKind.HEADER -> Color.Transparent to colors.tertiary
    DiffLineKind.CONTEXT -> Color.Transparent to colors.text
}

/** Compact action bar for a selected workspace path (`Insert @path` + `Copy path`). */
@Composable
internal fun PathActionHeader(
    relativePath: String,
    onInsertFileMention: (String) -> Unit,
    modifier: Modifier = Modifier,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val copyToClipboard = rememberCopyToClipboard()
    var copied by remember(relativePath) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_400)
            copied = false
        }
    }

    Row(
        modifier = modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        leadingContent?.invoke()
        Text(
            text = relativePath,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        InspectorChipButton(
            icon = Icons.Rounded.AlternateEmail,
            label = if (isZh) "插入 @" else "Insert @",
            onClick = { onInsertFileMention(relativePath) },
            accent = true,
        )
        InspectorChipButton(
            icon = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            label = if (copied) (if (isZh) "已复制" else "Copied") else (if (isZh) "复制路径" else "Copy"),
            onClick = {
                copyToClipboard(relativePath)
                copied = true
            },
        )
    }
}

/** Compact rounded action pill button suited for dense desktop workbench panels. */
@Composable
internal fun InspectorChipButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    accent: Boolean = false,
    danger: Boolean = false,
) {
    val colors = LocalBothyColors.current
    val bg = when {
        danger -> colors.danger.copy(alpha = 0.14f)
        accent -> colors.accentSoft
        else -> colors.elevated
    }
    val fg = when {
        !enabled -> colors.tertiary
        danger -> colors.danger
        accent -> colors.accent
        else -> colors.text
    }
    val border = when {
        danger -> colors.danger.copy(alpha = 0.35f)
        accent -> colors.accent.copy(alpha = 0.3f)
        else -> colors.border
    }
    val shape = RoundedCornerShape(7.dp)
    Surface(
        modifier = modifier.clip(shape).clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(13.dp))
            }
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1)
        }
    }
}

/** Centered muted empty-state placeholder for inspector tabs and preview panes. */
@Composable
internal fun InspectorEmptyState(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Box(modifier = modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, color = colors.muted)
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
            }
        }
    }
}

internal fun formatByteSize(bytes: Long): String = when {
    bytes < 1_024L -> "${bytes}B"
    bytes < 1_024L * 1_024L -> "${bytes / 1_024L}KB"
    else -> "${bytes / (1_024L * 1_024L)}MB"
}
