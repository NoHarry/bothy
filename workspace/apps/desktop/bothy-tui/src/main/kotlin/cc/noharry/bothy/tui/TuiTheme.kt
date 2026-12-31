package cc.noharry.bothy.tui

import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles
import java.util.Locale

/**
 * Refined Bothy / Claude Code / Codex-inspired dark terminal palette & box-drawing helpers.
 * Matches Bothy Desktop's calm emerald + slate identity and degrades cleanly when ANSI is off.
 */
internal class TuiTheme(val ansi: Boolean) {
    private val accentColor = TextColors.rgb("#78d5a3")
    private val brandColor = TextColors.rgb("#78d5a3")
    private val infoColor = TextColors.rgb("#89b4fa")
    private val borderColor = TextColors.rgb("#3a3d46")
    private val mutedColor = TextColors.rgb("#767b89")
    private val subtleColor = TextColors.rgb("#b4bac8")
    private val okColor = TextColors.rgb("#78d5a3")
    private val warnColor = TextColors.rgb("#f0b86e")
    private val errColor = TextColors.rgb("#e87d8c")
    private val codeColor = TextColors.rgb("#c9a6f5")
    private val userBg = TextColors.rgb("#252830").bg
    private val userText = (TextColors.rgb("#eceff4") + userBg)
    private val selBg = TextColors.rgb("#26352e").bg
    private val selText = (TextStyles.bold + TextColors.rgb("#eceff4") + selBg)

    private fun apply(style: TextStyle, s: String): String = if (ansi) style(s) else s

    fun brand(s: String): String = apply(TextStyles.bold + brandColor, s)
    fun accent(s: String): String = apply(accentColor, s)
    fun accentBold(s: String): String = apply(TextStyles.bold + accentColor, s)
    fun info(s: String): String = apply(infoColor, s)
    fun bold(s: String): String = if (ansi) TextStyles.bold(s) else s
    fun dim(s: String): String = apply(mutedColor, s)
    fun subtle(s: String): String = apply(subtleColor, s)
    fun border(s: String): String = apply(borderColor, s)
    fun ok(s: String): String = apply(okColor, s)
    fun warn(s: String): String = apply(warnColor, s)
    fun err(s: String): String = apply(errColor, s)
    fun code(s: String): String = apply(codeColor, s)
    fun italicDim(s: String): String = apply(TextStyles.italic + mutedColor, s)
    fun userBar(s: String): String = apply(userText, s)
    fun selectedRow(s: String): String = apply(selText, s)

    fun rule(width: Int): String = border("─".repeat(width.coerceIn(24, 100)))

    /** Renders a crisp rounded box (`╭─ ... ─╮`) with exact display-width padding. */
    fun box(title: String? = null, lines: List<String>, width: Int): List<String> {
        val inner = (width - 4).coerceAtLeast(16)
        val out = ArrayList<String>(lines.size + 2)
        val top = if (title.isNullOrBlank()) {
            border("╭" + "─".repeat(inner + 2) + "╮")
        } else {
            val cleanTitle = truncatePlain(sanitizeTerminalText(title), (inner - 2).coerceAtLeast(8))
            val titleWidth = displayWidth(cleanTitle)
            val rightLen = (inner - titleWidth - 1).coerceAtLeast(1)
            border("╭─ ") + bold(cleanTitle) + border(" " + "─".repeat(rightLen) + "╮")
        }
        out += top
        for (line in lines) {
            val vis = visibleWidth(line)
            val fitted = if (vis > inner) truncatePlain(stripAnsi(line), inner) else line
            val pad = (inner - visibleWidth(fitted)).coerceAtLeast(0)
            out += border("│ ") + fitted + " ".repeat(pad) + border(" │")
        }
        out += border("╰" + "─".repeat(inner + 2) + "╯")
        return out
    }

    companion object {
        private val ANSI_CSI_REGEX = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")

        fun stripAnsi(s: String): String = ANSI_CSI_REGEX.replace(s, "")

        fun visibleWidth(styled: String): Int = displayWidth(stripAnsi(styled))

        /** East-Asian wide-char aware terminal column width. */
        fun displayWidth(plain: String): Int {
            var w = 0
            var i = 0
            while (i < plain.length) {
                val cp = plain.codePointAt(i)
                i += Character.charCount(cp)
                if (cp < 0x20 || cp == 0x7F) continue
                w += if (isWideCodePoint(cp)) 2 else 1
            }
            return w
        }

        fun truncatePlain(raw: String, maxCols: Int): String {
            if (maxCols <= 0) return ""
            val clean = if (raw.any { it.code < 0x20 || it.code == 0x7F }) {
                raw.map { if (it.code < 0x20 || it.code == 0x7F) ' ' else it }.joinToString("")
            } else raw
            if (displayWidth(clean) <= maxCols) return clean
            if (maxCols <= 1) return "…"
            val sb = StringBuilder()
            var cols = 0
            var i = 0
            while (i < clean.length) {
                val cp = clean.codePointAt(i)
                val cw = if (isWideCodePoint(cp)) 2 else 1
                if (cols + cw > maxCols - 1) break
                sb.appendCodePoint(cp)
                cols += cw
                i += Character.charCount(cp)
            }
            sb.append('…')
            return sb.toString()
        }

        fun formatTokens(count: Int): String = when {
            count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
            count >= 1_000 -> String.format(Locale.US, "%.1fk", count / 1_000.0)
            else -> count.toString()
        }

        fun shortenPath(raw: String, maxCols: Int): String {
            val home = System.getProperty("user.home").orEmpty()
            val pretty = if (home.isNotEmpty() && raw.startsWith(home)) "~" + raw.removePrefix(home) else raw
            if (displayWidth(pretty) <= maxCols) return pretty
            val budget = (maxCols - 1).coerceAtLeast(4)
            var cols = 0
            var idx = pretty.length
            while (idx > 0) {
                val cp = pretty.codePointBefore(idx)
                val len = Character.charCount(cp)
                val w = if (isWideCodePoint(cp)) 2 else 1
                if (cols + w > budget) break
                cols += w
                idx -= len
            }
            return "…" + pretty.substring(idx)
        }

        fun conciseModelError(raw: String?): String {
            if (raw.isNullOrBlank()) return "API key required"
            val cleaned = sanitizeTerminalText(raw).trim()
            return when {
                cleaned.contains("Missing credentials for provider", ignoreCase = true) -> {
                    val envHint = Regex("Set ([A-Z0-9_]+)").find(cleaned)?.groupValues?.get(1)
                    if (envHint != null) "missing $envHint" else "missing API key"
                }
                cleaned.contains("API key env var", ignoreCase = true) -> {
                    val envHint = Regex("'([A-Z0-9_]+)'").find(cleaned)?.groupValues?.get(1)
                    if (envHint != null) "missing $envHint" else "missing API key"
                }
                cleaned.contains("Missing OLLAMA_API_KEY", ignoreCase = true) -> "missing OLLAMA_API_KEY"
                else -> truncatePlain(cleaned, 48)
            }
        }

        private fun isWideCodePoint(cp: Int): Boolean =
            (cp in 0x1100..0x115F) ||
                (cp in 0x2E80..0xA4CF && cp != 0x303F) ||
                (cp in 0xAC00..0xD7A3) ||
                (cp in 0xF900..0xFAFF) ||
                (cp in 0xFE10..0xFE19) ||
                (cp in 0xFE30..0xFE6F) ||
                (cp in 0xFF00..0xFF60) ||
                (cp in 0xFFE0..0xFFE6) ||
                (cp in 0x20000..0x3FFFD)
    }
}
