package cc.noharry.bothy.tui

import org.jline.utils.NonBlockingReader

/** Decoded raw terminal input event (keyboard, bracketed paste, and SGR mouse wheel). */
internal sealed interface TuiKeyEvent {
    data class CharInput(val ch: Char) : TuiKeyEvent
    data class Paste(val text: String) : TuiKeyEvent
    data object Enter : TuiKeyEvent
    data object NewLine : TuiKeyEvent
    data object Tab : TuiKeyEvent
    data object Backspace : TuiKeyEvent
    data object Delete : TuiKeyEvent
    data object Escape : TuiKeyEvent
    data object Up : TuiKeyEvent
    data object Down : TuiKeyEvent
    data object Left : TuiKeyEvent
    data object Right : TuiKeyEvent
    data object Home : TuiKeyEvent
    data object End : TuiKeyEvent
    data object PageUp : TuiKeyEvent
    data object PageDown : TuiKeyEvent
    data object CtrlC : TuiKeyEvent
    data object CtrlD : TuiKeyEvent
    data object CtrlL : TuiKeyEvent
    data object CtrlU : TuiKeyEvent
    data object CtrlW : TuiKeyEvent
    data object CtrlA : TuiKeyEvent
    data object CtrlB : TuiKeyEvent
    data object CtrlE : TuiKeyEvent
    data object CtrlN : TuiKeyEvent
    data object CtrlO : TuiKeyEvent
    data object CtrlP : TuiKeyEvent
    data object CtrlT : TuiKeyEvent
    data class MouseWheelUp(val lines: Int = 3) : TuiKeyEvent
    data class MouseWheelDown(val lines: Int = 3) : TuiKeyEvent
    data class MouseLeftPress(val col: Int, val row: Int) : TuiKeyEvent
    data class MouseLeftDrag(val col: Int, val row: Int) : TuiKeyEvent
    data class MouseLeftRelease(val col: Int, val row: Int) : TuiKeyEvent
    data object Ignored : TuiKeyEvent
    data object Timeout : TuiKeyEvent
    data object Eof : TuiKeyEvent
}

/**
 * Decodes ANSI / VT / ConPTY raw input sequences (arrows, Home/End, PgUp/PgDn, bracketed paste,
 * SGR mouse wheel) cleanly across Windows Terminal, PowerShell, macOS, and Linux.
 */
internal object TuiKeyReader {
    private const val ESC_TIMEOUT_MS = 35L

    fun readNext(reader: NonBlockingReader, pollTimeoutMs: Long = 50L): TuiKeyEvent {
        val ch = reader.read(pollTimeoutMs)
        if (ch == NonBlockingReader.READ_EXPIRED) return TuiKeyEvent.Timeout
        if (ch == NonBlockingReader.EOF || ch < 0) return TuiKeyEvent.Eof
        return when (ch) {
            13 -> TuiKeyEvent.Enter
            10 -> TuiKeyEvent.NewLine
            9 -> TuiKeyEvent.Tab
            127, 8 -> TuiKeyEvent.Backspace
            3 -> TuiKeyEvent.CtrlC
            4 -> TuiKeyEvent.CtrlD
            1 -> TuiKeyEvent.CtrlA
            2 -> TuiKeyEvent.CtrlB
            5 -> TuiKeyEvent.CtrlE
            12 -> TuiKeyEvent.CtrlL
            14 -> TuiKeyEvent.CtrlN
            15 -> TuiKeyEvent.CtrlO
            16 -> TuiKeyEvent.CtrlP
            20 -> TuiKeyEvent.CtrlT
            21 -> TuiKeyEvent.CtrlU
            23 -> TuiKeyEvent.CtrlW
            27 -> readEscapeSequence(reader)
            else -> if (ch >= 32) TuiKeyEvent.CharInput(ch.toChar()) else TuiKeyEvent.Ignored
        }
    }

    private fun readEscapeSequence(reader: NonBlockingReader): TuiKeyEvent {
        val second = reader.read(ESC_TIMEOUT_MS)
        if (second == NonBlockingReader.READ_EXPIRED || second < 0) return TuiKeyEvent.Escape
        if (second == 13 || second == 10) return TuiKeyEvent.NewLine
        if (second == 'O'.code) return readSs3Sequence(reader)
        if (second != '['.code) return TuiKeyEvent.Ignored
        return readCsiSequence(reader)
    }

    private fun readSs3Sequence(reader: NonBlockingReader): TuiKeyEvent = when (reader.read(ESC_TIMEOUT_MS)) {
        'A'.code -> TuiKeyEvent.Up
        'B'.code -> TuiKeyEvent.Down
        'C'.code -> TuiKeyEvent.Right
        'D'.code -> TuiKeyEvent.Left
        'H'.code -> TuiKeyEvent.Home
        'F'.code -> TuiKeyEvent.End
        else -> TuiKeyEvent.Ignored
    }

    private fun readCsiSequence(reader: NonBlockingReader): TuiKeyEvent {
        val params = StringBuilder()
        var finalByte = -1
        for (i in 0 until 24) {
            val b = reader.read(ESC_TIMEOUT_MS)
            if (b < 0) break
            if (b in 0x40..0x7E) {
                finalByte = b
                break
            }
            params.append(b.toChar())
        }
        if (finalByte < 0) return TuiKeyEvent.Ignored
        val p = params.toString()
        if (p.startsWith("<")) return decodeSgrMouse(p, finalByte)
        if (finalByte == 'M'.code && p.isEmpty()) return decodeX10Mouse(reader)
        if (finalByte == '~'.code && p == "200") return readBracketedPaste(reader)
        return decodeCsiKey(p, finalByte)
    }

    private fun decodeCsiKey(p: String, finalByte: Int): TuiKeyEvent = when (finalByte) {
        'A'.code -> if (p.endsWith(";3") || p.endsWith(";5")) TuiKeyEvent.MouseWheelUp(1) else TuiKeyEvent.Up
        'B'.code -> if (p.endsWith(";3") || p.endsWith(";5")) TuiKeyEvent.MouseWheelDown(1) else TuiKeyEvent.Down
        'C'.code -> TuiKeyEvent.Right
        'D'.code -> TuiKeyEvent.Left
        'H'.code -> TuiKeyEvent.Home
        'F'.code -> TuiKeyEvent.End
        'u'.code -> decodeCsiUKey(p)
        '~'.code -> decodeTildeKey(p)
        else -> TuiKeyEvent.Ignored
    }

    private fun decodeCsiUKey(p: String): TuiKeyEvent = when {
        p == "13" -> TuiKeyEvent.Enter
        p.startsWith("13;") -> TuiKeyEvent.NewLine
        else -> TuiKeyEvent.Ignored
    }

    private fun decodeTildeKey(p: String): TuiKeyEvent {
        if ((p.startsWith("27;") && p.endsWith(";13")) || p.startsWith("13;")) return TuiKeyEvent.NewLine
        return when (p.substringBefore(';')) {
            "1", "7" -> TuiKeyEvent.Home
            "3" -> TuiKeyEvent.Delete
            "4", "8" -> TuiKeyEvent.End
            "5" -> TuiKeyEvent.PageUp
            "6" -> TuiKeyEvent.PageDown
            else -> TuiKeyEvent.Ignored
        }
    }

    private fun decodeSgrMouse(p: String, finalByte: Int): TuiKeyEvent {
        val parts = p.removePrefix("<").split(';')
        val btn = parts.getOrNull(0)?.toIntOrNull() ?: return TuiKeyEvent.Ignored
        val col = (parts.getOrNull(1)?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val row = (parts.getOrNull(2)?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val base = btn and 0x43
        val isMotion = (btn and 32) != 0
        return when {
            base == 64 -> TuiKeyEvent.MouseWheelUp(3)
            base == 65 -> TuiKeyEvent.MouseWheelDown(3)
            base == 0 && finalByte == 'm'.code -> TuiKeyEvent.MouseLeftRelease(col, row)
            base == 0 && isMotion -> TuiKeyEvent.MouseLeftDrag(col, row)
            base == 0 && finalByte == 'M'.code -> TuiKeyEvent.MouseLeftPress(col, row)
            else -> TuiKeyEvent.Ignored
        }
    }

    private fun decodeX10Mouse(reader: NonBlockingReader): TuiKeyEvent {
        val cb = reader.read(ESC_TIMEOUT_MS)
        val cx = reader.read(ESC_TIMEOUT_MS)
        val cy = reader.read(ESC_TIMEOUT_MS)
        if (cb < 32 || cx < 0 || cy < 0) return TuiKeyEvent.Ignored
        val raw = cb - 32
        val col = (cx - 32).coerceAtLeast(1)
        val row = (cy - 32).coerceAtLeast(1)
        val base = raw and 0x43
        val isMotion = (raw and 32) != 0
        return when {
            base == 64 -> TuiKeyEvent.MouseWheelUp(3)
            base == 65 -> TuiKeyEvent.MouseWheelDown(3)
            base == 3 -> TuiKeyEvent.MouseLeftRelease(col, row)
            base == 0 && isMotion -> TuiKeyEvent.MouseLeftDrag(col, row)
            base == 0 -> TuiKeyEvent.MouseLeftPress(col, row)
            else -> TuiKeyEvent.Ignored
        }
    }

    private fun readBracketedPaste(reader: NonBlockingReader): TuiKeyEvent {
        val sb = StringBuilder()
        val endSeq = "\u001B[201~"
        while (sb.length < 131_072) {
            val ch = reader.read(200L)
            if (ch < 0) break
            sb.append(ch.toChar())
            if (sb.endsWith(endSeq)) {
                sb.setLength(sb.length - endSeq.length)
                break
            }
        }
        return TuiKeyEvent.Paste(sb.toString().replace("\r\n", "\n").replace('\r', '\n'))
    }
}
