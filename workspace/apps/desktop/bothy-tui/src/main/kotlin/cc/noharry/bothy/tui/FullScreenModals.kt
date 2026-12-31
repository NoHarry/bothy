package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Rendered full-screen frame ready for synchronized diff painting. */
internal data class FullScreenFrame(
    val rows: List<String>,
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean,
)

/** Active floating modal inside the full-screen TUI canvas. */
internal sealed interface FullScreenModal {
    data class Picker(
        val title: String,
        val subtitle: String = "",
        val items: List<TuiSelectItem<String>>,
        val query: String = "",
        val selectedIndex: Int = 0,
        val allowCustomInput: Boolean = false,
        val onConfirm: (String) -> Unit,
        val onCancel: () -> Unit = {},
    ) : FullScreenModal {
        fun filtered(): List<TuiSelectItem<String>> {
            val q = query.trim().lowercase()
            return if (q.isEmpty()) items else items.filter { it.label.lowercase().contains(q) || it.detail.lowercase().contains(q) }
        }
    }

    data class TextPrompt(
        val title: String,
        val subtitle: String,
        val fieldLabel: String,
        val placeholder: String = "",
        val value: String = "",
        val cursor: Int = value.length,
        val masked: Boolean = false,
        val allowEmpty: Boolean = true,
        val footerHint: String = "enter confirm · esc cancel",
        val onConfirm: (String) -> Unit,
        val onCancel: () -> Unit = {},
    ) : FullScreenModal

    data class Approval(
        val request: ApprovalRequestParams,
        val allowSessionRemember: Boolean,
        val selectedIndex: Int = 0,
        val onDecide: (ApprovalDecision) -> Unit,
    ) : FullScreenModal

    data class Loading(
        val title: String,
        val message: String,
        val onCancel: () -> Unit = {},
    ) : FullScreenModal
}

/** Stateless modal overlay renderer shared by [FullScreenTuiModel]. */
internal class FullScreenModalRenderer(private val theme: TuiTheme) {
    private val json = Json { ignoreUnknownKeys = true }

    fun render(active: FullScreenModal, modalWidth: Int, maxHeight: Int, spinnerTick: Int): Pair<List<String>, Pair<Int, Int>?> =
        when (active) {
            is FullScreenModal.Picker -> renderPicker(active, modalWidth, maxHeight)
            is FullScreenModal.TextPrompt -> renderTextPrompt(active, modalWidth)
            is FullScreenModal.Approval -> renderApproval(active, modalWidth, maxHeight)
            is FullScreenModal.Loading -> renderLoading(active, modalWidth, spinnerTick)
        }

    private fun renderLoading(loading: FullScreenModal.Loading, modalWidth: Int, spinnerTick: Int): Pair<List<String>, Pair<Int, Int>?> {
        val inner = modalWidth - 4
        val frame = SPINNER_FRAMES[spinnerTick % SPINNER_FRAMES.size]
        val lines = listOf(
            "${theme.accent(frame.toString())} ${theme.subtle(TuiTheme.truncatePlain(sanitizeTerminalText(loading.message), inner - 3))}",
            "",
            theme.dim("esc cancel"),
        )
        return theme.box(title = loading.title, lines = lines, width = modalWidth) to null
    }

    private fun renderPicker(picker: FullScreenModal.Picker, modalWidth: Int, maxHeight: Int): Pair<List<String>, Pair<Int, Int>?> {
        val inner = modalWidth - 4
        val list = picker.filtered()
        val sel = picker.selectedIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
        val body = mutableListOf<String>()
        if (picker.subtitle.isNotBlank()) body += theme.dim(TuiTheme.truncatePlain(sanitizeTerminalText(picker.subtitle), inner))
        val filterLineIdx = body.size
        val filterText = if (picker.query.isEmpty()) theme.dim("type to filter…") else theme.accent(sanitizeTerminalText(picker.query))
        body += theme.dim("Filter: ") + filterText
        body += theme.border("─".repeat(inner))
        appendPickerRows(body, picker, list, sel, inner, (maxHeight - body.size - 4).coerceIn(3, 10))
        body += ""
        body += theme.dim("↑↓ navigate · type to filter · enter select · esc cancel")
        return theme.box(title = picker.title, lines = body, width = modalWidth) to (1 + filterLineIdx to 10 + TuiTheme.displayWidth(picker.query))
    }

    private fun appendPickerRows(
        body: MutableList<String>,
        picker: FullScreenModal.Picker,
        list: List<TuiSelectItem<String>>,
        sel: Int,
        inner: Int,
        maxItems: Int,
    ) {
        if (list.isEmpty()) {
            val msg = if (picker.allowCustomInput && picker.query.isNotBlank()) "Press Enter to use '${sanitizeTerminalText(picker.query)}'" else "No matches"
            body += theme.dim("  $msg")
            return
        }
        val start = computeWindowStart(list.size, maxItems, sel)
        val slice = list.subList(start, (start + maxItems).coerceAtMost(list.size))
        slice.forEachIndexed { off, item -> body += formatPickerItem(item, start + off == sel, inner) }
        if (list.size > maxItems) body += theme.dim("  ${start + 1}-${start + slice.size} of ${list.size}")
    }

    private fun formatPickerItem(item: TuiSelectItem<String>, isSel: Boolean, inner: Int): String {
        val prefix = if (isSel) "❯ " else if (item.active) "★ " else "  "
        val badge = item.badge.trim()
        val badgeCols = if (badge.isEmpty()) 0 else TuiTheme.displayWidth(badge) + 2
        val maxLeft = (inner - badgeCols - 1).coerceAtLeast(16)
        val label = sanitizeTerminalText(item.label)
        val detail = if (item.detail.isNotBlank()) "  ${sanitizeTerminalText(item.detail)}" else ""
        if (isSel) {
            val leftPlain = TuiTheme.truncatePlain("$prefix$label$detail", maxLeft)
            val gap = (inner - TuiTheme.displayWidth(leftPlain) - TuiTheme.displayWidth(badge)).coerceAtLeast(1)
            val rowPlain = leftPlain + " ".repeat(gap) + badge
            val extra = (inner - TuiTheme.displayWidth(rowPlain)).coerceAtLeast(0)
            return theme.selectedRow(rowPlain + " ".repeat(extra))
        }
        val labelClip = TuiTheme.truncatePlain(label, maxLeft - 2)
        val rem = (maxLeft - 2 - TuiTheme.displayWidth(labelClip)).coerceAtLeast(0)
        val detailClip = if (detail.isNotBlank() && rem > 3) theme.dim(TuiTheme.truncatePlain(detail, rem)) else ""
        val styledLeft = (if (item.active) theme.accent(prefix) + theme.bold(labelClip) else prefix + labelClip) + detailClip
        val styledBadge = when { badge.isEmpty() -> ""; item.badgeOk -> theme.ok(badge); else -> theme.dim(badge) }
        val gap = (inner - TuiTheme.visibleWidth(styledLeft) - TuiTheme.displayWidth(badge)).coerceAtLeast(1)
        return styledLeft + " ".repeat(gap) + styledBadge
    }

    private fun renderTextPrompt(prompt: FullScreenModal.TextPrompt, modalWidth: Int): Pair<List<String>, Pair<Int, Int>?> {
        val inner = modalWidth - 4
        val body = mutableListOf<String>()
        if (prompt.subtitle.isNotBlank()) {
            body += theme.subtle(TuiTheme.truncatePlain(sanitizeTerminalText(prompt.subtitle), inner))
            body += ""
        }
        body += theme.dim(sanitizeTerminalText(prompt.fieldLabel))
        val inputLineIdx = body.size
        val displayVal = if (prompt.masked) "•".repeat(prompt.value.length) else prompt.value
        val avail = (inner - 2).coerceAtLeast(10)
        val (vis, cursorCols) = sliceVisibleInput(displayVal, prompt.cursor, avail)
        val lineVal = if (prompt.value.isEmpty() && prompt.placeholder.isNotBlank()) {
            theme.dim(TuiTheme.truncatePlain(sanitizeTerminalText(prompt.placeholder), avail))
        } else {
            theme.accentBold(sanitizeTerminalText(vis))
        }
        body += theme.accent("❯ ") + lineVal
        body += ""
        body += theme.dim(TuiTheme.truncatePlain(prompt.footerHint, inner))
        return theme.box(title = prompt.title, lines = body, width = modalWidth) to (1 + inputLineIdx to 4 + if (prompt.value.isEmpty()) 0 else cursorCols)
    }

    private fun renderApproval(approval: FullScreenModal.Approval, modalWidth: Int, maxHeight: Int): Pair<List<String>, Pair<Int, Int>?> {
        val inner = modalWidth - 4
        val req = approval.request
        val choices = buildList {
            add("Allow once" to "y")
            if (approval.allowSessionRemember) add("Allow & remember '${sanitizeTerminalText(req.domain)}' for session" to "s")
            add("Deny" to "n")
        }
        val compact = maxHeight < 13
        val baseFixed = 2 + 1 + choices.size + (if (compact) 1 else 4) + (if (req.reason.isNotBlank() && maxHeight >= 9) 1 else 0)
        val argBudget = (maxHeight - baseFixed).coerceIn(1, 8)
        val body = mutableListOf(kv("tool", "${theme.accentBold(sanitizeTerminalText(req.tool))}  ${theme.dim("[${sanitizeTerminalText(req.domain)}]")}"))
        if (req.reason.isNotBlank() && maxHeight >= 9) {
            body += kv("reason", theme.subtle(TuiTheme.truncatePlain(sanitizeTerminalText(req.reason), inner - 12)))
        }
        if (!compact) body += ""
        compactArgs(req.argumentsJson).lineSequence().take(argBudget).forEach { line ->
            body += theme.border("│ ") + theme.code(TuiTheme.truncatePlain(sanitizeTerminalText(line), inner - 3))
        }
        if (!compact) body += ""
        choices.forEachIndexed { idx, (label, key) ->
            val sel = idx == approval.selectedIndex
            val prefix = if (sel) "❯ " else "  "
            val gap = (inner - TuiTheme.displayWidth("$prefix$label") - key.length).coerceAtLeast(1)
            body += if (sel) theme.selectedRow("$prefix$label${" ".repeat(gap)}$key") else "$prefix$label${" ".repeat(gap)}${theme.dim(key)}"
        }
        if (!compact) body += ""
        if (maxHeight >= 8) body += theme.dim("↑↓ choose · enter confirm · y allow · s session · n/esc deny")
        return theme.box(title = "Approval Required", lines = body, width = modalWidth) to null
    }

    private fun compactArgs(rawArgs: String): String {
        val obj = runCatching { json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull() ?: return rawArgs
        val cmd = (obj["command"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (!cmd.isNullOrBlank()) return "$ $cmd"
        val patch = (obj["patch"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return if (!patch.isNullOrBlank()) patch else rawArgs
    }

    private fun kv(label: String, value: String): String = "${theme.dim(label.padEnd(10))} $value"

    companion object {
        val SPINNER_FRAMES = charArrayOf('⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏')

        fun computeWindowStart(size: Int, maxItems: Int, sel: Int): Int = when {
            size <= maxItems -> 0
            sel < maxItems / 2 -> 0
            sel > size - (maxItems - maxItems / 2) -> (size - maxItems).coerceAtLeast(0)
            else -> sel - maxItems / 2
        }

        fun sliceVisibleInput(text: String, cursor: Int, maxCols: Int): Pair<String, Int> {
            val safeCursor = cursor.coerceIn(0, text.length)
            if (TuiTheme.displayWidth(text) <= maxCols) return text to TuiTheme.displayWidth(text.substring(0, safeCursor))
            var start = safeCursor
            var colsBefore = 0
            while (start > 0) {
                val w = TuiTheme.displayWidth(text[start - 1].toString())
                if (colsBefore + w > (maxCols - 2).coerceAtLeast(4)) break
                colsBefore += w; start--
            }
            val sb = StringBuilder()
            var total = 0
            var i = start
            while (i < text.length) {
                val ch = text[i]; val w = TuiTheme.displayWidth(ch.toString())
                if (total + w > maxCols) break
                sb.append(ch); total += w; i++
            }
            return sb.toString() to colsBefore
        }
    }
}
