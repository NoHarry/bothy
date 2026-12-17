package cc.noharry.bothy.tui

import org.jline.utils.NonBlockingReader

/** Decoded raw terminal input event (keyboard, bracketed paste, and SGR mouse wheel). */
internal sealed interface TuiKeyEvent {
    data class CharInput(val ch: Char) : TuiKeyEvent
    data class Paste(val text: String) : TuiKeyEvent
    data object Enter : TuiKeyEvent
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
    data object CtrlE : TuiKeyEvent
    data object CtrlN : TuiKeyEvent
    data object CtrlP : TuiKeyEvent
    data class MouseWheelUp(val lines: Int = 3) : TuiKeyEvent
    data class MouseWheelDown(val lines: Int = 3) : TuiKeyEvent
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
            13, 10 -> TuiKeyEvent.Enter
            9 -> TuiKeyEvent.Tab
            127, 8 -> TuiKeyEvent.Backspace
            3 -> TuiKeyEvent.CtrlC
            4 -> TuiKeyEvent.CtrlD
            1 -> TuiKeyEvent.CtrlA
            5 -> TuiKeyEvent.CtrlE
            12 -> TuiKeyEvent.CtrlL
            14 -> TuiKeyEvent.CtrlN
            16 -> TuiKeyEvent.CtrlP
            21 -> TuiKeyEvent.CtrlU
            23 -> TuiKeyEvent.CtrlW
            27 -> readEscapeSequence(reader)
            else -> if (ch >= 32) TuiKeyEvent.CharInput(ch.toChar()) else TuiKeyEvent.Ignored
        }
    }

    private fun readEscapeSequence(reader: NonBlockingReader): TuiKeyEvent {
        val second = reader.read(ESC_TIMEOUT_MS)
        if (second == NonBlockingReader.READ_EXPIRED || second < 0) return TuiKeyEvent.Escape
        if (second == 'O'.code) {
            return when (reader.read(ESC_TIMEOUT_MS)) {
                'A'.code -> TuiKeyEvent.Up
                'B'.code -> TuiKeyEvent.Down
                'C'.code -> TuiKeyEvent.Right
                'D'.code -> TuiKeyEvent.Left
                'H'.code -> TuiKeyEvent.Home
                'F'.code -> TuiKeyEvent.End
                else -> TuiKeyEvent.Ignored
            }
        }
        if (second != '['.code) return TuiKeyEvent.Ignored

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

        // SGR Mouse sequence: ESC [ < btn ; x ; y M/m
        if (p.startsWith("<")) {
            val btn = p.removePrefix("<").substringBefore(';').toIntOrNull()
            return when (btn?.and(0x43)) {
                64 -> TuiKeyEvent.MouseWheelUp(3)
                65 -> TuiKeyEvent.MouseWheelDown(3)
                else -> TuiKeyEvent.Ignored
            }
        }

        // X10 / JLine NativeWinSysTerminal mouse sequence: ESC [ M <cb> <cx> <cy>
        if (finalByte == 'M'.code && p.isEmpty()) {
            val cb = reader.read(ESC_TIMEOUT_MS)
            val cx = reader.read(ESC_TIMEOUT_MS)
            val cy = reader.read(ESC_TIMEOUT_MS)
            if (cb < 32 || cx < 0 || cy < 0) return TuiKeyEvent.Ignored
            val btn = (cb - 32) and 0x43
            return when (btn) {
                64 -> TuiKeyEvent.MouseWheelUp(3)
                65 -> TuiKeyEvent.MouseWheelDown(3)
                else -> TuiKeyEvent.Ignored
            }
        }

        // Bracketed paste start: ESC [ 200 ~
        if (finalByte == '~'.code && p == "200") {
            return readBracketedPaste(reader)
        }

        return when (finalByte) {
            'A'.code -> if (p.endsWith(";3") || p.endsWith(";5")) TuiKeyEvent.MouseWheelUp(1) else TuiKeyEvent.Up
            'B'.code -> if (p.endsWith(";3") || p.endsWith(";5")) TuiKeyEvent.MouseWheelDown(1) else TuiKeyEvent.Down
            'C'.code -> TuiKeyEvent.Right
            'D'.code -> TuiKeyEvent.Left
            'H'.code -> TuiKeyEvent.Home
            'F'.code -> TuiKeyEvent.End
            '~'.code -> when (p.substringBefore(';')) {
                "1", "7" -> TuiKeyEvent.Home
                "3" -> TuiKeyEvent.Delete
                "4", "8" -> TuiKeyEvent.End
                "5" -> TuiKeyEvent.PageUp
                "6" -> TuiKeyEvent.PageDown
                else -> TuiKeyEvent.Ignored
            }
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
