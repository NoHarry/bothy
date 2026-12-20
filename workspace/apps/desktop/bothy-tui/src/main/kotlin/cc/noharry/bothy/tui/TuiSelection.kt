package cc.noharry.bothy.tui

/** 1-based terminal grid cell coordinate (`row` >= 1, `col` >= 1). */
internal data class TuiCellPos(val row: Int, val col: Int)

/** Active or recently completed mouse drag selection over the rendered terminal frame. */
internal data class TuiSelectionState(
    val anchor: TuiCellPos,
    val focus: TuiCellPos,
    val dragging: Boolean = true,
) {
    val isEmpty: Boolean get() = anchor == focus

    fun normalized(): Pair<TuiCellPos, TuiCellPos> =
        if (anchor.row < focus.row || (anchor.row == focus.row && anchor.col <= focus.col)) anchor to focus else focus to anchor
}

/**
 * Pure, ANSI- and CJK-wide-character-aware terminal text selection engine:
 * overlays crisp selection highlight onto styled rows without shifting column widths,
 * and extracts clean plain text trimmed of trailing terminal padding.
 */
internal object TuiSelection {
    private const val HIGHLIGHT_ANSI = "\u001B[0m\u001B[48;2;42;84;68;38;2;245;250;247m"
    private const val RESET_ANSI = "\u001B[0m"

    fun applyHighlight(rows: List<String>, selection: TuiSelectionState?, ansi: Boolean = true): List<String> {
        if (!ansi || selection == null || selection.isEmpty) return rows
        val (start, end) = selection.normalized()
        return rows.mapIndexed { idx, row ->
            val rowNum = idx + 1
            if (rowNum < start.row || rowNum > end.row) return@mapIndexed row
            val colStart = if (rowNum == start.row) start.col else 1
            val colEnd = if (rowNum == end.row) end.col else Int.MAX_VALUE
            highlightRow(row, colStart, colEnd)
        }
    }

    fun extractText(rows: List<String>, selection: TuiSelectionState?): String {
        if (selection == null || selection.isEmpty || rows.isEmpty()) return ""
        val (start, end) = selection.normalized()
        val firstRow = start.row.coerceIn(1, rows.size)
        val lastRow = end.row.coerceIn(1, rows.size)
        val lines = ArrayList<String>(lastRow - firstRow + 1)
        for (rowNum in firstRow..lastRow) {
            val plain = TuiTheme.stripAnsi(rows[rowNum - 1])
            val colStart = if (rowNum == start.row) start.col else 1
            val colEnd = if (rowNum == end.row) end.col else Int.MAX_VALUE
            lines += slicePlainColumns(plain, colStart, colEnd).trimEnd()
        }
        while (lines.isNotEmpty() && lines.last().isEmpty()) lines.removeAt(lines.lastIndex)
        stripSharedLayoutMargin(lines, start.col - 1)
        return lines.joinToString("\n")
    }

    private fun stripSharedLayoutMargin(lines: MutableList<String>, maxMargin: Int) {
        if (lines.size <= 1 || maxMargin <= 0) return
        val minIndent = lines.drop(1)
            .filter { it.isNotEmpty() }
            .minOfOrNull { line -> line.takeWhile { it == ' ' }.length }
            ?: return
        val strip = minOf(maxMargin, minIndent)
        if (strip <= 0) return
        for (idx in 1 until lines.size) {
            if (lines[idx].length >= strip) lines[idx] = lines[idx].substring(strip)
        }
    }

    fun formatCopyToast(copiedText: String): String {
        val lineCount = copiedText.count { it == '\n' } + 1
        return if (lineCount > 1) "✓ Copied $lineCount lines" else "✓ Copied ${copiedText.length} chars"
    }

    private fun highlightRow(row: String, colStart: Int, colEnd: Int): String {
        if (colEnd < colStart) return row
        val out = StringBuilder(row.length + 32)
        val activeSgr = StringBuilder()
        var inSel = false
        var col = 1
        var i = 0
        while (i < row.length) {
            val csiEnd = matchCsiEnd(row, i)
            if (csiEnd > i) {
                val seq = row.substring(i, csiEnd)
                trackSgrState(activeSgr, seq)
                if (!inSel) out.append(seq)
                i = csiEnd
                continue
            }
            val cp = row.codePointAt(i)
            val charCount = Character.charCount(cp)
            val w = codePointWidth(cp)
            val selected = w > 0 && (col + w - 1) >= colStart && col <= colEnd
            if (selected && !inSel) {
                out.append(HIGHLIGHT_ANSI)
                inSel = true
            } else if (!selected && inSel) {
                out.append(RESET_ANSI).append(activeSgr)
                inSel = false
            }
            out.append(row, i, i + charCount)
            col += w
            i += charCount
        }
        if (inSel) out.append(RESET_ANSI).append(activeSgr)
        return out.toString()
    }

    private fun slicePlainColumns(plain: String, colStart: Int, colEnd: Int): String {
        if (colEnd < colStart || plain.isEmpty()) return ""
        val out = StringBuilder()
        var col = 1
        var i = 0
        while (i < plain.length) {
            val cp = plain.codePointAt(i)
            val charCount = Character.charCount(cp)
            val w = codePointWidth(cp)
            if (w > 0 && (col + w - 1) >= colStart && col <= colEnd) {
                out.append(plain, i, i + charCount)
            }
            col += w
            if (col > colEnd) break
            i += charCount
        }
        return out.toString()
    }

    private fun matchCsiEnd(text: String, start: Int): Int {
        if (start + 1 >= text.length || text[start] != '\u001B' || text[start + 1] != '[') return start
        var j = start + 2
        while (j < text.length) {
            val c = text[j]
            if (c in '@'..'~') return j + 1
            j++
        }
        return start
    }

    private fun trackSgrState(activeSgr: StringBuilder, seq: String) {
        if (!seq.endsWith('m')) return
        if (seq == "\u001B[0m" || seq == "\u001B[m") {
            activeSgr.setLength(0)
        } else {
            activeSgr.append(seq)
        }
    }

    private fun codePointWidth(cp: Int): Int =
        if (cp < 0x20 || cp == 0x7F) 0 else TuiTheme.displayWidth(String(Character.toChars(cp)))
}
