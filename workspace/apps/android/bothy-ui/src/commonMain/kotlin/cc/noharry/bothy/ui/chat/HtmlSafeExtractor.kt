package cc.noharry.bothy.ui.chat

/** Semantic block kind extracted safely from untrusted `show_html` page markup. */
internal enum class HtmlBlockKind {
    HEADING,
    BULLET,
    ROW,
    PARAGRAPH,
}

/** One sanitized readable text block for zero-script, zero-network HTML previews. */
internal data class HtmlSafeBlock(
    val kind: HtmlBlockKind,
    val text: String,
)

private val SCRIPT_RE = Regex("<script\\b[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE)
private val STYLE_RE = Regex("<style\\b[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE)
private val IFRAME_RE = Regex("<iframe\\b[^>]*>[\\s\\S]*?</iframe>", RegexOption.IGNORE_CASE)
private val COMMENT_RE = Regex("<!--[\\s\\S]*?-->")
private val BLOCK_RE = Regex("<(h[1-6]|li|tr|p|div|section)[^>]*>([\\s\\S]*?)</\\1>", RegexOption.IGNORE_CASE)
private val INNER_BLOCK_RE = Regex("<(h[1-6]|li|tr|p|div|section)\\b", RegexOption.IGNORE_CASE)
private val BR_RE = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val TABLE_CELL_END_RE = Regex("</t[dh]>", RegexOption.IGNORE_CASE)
private val ANY_TAG_RE = Regex("<[^>]+>")
private val HORIZ_SPACE_RE = Regex("[ \\t]+")
private val TRAILING_PIPE_RE = Regex("\\s*\\|\\s*$")

/**
 * Extracts readable semantic blocks from untrusted HTML without running scripts,
 * executing inline handlers, or loading remote resources.
 */
internal fun extractSafeHtmlBlocks(rawHtml: String): List<HtmlSafeBlock> {
    val cleaned = rawHtml
        .replace(SCRIPT_RE, " ")
        .replace(STYLE_RE, " ")
        .replace(IFRAME_RE, " ")
        .replace(COMMENT_RE, " ")

    val blocks = mutableListOf<HtmlSafeBlock>()
    collectSafeBlocks(cleaned, blocks)

    if (blocks.isEmpty()) {
        val plain = stripHtmlTagsAndEntities(cleaned)
        if (plain.isNotEmpty()) blocks += HtmlSafeBlock(HtmlBlockKind.PARAGRAPH, plain)
    }
    return blocks
}

private fun collectSafeBlocks(markup: String, out: MutableList<HtmlSafeBlock>) {
    for (match in BLOCK_RE.findAll(markup)) {
        val tag = match.groupValues[1].lowercase()
        val inner = match.groupValues[2]
        if ((tag == "div" || tag == "section") && INNER_BLOCK_RE.containsMatchIn(inner)) {
            collectSafeBlocks(inner, out)
            continue
        }
        val text = stripHtmlTagsAndEntities(inner)
        if (text.isEmpty()) continue
        out += HtmlSafeBlock(kind = blockKindForTag(tag), text = text)
    }
}

private fun blockKindForTag(tag: String): HtmlBlockKind = when {
    tag.startsWith('h') -> HtmlBlockKind.HEADING
    tag == "li" -> HtmlBlockKind.BULLET
    tag == "tr" -> HtmlBlockKind.ROW
    else -> HtmlBlockKind.PARAGRAPH
}

internal fun stripHtmlTagsAndEntities(input: String): String = input
    .replace(BR_RE, "\n")
    .replace(TABLE_CELL_END_RE, "  |  ")
    .replace(ANY_TAG_RE, " ")
    .replace("&nbsp;", " ")
    .replace("&amp;", "&")
    .replace("&lt;", "<")
    .replace("&gt;", ">")
    .replace("&quot;", "\"")
    .replace("&#39;", "'")
    .replace(HORIZ_SPACE_RE, " ")
    .replace(TRAILING_PIPE_RE, "")
    .trim()
