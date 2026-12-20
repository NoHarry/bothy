package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isUnspecified
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.design.LocalBothyCompactDesktop
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlin.math.floor
import kotlin.math.round
import kotlinx.coroutines.delay

private val TABLE_MIN_COL_WIDTH = 104.dp
private val TABLE_MAX_COL_WIDTH = 320.dp
private val TABLE_DIVIDER_WIDTH = 1.dp
private const val TABLE_CELL_BASE_DP = 32f
private const val TABLE_UNIT_WIDTH_DP = 7.5f
private const val CJK_CHAR_WEIGHT = 1.8f
private const val ASCII_CHAR_WEIGHT = 1.0f

/**
 * Stitch-styled GFM Markdown renderer powered by pure-KMP `org.jetbrains:markdown`.
 * Memoizes AST parsing on [data] so streaming recompositions stay smooth.
 */
@Composable
fun MarkdownMessage(
    data: String,
    modifier: Modifier = Modifier,
    textStyle: TextStyle? = null,
) {
    val colors = LocalBothyColors.current
    val compactDesktop = LocalBothyCompactDesktop.current
    val baseStyle = resolveMarkdownBaseStyle(textStyle, compactDesktop)
    val blocks = remember(data) { parseMarkdownBlocks(data) }

    if (blocks.isEmpty()) {
        SelectionContainer(modifier = modifier) {
            Text(text = data, style = baseStyle)
        }
        return
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(if (compactDesktop) 6.dp else 8.dp),
    ) {
        blocks.forEachIndexed { index, block ->
            MarkdownBlockView(
                block = block,
                baseStyle = baseStyle,
                colors = colors,
                isFirstBlock = index == 0,
            )
        }
    }
}

@Composable
private fun resolveMarkdownBaseStyle(textStyle: TextStyle?, compactDesktop: Boolean): TextStyle {
    if (textStyle == null) {
        return if (compactDesktop) {
            MaterialTheme.typography.bodyLarge
        } else {
            MaterialTheme.typography.bodyLarge.copy(
                fontSize = 15.sp,
                lineHeight = 23.sp,
            )
        }
    }
    val fallbackLineHeight = if (compactDesktop) 21.sp else 23.sp
    return if (textStyle.lineHeight.isUnspecified) textStyle.copy(lineHeight = fallbackLineHeight) else textStyle
}

@Composable
private fun MarkdownBlockView(
    block: MarkdownBlock,
    baseStyle: TextStyle,
    colors: BothyColors,
    isFirstBlock: Boolean = false,
) {
    when (block) {
        is MarkdownBlock.Heading -> HeadingBlockView(block, baseStyle, colors, isFirstBlock)
        is MarkdownBlock.Paragraph -> InlineParagraphView(block.inlines, baseStyle, colors)
        is MarkdownBlock.CodeBlock -> CodeBlockView(block, colors)
        is MarkdownBlock.BlockQuote -> BlockQuoteView(block, baseStyle, colors)
        is MarkdownBlock.ListBlock -> ListBlockView(block, baseStyle, colors)
        MarkdownBlock.HorizontalRule -> HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            color = colors.borderSubtle,
        )
        is MarkdownBlock.Table -> TableBlockView(block, baseStyle, colors)
    }
}

@Composable
private fun HeadingBlockView(
    block: MarkdownBlock.Heading,
    baseStyle: TextStyle,
    colors: BothyColors,
    isFirstBlock: Boolean,
) {
    val compactDesktop = LocalBothyCompactDesktop.current
    val scale = when (block.level) {
        1 -> if (compactDesktop) 1.28f else 1.35f
        2 -> if (compactDesktop) 1.16f else 1.22f
        3 -> if (compactDesktop) 1.07f else 1.12f
        else -> 1.02f
    }
    val topPadding = if (isFirstBlock) {
        0.dp
    } else {
        when (block.level) {
            1, 2 -> if (compactDesktop) 10.dp else 14.dp
            3 -> if (compactDesktop) 8.dp else 10.dp
            else -> if (compactDesktop) 6.dp else 8.dp
        }
    }
    val baseSize = if (baseStyle.fontSize.value > 0f) baseStyle.fontSize else if (compactDesktop) 13.5.sp else 15.sp
    val headingStyle = baseStyle.copy(
        fontSize = (baseSize.value * scale).sp,
        lineHeight = (baseSize.value * scale * 1.35f).sp,
        fontWeight = FontWeight.SemiBold,
    )
    Box(modifier = Modifier.padding(top = topPadding, bottom = if (compactDesktop) 2.dp else 4.dp)) {
        InlineParagraphView(block.inlines, headingStyle, colors)
    }
}

@Composable
private fun InlineParagraphView(
    inlines: List<MarkdownInline>,
    style: TextStyle,
    colors: BothyColors,
) {
    val annotated = remember(inlines, style, colors) {
        buildMarkdownAnnotatedString(inlines, style, colors)
    }
    SelectionContainer {
        Text(text = annotated, style = style)
    }
}

@Composable
private fun BlockQuoteView(
    block: MarkdownBlock.BlockQuote,
    baseStyle: TextStyle,
    colors: BothyColors,
) {
    val quoteStyle = baseStyle.copy(color = colors.muted)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .background(colors.accent, RoundedCornerShape(2.dp)),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            block.blocks.forEachIndexed { index, child ->
                MarkdownBlockView(child, quoteStyle, colors, isFirstBlock = index == 0)
            }
        }
    }
}

@Composable
private fun ListBlockView(
    block: MarkdownBlock.ListBlock,
    baseStyle: TextStyle,
    colors: BothyColors,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        block.items.forEachIndexed { index, item ->
            val marker = when {
                item.checkbox == true -> "☑"
                item.checkbox == false -> "☐"
                block.ordered -> "${index + 1}."
                else -> "•"
            }
            val compactDesktop = LocalBothyCompactDesktop.current
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    text = marker,
                    style = baseStyle.copy(color = colors.muted, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.width(if (block.ordered) (if (compactDesktop) 22.dp else 28.dp) else (if (compactDesktop) 16.dp else 18.dp)),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item.blocks.forEachIndexed { childIndex, child ->
                        MarkdownBlockView(child, baseStyle, colors, isFirstBlock = childIndex == 0)
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockView(
    block: MarkdownBlock.CodeBlock,
    colors: BothyColors,
) {
    val strings = LocalAppStrings.current
    val copyToClipboard = rememberCopyToClipboard()
    var copied by remember(block.code) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200L)
            copied = false
        }
    }

    val compactDesktop = LocalBothyCompactDesktop.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (compactDesktop) 9.dp else 12.dp),
        color = colors.codeBg,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            CodeBlockHeader(
                language = block.language.ifEmpty { "code" },
                copied = copied,
                copyLabel = if (copied) strings.copied else strings.copy,
                colors = colors,
                onCopy = {
                    copyToClipboard(block.code)
                    copied = true
                },
            )
            BothyDivider()
            CodeBlockBody(code = block.code, colors = colors)
        }
    }
}

@Composable
private fun CodeBlockBody(
    code: String,
    colors: BothyColors,
) {
    val compactDesktop = LocalBothyCompactDesktop.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(if (compactDesktop) 10.dp else 12.dp),
    ) {
        SelectionContainer {
            Text(
                text = code,
                style = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = if (compactDesktop) 12.sp else 13.sp,
                    lineHeight = if (compactDesktop) 17.5.sp else 19.sp,
                    color = colors.text,
                ),
            )
        }
    }
}

@Composable
private fun CodeBlockHeader(
    language: String,
    copied: Boolean,
    copyLabel: String,
    colors: BothyColors,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = language,
            style = TextStyle(
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.muted,
            ),
        )
        Spacer(modifier = Modifier.weight(1f))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onCopy)
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                contentDescription = copyLabel,
                tint = if (copied) colors.success else colors.muted,
                modifier = Modifier.size(14.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = copyLabel,
                style = TextStyle(
                    fontSize = 12.sp,
                    color = if (copied) colors.success else colors.muted,
                ),
            )
        }
    }
}

/**
 * Computes pixel-aligned column widths for a Markdown table from header and body [rows].
 * Measures visual width per cell (CJK/wide ~1.8x, ASCII 1.0x), caps single-cell outliers within
 * [minColWidth]..[maxColWidth], and stretches proportionally to fill [availableWidth] when the
 * natural table width fits the viewport without horizontal scrolling.
 */
internal fun computeMarkdownTableColumnWidths(
    rows: List<List<List<MarkdownInline>>>,
    availableWidth: Dp? = null,
    minColWidth: Dp = TABLE_MIN_COL_WIDTH,
    maxColWidth: Dp = TABLE_MAX_COL_WIDTH,
): List<Dp> {
    if (rows.isEmpty()) return emptyList()
    val colCount = rows.maxOf { it.size }
    if (colCount == 0) return emptyList()

    val effectiveMin = minColWidth.coerceAtLeast(1.dp)
    val effectiveMax = maxColWidth.coerceAtLeast(effectiveMin)
    val rawWidths = List(colCount) { col ->
        val score = columnVisualScore(rows, col)
        val rawDp = round(TABLE_CELL_BASE_DP + score * TABLE_UNIT_WIDTH_DP).dp
        rawDp.coerceIn(effectiveMin, effectiveMax)
    }
    return scaleTableWidthsToFit(rawWidths, availableWidth)
}

private fun scaleTableWidthsToFit(
    rawWidths: List<Dp>,
    availableWidth: Dp?,
): List<Dp> {
    if (availableWidth == null || availableWidth == Dp.Unspecified) return rawWidths
    if (!availableWidth.value.isFinite() || availableWidth <= 0.dp) return rawWidths
    val dividerTotal = TABLE_DIVIDER_WIDTH * (rawWidths.size - 1).coerceAtLeast(0)
    val rawContent = rawWidths.fold(0f) { acc, width -> acc + width.value }
    if (rawContent <= 0f || rawContent + dividerTotal.value > availableWidth.value) return rawWidths

    val targetContent = (availableWidth.value - dividerTotal.value).coerceAtLeast(rawContent)
    val scale = targetContent / rawContent
    var used = 0f
    return rawWidths.mapIndexed { index, width ->
        if (index == rawWidths.lastIndex) {
            (targetContent - used).coerceAtLeast(width.value).dp
        } else {
            val scaled = floor(width.value * scale).coerceAtLeast(width.value)
            used += scaled
            scaled.dp
        }
    }
}

private fun columnVisualScore(
    rows: List<List<List<MarkdownInline>>>,
    col: Int,
): Float {
    val scores = rows.map { row -> cellVisualWidth(row.getOrNull(col).orEmpty()) }
    if (scores.isEmpty()) return 0f
    val headerScore = scores.first()
    val sorted = scores.sorted()
    val maxScore = sorted.last()
    if (sorted.size <= 2) return maxScore
    val p75 = sorted[(sorted.lastIndex * 3) / 4]
    val outlierCap = p75 * 2f + 12f
    return maxOf(headerScore, minOf(maxScore, outlierCap))
}

private fun cellVisualWidth(inlines: List<MarkdownInline>): Float {
    if (inlines.isEmpty()) return 0f
    val plain = buildString { appendMarkdownPlainText(inlines) }
    var maxLine = 0f
    var currentLine = 0f
    for (ch in plain) {
        if (ch == '\n') {
            if (currentLine > maxLine) maxLine = currentLine
            currentLine = 0f
        } else {
            currentLine += visualCharWeight(ch)
        }
    }
    return maxOf(maxLine, currentLine)
}

private fun StringBuilder.appendMarkdownPlainText(inlines: List<MarkdownInline>) {
    for (inline in inlines) {
        when (inline) {
            is MarkdownInline.Text -> append(inline.text)
            is MarkdownInline.Strong -> appendMarkdownPlainText(inline.children)
            is MarkdownInline.Emphasis -> appendMarkdownPlainText(inline.children)
            is MarkdownInline.Strikethrough -> appendMarkdownPlainText(inline.children)
            is MarkdownInline.InlineCode -> append(inline.code)
            is MarkdownInline.Link -> appendMarkdownPlainText(inline.children)
            MarkdownInline.LineBreak -> append('\n')
        }
    }
}

private fun visualCharWeight(ch: Char): Float = when {
    ch.isLowSurrogate() -> 0f
    ch.isHighSurrogate() -> CJK_CHAR_WEIGHT
    isWideCjkChar(ch.code) -> CJK_CHAR_WEIGHT
    else -> ASCII_CHAR_WEIGHT
}

private fun isWideCjkChar(code: Int): Boolean =
    code in 0x1100..0x11FF ||
        code in 0x2E80..0x9FFF ||
        code in 0xAC00..0xD7AF ||
        code in 0xF900..0xFAFF ||
        code in 0xFE30..0xFE6F ||
        code in 0xFF00..0xFF60 ||
        code in 0xFFE0..0xFFE6

private fun List<Dp>.totalTableWidth(): Dp {
    val content = fold(0.dp) { acc, width -> acc + width }
    val dividers = TABLE_DIVIDER_WIDTH * (size - 1).coerceAtLeast(0)
    return content + dividers
}

@Composable
private fun TableBlockView(
    block: MarkdownBlock.Table,
    baseStyle: TextStyle,
    colors: BothyColors,
) {
    val hasHeader = block.headers.isNotEmpty()
    val allRows = remember(block) {
        buildList {
            if (hasHeader) add(block.headers)
            addAll(block.rows)
        }
    }
    if (allRows.isEmpty()) return

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val viewportWidth = maxWidth
        val colWidths = remember(allRows, viewportWidth) {
            computeMarkdownTableColumnWidths(allRows, availableWidth = viewportWidth)
        }
        if (colWidths.isEmpty()) return@BoxWithConstraints
        val totalTableWidth = colWidths.totalTableWidth()
        val needsHorizontalScroll = viewportWidth.value.isFinite() &&
            totalTableWidth > viewportWidth + 0.05.dp

        val containerModifier = if (needsHorizontalScroll) {
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
        } else {
            Modifier.fillMaxWidth()
        }
        Box(modifier = containerModifier) {
            TableGrid(
                allRows = allRows,
                hasHeader = hasHeader,
                colWidths = colWidths,
                totalTableWidth = totalTableWidth,
                baseStyle = baseStyle,
                colors = colors,
            )
        }
    }
}

@Composable
private fun TableGrid(
    allRows: List<List<List<MarkdownInline>>>,
    hasHeader: Boolean,
    colWidths: List<Dp>,
    totalTableWidth: Dp,
    baseStyle: TextStyle,
    colors: BothyColors,
) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier = Modifier
            .width(totalTableWidth)
            .clip(shape)
            .background(colors.bg)
            .border(1.dp, colors.border, shape),
    ) {
        allRows.forEachIndexed { rowIndex, row ->
            val isHeader = rowIndex == 0 && hasHeader
            val bodyIndex = if (hasHeader) rowIndex - 1 else rowIndex
            if (rowIndex > 0) {
                HorizontalDivider(
                    modifier = Modifier.width(totalTableWidth),
                    thickness = 1.dp,
                    color = colors.borderSubtle,
                )
            }
            TableRowView(
                row = row,
                colWidths = colWidths,
                totalTableWidth = totalTableWidth,
                isHeader = isHeader,
                isStriped = !isHeader && bodyIndex % 2 == 1,
                baseStyle = baseStyle,
                colors = colors,
            )
        }
    }
}

@Composable
private fun TableRowView(
    row: List<List<MarkdownInline>>,
    colWidths: List<Dp>,
    totalTableWidth: Dp,
    isHeader: Boolean,
    isStriped: Boolean,
    baseStyle: TextStyle,
    colors: BothyColors,
) {
    val compactDesktop = LocalBothyCompactDesktop.current
    val cellStyle = baseStyle.copy(
        fontSize = if (compactDesktop) 12.sp else 13.sp,
        lineHeight = if (compactDesktop) 17.5.sp else 20.sp,
        fontWeight = if (isHeader) FontWeight.SemiBold else FontWeight.Normal,
    )
    val rowBackground = when {
        isHeader -> colors.panel
        isStriped -> colors.panel.copy(alpha = 0.45f)
        else -> colors.bg
    }
    Row(
        modifier = Modifier
            .width(totalTableWidth)
            .height(IntrinsicSize.Min)
            .background(rowBackground),
    ) {
        colWidths.forEachIndexed { col, colWidth ->
            if (col > 0) {
                Box(
                    modifier = Modifier
                        .width(TABLE_DIVIDER_WIDTH)
                        .fillMaxHeight()
                        .background(colors.borderSubtle),
                )
            }
            TableCellView(
                inlines = row.getOrNull(col).orEmpty(),
                width = colWidth,
                cellStyle = cellStyle,
                colors = colors,
            )
        }
    }
}

@Composable
private fun TableCellView(
    inlines: List<MarkdownInline>,
    width: Dp,
    cellStyle: TextStyle,
    colors: BothyColors,
) {
    val annotated = remember(inlines, cellStyle, colors) {
        buildMarkdownAnnotatedString(inlines, cellStyle, colors)
    }
    val compactDesktop = LocalBothyCompactDesktop.current
    Box(
        modifier = Modifier
            .width(width)
            .padding(horizontal = if (compactDesktop) 10.dp else 12.dp, vertical = if (compactDesktop) 7.dp else 9.dp),
    ) {
        SelectionContainer {
            Text(text = annotated, style = cellStyle)
        }
    }
}

private fun buildMarkdownAnnotatedString(
    inlines: List<MarkdownInline>,
    baseStyle: TextStyle,
    colors: BothyColors,
): AnnotatedString = buildAnnotatedString {
    appendMarkdownInlines(inlines, baseStyle, colors)
}

private fun AnnotatedString.Builder.appendMarkdownInlines(
    inlines: List<MarkdownInline>,
    baseStyle: TextStyle,
    colors: BothyColors,
) {
    val codeSize = ((if (baseStyle.fontSize.value > 0f) baseStyle.fontSize.value else 15f) * 0.88f).sp
    for (inline in inlines) {
        when (inline) {
            is MarkdownInline.Text -> append(inline.text)
            is MarkdownInline.Strong -> withSpan(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                appendMarkdownInlines(inline.children, baseStyle, colors)
            }
            is MarkdownInline.Emphasis -> withSpan(SpanStyle(fontStyle = FontStyle.Italic)) {
                appendMarkdownInlines(inline.children, baseStyle, colors)
            }
            is MarkdownInline.Strikethrough -> withSpan(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendMarkdownInlines(inline.children, baseStyle, colors)
            }
            is MarkdownInline.InlineCode -> withSpan(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = codeSize,
                    background = colors.codeBg,
                ),
            ) { append(inline.code) }
            is MarkdownInline.Link -> withSpan(
                SpanStyle(color = colors.accent, textDecoration = TextDecoration.Underline),
            ) { appendMarkdownInlines(inline.children, baseStyle, colors) }
            MarkdownInline.LineBreak -> append('\n')
        }
    }
}

private inline fun AnnotatedString.Builder.withSpan(
    style: SpanStyle,
    block: AnnotatedString.Builder.() -> Unit,
) {
    val token = pushStyle(style)
    try {
        block()
    } finally {
        pop(token)
    }
}
