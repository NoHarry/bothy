package cc.noharry.bothy.tui

/**
 * Lightweight terminal Markdown renderer for assistant output (headings, fenced code blocks,
 * bullet lists, inline `code`, and **bold**). Keeps plain text untouched when ANSI is off.
 */
internal class TuiMarkdown(private val theme: TuiTheme) {
    private val boldRegex = Regex("\\*\\*([^*]+)\\*\\*")
    private val inlineCodeRegex = Regex("`([^`]+)`")

    fun renderBlock(raw: String): String {
        val safe = sanitizeTerminalText(raw)
        if (!theme.ansi) return safe
        val out = StringBuilder()
        var inCode = false
        val lines = safe.split('\n')
        lines.forEachIndexed { idx, line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```")) {
                inCode = !inCode
                if (inCode) {
                    val lang = trimmed.removePrefix("```").trim()
                    val header = if (lang.isNotEmpty()) "╭─ $lang" else "╭─ code"
                    out.append(theme.dim(header))
                } else {
                    out.append(theme.dim("╰───"))
                }
            } else if (inCode) {
                out.append(theme.border("│ ")).append(theme.code(line))
            } else {
                out.append(formatProseLine(line))
            }
            if (idx < lines.lastIndex) out.append('\n')
        }
        return out.toString()
    }

    private fun formatProseLine(line: String): String {
        val trimmed = line.trimStart()
        val indent = line.substring(0, line.length - trimmed.length)
        return when {
            trimmed.startsWith("### ") -> indent + theme.accentBold(trimmed.removePrefix("### "))
            trimmed.startsWith("## ") -> indent + theme.brand(trimmed.removePrefix("## "))
            trimmed.startsWith("# ") -> indent + theme.brand(trimmed.removePrefix("# "))
            trimmed.startsWith("- ") || trimmed.startsWith("* ") ->
                indent + theme.accent("• ") + formatInline(trimmed.substring(2))
            trimmed.startsWith("> ") ->
                indent + theme.border("┃ ") + theme.italicDim(trimmed.removePrefix("> "))
            else -> formatInline(line)
        }
    }

    private fun formatInline(line: String): String {
        val withCode = inlineCodeRegex.replace(line) { m -> theme.code(m.groupValues[1]) }
        return boldRegex.replace(withCode) { m -> theme.bold(m.groupValues[1]) }
    }
}
