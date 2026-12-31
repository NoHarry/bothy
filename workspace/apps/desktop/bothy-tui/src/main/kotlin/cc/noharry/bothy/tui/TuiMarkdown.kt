package cc.noharry.bothy.tui

/**
 * Lightweight terminal Markdown renderer for assistant output (headings, fenced code blocks,
 * bullet lists, inline `code`, and **bold**). Keeps plain text untouched when ANSI is off.
 */
internal class TuiMarkdown(private val theme: TuiTheme) {
    private val boldRegex = Regex("\\*\\*([^*]+)\\*\\*")
    private val inlineCodeRegex = Regex("`([^`]+)`")
    private val orderedListRegex = Regex("^(\\d+\\.)\\s+(.*)$")

    fun renderBlock(raw: String): String = renderIncrementalLines(raw, initialInCode = false).first.joinToString("\n")

    /** Renders newline-separated [raw] lines incrementally from [initialInCode], returning rendered lines and ending fence state. */
    fun renderIncrementalLines(raw: String, initialInCode: Boolean): Pair<List<String>, Boolean> {
        val safe = sanitizeTerminalText(raw)
        if (!theme.ansi) return safe.split('\n') to initialInCode
        var inCode = initialInCode
        val lines = safe.split('\n')
        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```")) {
                inCode = !inCode
                if (inCode) {
                    val lang = trimmed.removePrefix("```").trim().ifEmpty { "code" }
                    out += theme.border("╭─ ") + theme.dim(lang)
                } else {
                    out += theme.border("╰───")
                }
            } else if (inCode) {
                out += theme.border("│ ") + theme.code(line)
            } else {
                out += formatProseLine(line)
            }
        }
        return out to inCode
    }

    private fun formatProseLine(line: String): String {
        val trimmed = line.trimStart()
        val indent = line.substring(0, line.length - trimmed.length)
        if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
            return indent + theme.border("────────────────────────────────────")
        }
        orderedListRegex.matchEntire(trimmed)?.let { m ->
            return indent + theme.accent("${m.groupValues[1]} ") + formatInline(m.groupValues[2])
        }
        return when {
            trimmed.startsWith("### ") -> indent + theme.bold(trimmed.removePrefix("### "))
            trimmed.startsWith("## ") -> indent + theme.info(theme.bold(trimmed.removePrefix("## ")))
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
