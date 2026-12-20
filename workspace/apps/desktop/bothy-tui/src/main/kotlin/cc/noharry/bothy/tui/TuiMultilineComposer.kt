package cc.noharry.bothy.tui

/** One wrapped visual row inside the multiline composer, mapped back to [inputText] char offsets. */
internal data class ComposerVisualRow(
    val displayText: String,
    val startOffset: Int,
    val endOffset: Int,
    val displayWidth: Int,
    val endsWithHardBreak: Boolean,
)

/** Complete visual layout of the composer buffer with cursor row and display-column coordinates. */
internal data class ComposerLayout(
    val rows: List<ComposerVisualRow>,
    val cursorRow: Int,
    val cursorCol: Int,
)

/** Rendered multiline rounded composer box ready to splice into a [FullScreenFrame]. */
internal data class ComposerBoxRender(
    val rows: List<String>,
    val cursorVisRow: Int,
    val cursorColOffset: Int,
)

/**
 * Pure multiline composer layout and cursor-navigation engine supporting verbatim pasted newlines,
 * CJK wide characters, tab expansion, soft wrapping, and vertical navigation before history fallback.
 */
internal object TuiMultilineComposer {
    const val MAX_VISIBLE_LINES = 6

    fun layout(text: String, cursorIndex: Int, maxCols: Int): ComposerLayout {
        val limit = maxCols.coerceAtLeast(8)
        val safeCursor = cursorIndex.coerceIn(0, text.length)
        val rows = buildVisualRows(text, limit)
        val (cursorRow, cursorCol) = locateCursor(text, rows, safeCursor, limit)
        return ComposerLayout(rows, cursorRow, cursorCol)
    }

    fun moveVertical(
        text: String,
        cursorIndex: Int,
        maxCols: Int,
        deltaRow: Int,
        preferredCol: Int?,
    ): Pair<Int, Int>? {
        val laid = layout(text, cursorIndex, maxCols)
        val targetRowIdx = laid.cursorRow + deltaRow
        if (targetRowIdx !in laid.rows.indices) return null
        val targetCol = preferredCol ?: laid.cursorCol
        val targetRow = laid.rows[targetRowIdx]
        val nextOffset = offsetAtColumn(text, targetRow, targetCol, isLastRow = targetRowIdx == laid.rows.lastIndex)
        return nextOffset to targetCol
    }

    fun lineHome(text: String, cursorIndex: Int): Int {
        val safe = cursorIndex.coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', (safe - 1).coerceAtLeast(0)).let { if (it < 0 || safe == 0) 0 else it + 1 }
        return if (safe == lineStart) 0 else lineStart
    }

    fun lineEnd(text: String, cursorIndex: Int): Int {
        val safe = cursorIndex.coerceIn(0, text.length)
        val nl = text.indexOf('\n', safe)
        val lineEnd = if (nl < 0) text.length else nl
        return if (safe == lineEnd) text.length else lineEnd
    }

    fun clampWindowStart(totalRows: Int, visibleRows: Int, cursorRow: Int, currentScroll: Int): Int {
        val maxStart = (totalRows - visibleRows).coerceAtLeast(0)
        var start = currentScroll.coerceIn(0, maxStart)
        if (cursorRow < start) start = cursorRow
        if (cursorRow >= start + visibleRows) start = (cursorRow - visibleRows + 1).coerceIn(0, maxStart)
        return start
    }

    private fun buildVisualRows(text: String, limit: Int): List<ComposerVisualRow> {
        val out = mutableListOf<ComposerVisualRow>()
        var lineStart = 0
        while (true) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) text.length else nl
            appendLogicalLine(text, lineStart, lineEnd, endsWithNl = nl >= 0, limit = limit, out = out)
            if (nl < 0) break
            lineStart = nl + 1
        }
        return out
    }

    private fun appendLogicalLine(
        text: String,
        lineStart: Int,
        lineEnd: Int,
        endsWithNl: Boolean,
        limit: Int,
        out: MutableList<ComposerVisualRow>,
    ) {
        if (lineStart == lineEnd) {
            out += ComposerVisualRow("", lineStart, lineEnd, 0, endsWithNl)
            return
        }
        val buf = StringBuilder()
        var rowStart = lineStart
        var cols = 0
        var i = lineStart
        while (i < lineEnd) {
            val cp = text.codePointAt(i)
            val len = Character.charCount(cp)
            val (rendered, w) = displayToken(cp)
            if (cols > 0 && cols + w > limit) {
                out += ComposerVisualRow(buf.toString(), rowStart, i, cols, endsWithHardBreak = false)
                buf.setLength(0); rowStart = i; cols = 0
            }
            buf.append(rendered); cols += w; i += len
        }
        out += ComposerVisualRow(buf.toString(), rowStart, lineEnd, cols, endsWithHardBreak = endsWithNl)
    }

    private fun locateCursor(
        text: String,
        rows: List<ComposerVisualRow>,
        cursor: Int,
        limit: Int,
    ): Pair<Int, Int> {
        for (idx in rows.indices) {
            val row = rows[idx]
            val isLast = idx == rows.lastIndex
            if (cursor in row.startOffset until row.endOffset) {
                return idx to displayWidthBetween(text, row.startOffset, cursor)
            }
            if (cursor == row.endOffset) {
                val stayHere = isLast || row.endsWithHardBreak || row.displayWidth < limit
                if (stayHere) return idx to row.displayWidth
            }
        }
        val lastIdx = rows.lastIndex.coerceAtLeast(0)
        return lastIdx to rows.getOrElse(lastIdx) { ComposerVisualRow("", 0, 0, 0, false) }.displayWidth
    }

    private fun offsetAtColumn(text: String, row: ComposerVisualRow, targetCol: Int, isLastRow: Boolean): Int {
        var i = row.startOffset
        var cols = 0
        var lastCharStart = row.startOffset
        while (i < row.endOffset) {
            val cp = text.codePointAt(i)
            val len = Character.charCount(cp)
            val (_, w) = displayToken(cp)
            if (cols + w > targetCol) return i
            lastCharStart = i
            cols += w
            i += len
        }
        val softWrapped = !isLastRow && !row.endsWithHardBreak && row.endOffset > row.startOffset
        return if (softWrapped) lastCharStart else row.endOffset
    }

    private fun displayWidthBetween(text: String, start: Int, end: Int): Int {
        var i = start
        var cols = 0
        while (i < end) {
            val cp = text.codePointAt(i)
            cols += displayToken(cp).second
            i += Character.charCount(cp)
        }
        return cols
    }

    private fun displayToken(cp: Int): Pair<String, Int> = when {
        cp == '\t'.code -> "  " to 2
        cp < 0x20 || cp == 0x7F || cp in 0x80..0x9F -> " " to 1
        else -> {
            val s = String(Character.toChars(cp))
            s to TuiTheme.displayWidth(s)
        }
    }
}
