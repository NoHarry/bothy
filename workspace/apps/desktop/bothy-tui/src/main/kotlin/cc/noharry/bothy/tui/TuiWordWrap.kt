package cc.noharry.bothy.tui

/**
 * Word-boundary and CJK-aware terminal soft wrapper that preserves ANSI SGR color/style
 * across wrapped continuation lines and never chops English words mid-word unless wider than [maxCols].
 */
internal object TuiWordWrap {
    private const val RESET = "\u001B[0m"

    fun wrapPlain(text: String, maxCols: Int): List<String> {
        val limit = maxCols.coerceAtLeast(8)
        if (text.isEmpty()) return listOf("")
        val out = mutableListOf<String>()
        for (rawLine in text.split('\n')) {
            if (TuiTheme.displayWidth(rawLine) <= limit) {
                out += rawLine
            } else {
                wrapPlainLine(rawLine, limit, out)
            }
        }
        return out
    }

    fun wrapStyled(styledLine: String, maxCols: Int): List<String> {
        val limit = maxCols.coerceAtLeast(8)
        if (styledLine.isEmpty()) return listOf("")
        val out = mutableListOf<String>()
        for (line in styledLine.split('\n')) {
            if (TuiTheme.visibleWidth(line) <= limit) {
                out += line
            } else {
                wrapStyledSingleLine(line, limit, out)
            }
        }
        return out
    }

    private fun wrapPlainLine(line: String, limit: Int, out: MutableList<String>) {
        val tokens = tokenizePlain(line)
        val cur = StringBuilder()
        var cols = 0
        for (tok in tokens) {
            val tw = TuiTheme.displayWidth(tok)
            if (cols == 0) {
                if (tok.isBlank()) continue
                if (tw <= limit) { cur.append(tok); cols = tw }
                else cols = appendHardSplitPlain(tok, limit, cur, out)
            } else if (cols + tw <= limit) {
                cur.append(tok); cols += tw
            } else {
                out += cur.toString().trimEnd()
                cur.setLength(0); cols = 0
                if (tok.isBlank()) continue
                if (tw <= limit) { cur.append(tok); cols = tw }
                else cols = appendHardSplitPlain(tok, limit, cur, out)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString().trimEnd()
    }

    private fun appendHardSplitPlain(token: String, limit: Int, cur: StringBuilder, out: MutableList<String>): Int {
        var cols = 0
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            val len = Character.charCount(cp)
            val s = token.substring(i, i + len)
            val w = TuiTheme.displayWidth(s)
            if (cols + w > limit && cur.isNotEmpty()) {
                out += cur.toString(); cur.setLength(0); cols = 0
            }
            cur.append(s); cols += w; i += len
        }
        return cols
    }

    private fun tokenizePlain(line: String): List<String> {
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        var mode = 0 // 0=none, 1=space, 2=latin-word
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            val len = Character.charCount(cp)
            val s = line.substring(i, i + len)
            val isSpace = Character.isWhitespace(cp)
            val isWide = TuiTheme.displayWidth(s) > 1
            when {
                isWide -> {
                    if (buf.isNotEmpty()) { out += buf.toString(); buf.setLength(0) }
                    out += s; mode = 0
                }
                isSpace -> {
                    if (mode != 1 && buf.isNotEmpty()) { out += buf.toString(); buf.setLength(0) }
                    buf.append(s); mode = 1
                }
                else -> {
                    if (mode != 2 && buf.isNotEmpty()) { out += buf.toString(); buf.setLength(0) }
                    buf.append(s); mode = 2
                }
            }
            i += len
        }
        if (buf.isNotEmpty()) out += buf.toString()
        return out
    }

    private data class StyledPiece(val text: String, val width: Int, val isSpace: Boolean, val sgrAfter: String)

    private fun wrapStyledSingleLine(line: String, limit: Int, out: MutableList<String>) {
        val pieces = tokenizeStyled(line)
        val cur = StringBuilder()
        var cols = 0
        var activeSgr = ""
        for (p in pieces) {
            if (cols == 0) {
                if (p.isSpace) { activeSgr = p.sgrAfter; continue }
                if (p.width <= limit) {
                    if (activeSgr.isNotEmpty()) cur.append(activeSgr)
                    cur.append(p.text); cols = p.width; activeSgr = p.sgrAfter
                } else {
                    cols = appendHardSplitStyled(p.text, activeSgr, limit, cur, out)
                    activeSgr = p.sgrAfter
                }
            } else if (cols + p.width <= limit) {
                cur.append(p.text); cols += p.width; activeSgr = p.sgrAfter
            } else {
                flushStyledLine(cur, activeSgr, out)
                cols = 0
                if (p.isSpace) { activeSgr = p.sgrAfter; continue }
                if (p.width <= limit) {
                    if (activeSgr.isNotEmpty()) cur.append(activeSgr)
                    cur.append(p.text); cols = p.width; activeSgr = p.sgrAfter
                } else {
                    cols = appendHardSplitStyled(p.text, activeSgr, limit, cur, out)
                    activeSgr = p.sgrAfter
                }
            }
        }
        if (cur.isNotEmpty()) flushStyledLine(cur, activeSgr, out)
    }

    private fun flushStyledLine(cur: StringBuilder, activeSgr: String, out: MutableList<String>) {
        val raw = cur.toString().trimEnd()
        out += if (activeSgr.isNotEmpty() && !raw.endsWith(RESET)) raw + RESET else raw
        cur.setLength(0)
    }

    private fun appendHardSplitStyled(text: String, startSgr: String, limit: Int, cur: StringBuilder, out: MutableList<String>): Int {
        var cols = 0
        var sgr = startSgr
        if (sgr.isNotEmpty()) cur.append(sgr)
        var i = 0
        while (i < text.length) {
            val csiEnd = matchCsiEnd(text, i)
            if (csiEnd > i) {
                val seq = text.substring(i, csiEnd)
                sgr = updateSgr(sgr, seq)
                cur.append(seq); i = csiEnd; continue
            }
            val cp = text.codePointAt(i); val len = Character.charCount(cp)
            val s = text.substring(i, i + len); val w = TuiTheme.displayWidth(s)
            if (cols + w > limit && cur.isNotEmpty()) {
                flushStyledLine(cur, sgr, out); cols = 0
                if (sgr.isNotEmpty()) cur.append(sgr)
            }
            cur.append(s); cols += w; i += len
        }
        return cols
    }

    private fun tokenizeStyled(line: String): List<StyledPiece> {
        val out = mutableListOf<StyledPiece>()
        val buf = StringBuilder()
        var bufWidth = 0
        var mode = 0 // 0=none, 1=space, 2=word
        var sgr = ""
        var i = 0
        fun flush() {
            if (buf.isNotEmpty()) {
                out += StyledPiece(buf.toString(), bufWidth, mode == 1, sgr)
                buf.setLength(0); bufWidth = 0; mode = 0
            }
        }
        while (i < line.length) {
            val csiEnd = matchCsiEnd(line, i)
            if (csiEnd > i) {
                val seq = line.substring(i, csiEnd)
                sgr = updateSgr(sgr, seq)
                buf.append(seq); i = csiEnd; continue
            }
            val cp = line.codePointAt(i); val len = Character.charCount(cp)
            val s = line.substring(i, i + len); val w = TuiTheme.displayWidth(s)
            val isSpace = Character.isWhitespace(cp)
            when {
                w > 1 -> { flush(); buf.append(s); bufWidth = w; mode = 2; flush() }
                isSpace -> { if (mode == 2) flush(); buf.append(s); bufWidth += w; mode = 1 }
                else -> { if (mode == 1) flush(); buf.append(s); bufWidth += w; mode = 2 }
            }
            i += len
        }
        flush()
        return out
    }

    private fun matchCsiEnd(text: String, start: Int): Int {
        if (start + 1 >= text.length || text[start] != '\u001B' || text[start + 1] != '[') return start
        var j = start + 2
        while (j < text.length) {
            if (text[j] in '@'..'~') return j + 1
            j++
        }
        return start
    }

    private fun updateSgr(current: String, seq: String): String = when {
        !seq.endsWith('m') -> current
        seq == RESET || seq == "\u001B[m" -> ""
        else -> current + seq
    }
}
