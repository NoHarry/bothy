package cc.noharry.bothy.ui.chat

import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

/** Immutable block-level Markdown AST node ready for Compose rendering. */
internal sealed interface MarkdownBlock {
    data class Heading(val level: Int, val inlines: List<MarkdownInline>) : MarkdownBlock
    data class Paragraph(val inlines: List<MarkdownInline>) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class BlockQuote(val blocks: List<MarkdownBlock>) : MarkdownBlock
    data class ListBlock(val ordered: Boolean, val items: List<ListItemBlock>) : MarkdownBlock
    data object HorizontalRule : MarkdownBlock
    data class Table(
        val headers: List<List<MarkdownInline>>,
        val rows: List<List<List<MarkdownInline>>>,
    ) : MarkdownBlock
}

/** One item inside an ordered or unordered Markdown list. */
internal data class ListItemBlock(
    val blocks: List<MarkdownBlock>,
    val checkbox: Boolean? = null,
)

/** Immutable inline Markdown span ready for `AnnotatedString` construction. */
internal sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline
    data class Strong(val children: List<MarkdownInline>) : MarkdownInline
    data class Emphasis(val children: List<MarkdownInline>) : MarkdownInline
    data class Strikethrough(val children: List<MarkdownInline>) : MarkdownInline
    data class InlineCode(val code: String) : MarkdownInline
    data class Link(val children: List<MarkdownInline>, val destination: String) : MarkdownInline
    data object LineBreak : MarkdownInline
}

private val GFM_FLAVOUR = GFMFlavourDescriptor()

/** Parses GFM Markdown text into memoizable [MarkdownBlock] elements using `org.jetbrains:markdown`. */
internal fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    val source = raw.replace("\r\n", "\n").replace('\r', '\n')
    if (source.isBlank()) return emptyList()
    val root = MarkdownParser(GFM_FLAVOUR, cancellationToken = CancellationToken.NonCancellable)
        .buildMarkdownTreeFromString(source as CharSequence)
    return parseChildBlocks(root.children, source)
}

private fun parseChildBlocks(nodes: List<ASTNode>, source: String): List<MarkdownBlock> =
    nodes.mapNotNull { convertBlockNode(it, source) }

private fun convertBlockNode(node: ASTNode, source: String): MarkdownBlock? = when (node.type) {
    MarkdownElementTypes.ATX_1 -> headingBlock(1, node, source)
    MarkdownElementTypes.ATX_2 -> headingBlock(2, node, source)
    MarkdownElementTypes.ATX_3 -> headingBlock(3, node, source)
    MarkdownElementTypes.ATX_4 -> headingBlock(4, node, source)
    MarkdownElementTypes.ATX_5 -> headingBlock(5, node, source)
    MarkdownElementTypes.ATX_6 -> headingBlock(6, node, source)
    MarkdownElementTypes.SETEXT_1 -> headingBlock(1, node, source)
    MarkdownElementTypes.SETEXT_2 -> headingBlock(2, node, source)
    MarkdownElementTypes.PARAGRAPH -> paragraphBlock(node, source)
    MarkdownElementTypes.CODE_FENCE -> codeFenceBlock(node, source)
    MarkdownElementTypes.CODE_BLOCK -> indentedCodeBlock(node, source)
    MarkdownElementTypes.BLOCK_QUOTE -> blockQuoteBlock(node, source)
    MarkdownElementTypes.UNORDERED_LIST -> listBlock(node, source, ordered = false)
    MarkdownElementTypes.ORDERED_LIST -> listBlock(node, source, ordered = true)
    MarkdownTokenTypes.HORIZONTAL_RULE -> MarkdownBlock.HorizontalRule
    GFMElementTypes.TABLE -> tableBlock(node, source)
    MarkdownElementTypes.HTML_BLOCK -> plainTextParagraph(node, source)
    else -> null
}

private fun headingBlock(level: Int, node: ASTNode, source: String): MarkdownBlock.Heading {
    val contentNode = node.children.firstOrNull {
        it.type == MarkdownTokenTypes.ATX_CONTENT || it.type == MarkdownTokenTypes.SETEXT_CONTENT
    }
    val inlines = if (contentNode != null) {
        trimLeadingWhitespace(parseInlines(contentNode.children, source))
    } else {
        listOf(MarkdownInline.Text(node.slice(source).trim().trimStart('#').trim()))
    }
    return MarkdownBlock.Heading(level = level, inlines = inlines)
}

private fun paragraphBlock(node: ASTNode, source: String): MarkdownBlock.Paragraph? {
    val inlines = parseInlines(node.children, source)
    if (inlines.isEmpty()) return null
    return MarkdownBlock.Paragraph(inlines)
}

private fun plainTextParagraph(node: ASTNode, source: String): MarkdownBlock.Paragraph? {
    val text = node.slice(source).trim()
    if (text.isEmpty()) return null
    return MarkdownBlock.Paragraph(listOf(MarkdownInline.Text(text)))
}

private fun codeFenceBlock(node: ASTNode, source: String): MarkdownBlock.CodeBlock {
    val lang = node.children
        .firstOrNull { it.type == MarkdownTokenTypes.FENCE_LANG }
        ?.slice(source)
        ?.trim()
        .orEmpty()
    val codeBuilder = StringBuilder()
    var seenContent = false
    for (child in node.children) {
        when (child.type) {
            MarkdownTokenTypes.CODE_FENCE_CONTENT -> {
                seenContent = true
                codeBuilder.append(child.slice(source))
            }
            MarkdownTokenTypes.EOL -> if (seenContent) codeBuilder.append('\n')
        }
    }
    return MarkdownBlock.CodeBlock(language = lang, code = codeBuilder.toString().trimEnd())
}

private fun indentedCodeBlock(node: ASTNode, source: String): MarkdownBlock.CodeBlock {
    val code = buildString {
        for (child in node.children) {
            when (child.type) {
                MarkdownTokenTypes.CODE_LINE -> append(child.slice(source).removePrefix("    "))
                MarkdownTokenTypes.EOL -> append('\n')
            }
        }
    }.trimEnd()
    return MarkdownBlock.CodeBlock(language = "", code = code)
}

private fun blockQuoteBlock(node: ASTNode, source: String): MarkdownBlock.BlockQuote? {
    val inner = node.children.filter { it.type != MarkdownTokenTypes.BLOCK_QUOTE }
    val blocks = parseChildBlocks(inner, source)
    if (blocks.isEmpty()) {
        val fallback = node.slice(source).lines().joinToString("\n") { it.trimStart().removePrefix(">").trimStart() }.trim()
        if (fallback.isEmpty()) return null
        return MarkdownBlock.BlockQuote(listOf(MarkdownBlock.Paragraph(listOf(MarkdownInline.Text(fallback)))))
    }
    return MarkdownBlock.BlockQuote(blocks)
}

private fun listBlock(node: ASTNode, source: String, ordered: Boolean): MarkdownBlock.ListBlock? {
    val items = node.children
        .filter { it.type == MarkdownElementTypes.LIST_ITEM }
        .map { convertListItem(it, source) }
    if (items.isEmpty()) return null
    return MarkdownBlock.ListBlock(ordered = ordered, items = items)
}

private fun convertListItem(itemNode: ASTNode, source: String): ListItemBlock {
    val checkboxToken = itemNode.children.firstOrNull { it.type == GFMTokenTypes.CHECK_BOX }
    val checkbox = checkboxToken?.slice(source)?.let { it.contains('x', ignoreCase = true) }
    val contentChildren = itemNode.children.filter { child ->
        child.type != MarkdownTokenTypes.LIST_BULLET &&
            child.type != MarkdownTokenTypes.LIST_NUMBER &&
            child.type != GFMTokenTypes.CHECK_BOX
    }
    val blocks = parseChildBlocks(contentChildren, source)
    if (blocks.isNotEmpty()) return ListItemBlock(blocks = blocks, checkbox = checkbox)
    val inlines = trimLeadingWhitespace(parseInlines(contentChildren, source))
    val fallbackBlocks = if (inlines.isNotEmpty()) listOf(MarkdownBlock.Paragraph(inlines)) else emptyList()
    return ListItemBlock(blocks = fallbackBlocks, checkbox = checkbox)
}

private fun tableBlock(node: ASTNode, source: String): MarkdownBlock.Table? {
    val headerNode = node.children.firstOrNull { it.type == GFMElementTypes.HEADER }
    val headers = headerNode?.let { extractTableCells(it, source) }.orEmpty()
    val rows = node.children
        .filter { it.type == GFMElementTypes.ROW }
        .map { extractTableCells(it, source) }
        .filter { it.isNotEmpty() }
    if (headers.isEmpty() && rows.isEmpty()) return null
    return MarkdownBlock.Table(headers = headers, rows = rows)
}

private fun extractTableCells(rowNode: ASTNode, source: String): List<List<MarkdownInline>> =
    rowNode.children
        .filter { it.type == GFMTokenTypes.CELL }
        .map { cell -> trimBoundaryWhitespace(parseInlines(cell.children, source)) }

private fun parseInlines(nodes: List<ASTNode>, source: String): List<MarkdownInline> {
    val out = mutableListOf<MarkdownInline>()
    for (node in nodes) {
        val inline = convertInlineNode(node, source)
        if (inline != null) out += inline
    }
    return out
}

private fun convertInlineNode(node: ASTNode, source: String): MarkdownInline? = when (node.type) {
    MarkdownElementTypes.STRONG -> wrappedInline(node, MarkdownTokenTypes.EMPH, source) { MarkdownInline.Strong(it) }
    MarkdownElementTypes.EMPH -> wrappedInline(node, MarkdownTokenTypes.EMPH, source) { MarkdownInline.Emphasis(it) }
    GFMElementTypes.STRIKETHROUGH -> wrappedInline(node, GFMTokenTypes.TILDE, source) { MarkdownInline.Strikethrough(it) }
    MarkdownElementTypes.CODE_SPAN -> codeSpanInline(node, source)
    MarkdownElementTypes.INLINE_LINK -> linkInline(node, source)
    MarkdownElementTypes.FULL_REFERENCE_LINK,
    MarkdownElementTypes.SHORT_REFERENCE_LINK -> referenceLinkInline(node, source)
    MarkdownElementTypes.AUTOLINK -> autoLinkInline(node, source)
    GFMTokenTypes.GFM_AUTOLINK,
    MarkdownTokenTypes.AUTOLINK,
    MarkdownTokenTypes.EMAIL_AUTOLINK -> {
        val raw = node.slice(source).removePrefix("<").removeSuffix(">")
        MarkdownInline.Link(listOf(MarkdownInline.Text(raw)), raw)
    }
    MarkdownElementTypes.IMAGE -> imageAltInline(node, source)
    MarkdownTokenTypes.HARD_LINE_BREAK -> MarkdownInline.LineBreak
    MarkdownTokenTypes.EOL -> MarkdownInline.LineBreak
    else -> leafOrNestedInline(node, source)
}

private fun wrappedInline(
    node: ASTNode,
    delimiterType: IElementType,
    source: String,
    factory: (List<MarkdownInline>) -> MarkdownInline,
): MarkdownInline? {
    val inner = stripDelimiters(node.children, delimiterType)
    val parsed = parseInlines(inner, source)
    return if (parsed.isEmpty()) null else factory(parsed)
}

private fun stripDelimiters(children: List<ASTNode>, delimiterType: IElementType): List<ASTNode> {
    var start = 0
    var end = children.size
    while (start < end && children[start].type == delimiterType) start++
    while (end > start && children[end - 1].type == delimiterType) end--
    return children.subList(start, end)
}

private fun codeSpanInline(node: ASTNode, source: String): MarkdownInline.InlineCode {
    val inner = stripDelimiters(node.children, MarkdownTokenTypes.BACKTICK)
    val raw = if (inner.isNotEmpty()) {
        source.substring(inner.first().startOffset, inner.last().endOffset)
    } else {
        node.slice(source).trim('`')
    }
    val normalized = if (raw.length >= 2 && raw.startsWith(' ') && raw.endsWith(' ') && raw.any { it != ' ' }) {
        raw.substring(1, raw.length - 1)
    } else {
        raw
    }
    return MarkdownInline.InlineCode(normalized)
}

private fun linkInline(node: ASTNode, source: String): MarkdownInline.Link {
    val textNode = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
    val dest = node.children
        .firstOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }
        ?.slice(source)
        ?.trim()
        .orEmpty()
    val children = extractLinkTextInlines(textNode, source, fallback = dest)
    return MarkdownInline.Link(children = children, destination = dest)
}

private fun referenceLinkInline(node: ASTNode, source: String): MarkdownInline.Link {
    val textNode = node.children.firstOrNull {
        it.type == MarkdownElementTypes.LINK_TEXT || it.type == MarkdownElementTypes.LINK_LABEL
    }
    val children = extractLinkTextInlines(textNode, source, fallback = node.slice(source))
    return MarkdownInline.Link(children = children, destination = "")
}

private fun autoLinkInline(node: ASTNode, source: String): MarkdownInline.Link {
    val raw = node.slice(source).removePrefix("<").removeSuffix(">")
    return MarkdownInline.Link(listOf(MarkdownInline.Text(raw)), raw)
}

private fun imageAltInline(node: ASTNode, source: String): MarkdownInline.Text {
    val textNode = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
    val alt = textNode?.slice(source)?.removePrefix("[")?.removeSuffix("]")?.trim().orEmpty()
    return MarkdownInline.Text(if (alt.isEmpty()) "[image]" else alt)
}

private fun extractLinkTextInlines(
    textNode: ASTNode?,
    source: String,
    fallback: String,
): List<MarkdownInline> {
    if (textNode == null) return listOf(MarkdownInline.Text(fallback))
    val inner = textNode.children.filter {
        it.type != MarkdownTokenTypes.LBRACKET && it.type != MarkdownTokenTypes.RBRACKET
    }
    val parsed = parseInlines(inner, source)
    return parsed.ifEmpty { listOf(MarkdownInline.Text(fallback)) }
}

private fun leafOrNestedInline(node: ASTNode, source: String): MarkdownInline? {
    if (node.children.isEmpty()) {
        val text = node.slice(source)
        return if (text.isEmpty()) null else MarkdownInline.Text(text)
    }
    val nested = parseInlines(node.children, source)
    return when {
        nested.isEmpty() -> null
        nested.size == 1 -> nested.first()
        else -> MarkdownInline.Text(node.slice(source))
    }
}

private fun trimLeadingWhitespace(inlines: List<MarkdownInline>): List<MarkdownInline> {
    val first = inlines.firstOrNull() as? MarkdownInline.Text ?: return inlines
    val trimmed = first.text.trimStart()
    return if (trimmed.isEmpty()) inlines.drop(1) else listOf(MarkdownInline.Text(trimmed)) + inlines.drop(1)
}

private fun trimBoundaryWhitespace(inlines: List<MarkdownInline>): List<MarkdownInline> {
    val list = trimLeadingWhitespace(inlines).toMutableList()
    val last = list.lastOrNull() as? MarkdownInline.Text ?: return list
    val trimmed = last.text.trimEnd()
    if (trimmed.isEmpty()) list.removeAt(list.lastIndex) else list[list.lastIndex] = MarkdownInline.Text(trimmed)
    return list
}

private fun ASTNode.slice(source: String): String {
    val start = startOffset.coerceIn(0, source.length)
    val end = endOffset.coerceIn(start, source.length)
    return source.substring(start, end)
}
