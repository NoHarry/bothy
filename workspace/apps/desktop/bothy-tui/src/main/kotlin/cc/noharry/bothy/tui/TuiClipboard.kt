package cc.noharry.bothy.tui

import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Cross-platform clipboard writer for Bothy TUI: writes via native OS clipboard utilities
 * (`pbcopy` on macOS, `wl-copy`/`xclip`/`xsel` on Linux, `clip` on Windows) and also builds
 * standard OSC 52 sequences so remote/SSH/modern terminal emulators receive selections seamlessly.
 */
internal object TuiClipboard {
    private const val MAX_OSC52_BYTES = 100_000
    private const val PROCESS_TIMEOUT_MS = 1_500L

    fun copyToSystemClipboard(text: String): Boolean {
        if (text.isEmpty()) return false
        val os = System.getProperty("os.name", "").lowercase()
        val isWin = "win" in os
        val commands = candidateCommands(os)
        for (cmd in commands) {
            if (runClipboardProcess(cmd, text, utf16LeBom = isWin && cmd.firstOrNull() == "clip")) return true
        }
        return false
    }

    fun buildOsc52Sequence(text: String): String? {
        if (text.isEmpty()) return null
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > MAX_OSC52_BYTES) return null
        val encoded = Base64.getEncoder().encodeToString(bytes)
        return "\u001B]52;c;$encoded\u0007"
    }

    private fun candidateCommands(os: String): List<List<String>> = when {
        "mac" in os || "darwin" in os -> listOf(listOf("pbcopy"))
        "win" in os -> listOf(listOf("clip"))
        else -> listOf(
            listOf("wl-copy"),
            listOf("xclip", "-selection", "clipboard"),
            listOf("xsel", "--clipboard", "--input"),
        )
    }

    private fun runClipboardProcess(cmd: List<String>, text: String, utf16LeBom: Boolean = false): Boolean = runCatching {
        val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
        proc.outputStream.use { out ->
            if (utf16LeBom) {
                out.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
                out.write(text.toByteArray(StandardCharsets.UTF_16LE))
            } else {
                out.write(text.toByteArray(StandardCharsets.UTF_8))
            }
            out.flush()
        }
        if (!proc.waitFor(PROCESS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            proc.destroyForcibly()
            return false
        }
        proc.exitValue() == 0
    }.getOrDefault(false)
}
