package cc.noharry.bothy.tui

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal as MordantTerminal
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.jline.reader.Candidate
import org.jline.reader.Completer
import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.reader.LineReaderBuilder
import org.jline.reader.ParsedLine
import org.jline.reader.UserInterruptException
import org.jline.terminal.Terminal as JLineTerminal
import org.jline.terminal.TerminalBuilder

/** Explicit read outcome distinguishing normal input, Ctrl+C cancellation, and EOF. */
sealed interface ConsoleReadResult {
    data class Line(val text: String) : ConsoleReadResult
    data object Interrupted : ConsoleReadResult
    data object Eof : ConsoleReadResult
}

/** Single item displayed inside an interactive Codex/OpenCode-style selector modal. */
data class TuiSelectItem<T>(
    val value: T,
    val label: String,
    val detail: String = "",
    val badge: String = "",
    val active: Boolean = false,
    val badgeOk: Boolean = false,
)

/** Completion suggestion for JLine Tab autocomplete. */
data class TuiCompletion(
    val value: String,
    val description: String = "",
    val group: String = "",
)

/** Terminal I/O abstraction backed by JLine 3 + Mordant in production and an in-memory fake in tests. */
interface TuiConsole : AutoCloseable {
    val ansiEnabled: Boolean
    val isInteractiveTty: Boolean
    val terminalWidth: Int get() = 84

    fun printRaw(text: String)
    fun printlnRaw(text: String = "")
    fun printlnStyled(text: String)
    fun writeMachineOutput(text: String)
    fun readInputLine(prompt: String): ConsoleReadResult
    fun readInputLine(prompt: String, rightPrompt: String?): ConsoleReadResult = readInputLine(prompt)
    fun readSecretLine(prompt: String): ConsoleReadResult = readInputLine(prompt)
    fun setCompletions(items: List<TuiCompletion>) {}
    fun clearScreen() {}
    fun startSpinner(label: String) {}
    fun stopSpinner() {}

    /**
     * Interactive arrow-key + fuzzy-filter modal selector on TTY; falls back to numbered text input
     * in non-TTY / scripted test consoles so all tests remain deterministic.
     */
    fun <T> selectOption(
        title: String,
        items: List<TuiSelectItem<T>>,
        placeholder: String = "Select [number or name, Enter to cancel]: ",
        allowCustomInput: Boolean = false,
        customMapper: ((String) -> T?)? = null,
        hotkeys: Map<Char, T> = emptyMap(),
    ): T? {
        if (items.isEmpty()) return null
        printlnStyled(title)
        items.forEachIndexed { idx, item ->
            val mark = if (item.active) "*" else " "
            val detail = if (item.detail.isNotBlank()) " (${sanitizeTerminalText(item.detail)})" else ""
            val badge = if (item.badge.isNotBlank()) " [${sanitizeTerminalText(item.badge)}]" else ""
            printlnStyled("  $mark ${idx + 1}. ${sanitizeTerminalText(item.label)}$detail$badge")
        }
        return when (val read = readInputLine(placeholder)) {
            ConsoleReadResult.Eof, ConsoleReadResult.Interrupted -> null
            is ConsoleReadResult.Line -> {
                val trimmed = read.text.trim()
                if (trimmed.isEmpty()) return null
                val byNum = trimmed.toIntOrNull()?.let { items.getOrNull(it - 1)?.value }
                if (byNum != null) return byNum
                val canonicalTrimmed = trimmed.lowercase(java.util.Locale.ROOT)
                val byExact = items.firstOrNull { it.label.trim().lowercase(java.util.Locale.ROOT) == canonicalTrimmed }?.value
                if (byExact != null) return byExact
                if (allowCustomInput && customMapper != null) customMapper(trimmed) else null
            }
        }
    }

    fun setInterruptHandler(handler: () -> Unit)
    fun flush()
}

/** Strips ANSI/ESC and C0/C1 control characters (preserving `\n` and `\t`) from untrusted text before terminal display. */
internal fun sanitizeTerminalText(raw: String): String = buildString(raw.length) {
    var i = 0
    while (i < raw.length) {
        val ch = raw[i]
        when {
            ch == '\n' || ch == '\t' -> append(ch)
            ch == '\r' -> append("\\r")
            ch == '\u001B' -> append("\\x1b")
            ch.code < 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F -> {
                append("\\x").append(ch.code.toString(16).padStart(2, '0'))
            }
            else -> append(ch)
        }
        i++
    }
}

/**
 * Production console combining JLine 3 (raw-mode interactive modals, Tab completion, masked secrets,
 * right-prompt status badges, Ctrl+C signal capture) with Mordant (truecolor ANSI rendering)
 * and a dedicated unstyled UTF-8 writer for machine-readable JSON stdout.
 */
class JLineMordantConsole(
    interactive: Boolean = System.console() != null,
) : TuiConsole {
    private val completionRef = AtomicReference<List<TuiCompletion>>(emptyList())
    private val spinnerRunning = AtomicBoolean(false)
    private val spinnerThread = AtomicReference<Thread?>(null)
    private val spinnerLabel = AtomicReference("")
    private val spinnerStartedAt = AtomicReference(0L)

    private val dynamicCompleter = Completer { _: LineReader, line: ParsedLine, candidates: MutableList<Candidate> ->
        val full = line.line()
        val items = completionRef.get()
        if (full.isEmpty() || full.startsWith("/")) {
            for (item in items) {
                if (full.isEmpty() || item.value.startsWith(full, ignoreCase = true)) {
                    candidates.add(
                        Candidate(
                            item.value,
                            item.value,
                            item.group.ifBlank { null },
                            item.description.ifBlank { null },
                            null,
                            null,
                            true,
                        ),
                    )
                }
            }
        }
    }

    private val jlineTerminal: JLineTerminal? = if (interactive) {
        runCatching { TerminalBuilder.builder().system(true).build() }.getOrNull()
    } else {
        null
    }

    internal val rawTerminal: JLineTerminal?
        get() = jlineTerminal

    private val lineReader: LineReader? = jlineTerminal?.let { term ->
        LineReaderBuilder.builder()
            .terminal(term)
            .appName("bothy-tui")
            .completer(dynamicCompleter)
            .build()
            .apply {
                setOpt(LineReader.Option.AUTO_LIST)
                setOpt(LineReader.Option.LIST_PACKED)
                setOpt(LineReader.Option.CASE_INSENSITIVE)
            }
    }

    private val pipedReader: BufferedReader? = if (lineReader == null) {
        BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
    } else {
        null
    }

    private val mordant = MordantTerminal(
        ansiLevel = if (jlineTerminal != null) null else AnsiLevel.NONE,
    )

    private val rawWriter = PrintWriter(OutputStreamWriter(System.out, StandardCharsets.UTF_8), true)

    override val isInteractiveTty: Boolean
        get() = jlineTerminal != null && lineReader != null

    override val ansiEnabled: Boolean
        get() = mordant.terminalInfo.ansiLevel != AnsiLevel.NONE

    override val terminalWidth: Int
        get() = (jlineTerminal?.width ?: 84).takeIf { it >= 40 }?.coerceAtMost(112) ?: 84

    override fun setCompletions(items: List<TuiCompletion>) {
        completionRef.set(items)
    }

    override fun clearScreen() {
        stopSpinner()
        val term = jlineTerminal ?: return
        term.writer().print("\u001B[2J\u001B[H")
        term.flush()
    }

    override fun startSpinner(label: String) {
        if (!isInteractiveTty || !ansiEnabled) return
        spinnerLabel.set(label)
        spinnerStartedAt.set(System.currentTimeMillis())
        if (!spinnerRunning.compareAndSet(false, true)) return
        val theme = TuiTheme(ansi = true)
        val term = jlineTerminal ?: return
        val t = thread(start = true, isDaemon = true, name = "bothy-spinner") {
            val frames = charArrayOf('⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏')
            var idx = 0
            try {
                while (spinnerRunning.get()) {
                    val elapsed = (System.currentTimeMillis() - spinnerStartedAt.get()) / 1000.0
                    val text = "\r\u001B[2K${theme.accent(frames[idx % frames.size].toString())} ${theme.subtle(spinnerLabel.get())} ${theme.dim(String.format(java.util.Locale.US, "(%.1fs · ctrl+c to interrupt)", elapsed))}"
                    term.writer().print(text)
                    term.flush()
                    idx++
                    Thread.sleep(85L)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                term.writer().print("\r\u001B[2K")
                term.flush()
            }
        }
        spinnerThread.set(t)
    }

    override fun stopSpinner() {
        if (!spinnerRunning.compareAndSet(true, false)) return
        val t = spinnerThread.getAndSet(null)
        t?.interrupt()
        runCatching { t?.join(250L) }
        jlineTerminal?.let { term ->
            term.writer().print("\r\u001B[2K")
            term.flush()
        }
    }

    override fun printRaw(text: String) {
        stopSpinner()
        mordant.print(text)
    }

    override fun printlnRaw(text: String) {
        stopSpinner()
        mordant.println(text)
    }

    override fun printlnStyled(text: String) {
        stopSpinner()
        mordant.println(text)
    }

    override fun writeMachineOutput(text: String) {
        stopSpinner()
        // JSON already escapes C0. Preserve machine-readable values while escaping terminal C1 controls.
        rawWriter.println(text.replace(Regex("[\\u007f-\\u009f]")) {
            "\\u" + it.value.single().code.toString(16).padStart(4, '0')
        })
        rawWriter.flush()
    }

    override fun readInputLine(prompt: String): ConsoleReadResult = readInputLine(prompt, null)

    override fun readInputLine(prompt: String, rightPrompt: String?): ConsoleReadResult {
        stopSpinner()
        val reader = lineReader
        if (reader != null) {
            return try {
                ConsoleReadResult.Line(reader.readLine(prompt, rightPrompt, null as org.jline.reader.MaskingCallback?, null))
            } catch (_: EndOfFileException) {
                ConsoleReadResult.Eof
            } catch (_: UserInterruptException) {
                ConsoleReadResult.Interrupted
            }
        }
        if (prompt.isNotEmpty()) printRaw(prompt)
        val line = pipedReader?.readLine() ?: return ConsoleReadResult.Eof
        return ConsoleReadResult.Line(line)
    }

    override fun readSecretLine(prompt: String): ConsoleReadResult {
        stopSpinner()
        val reader = lineReader
        if (reader != null) {
            return try {
                ConsoleReadResult.Line(reader.readLine(prompt, '*'))
            } catch (_: EndOfFileException) {
                ConsoleReadResult.Eof
            } catch (_: UserInterruptException) {
                ConsoleReadResult.Interrupted
            }
        }
        return readInputLine(prompt)
    }

    override fun <T> selectOption(
        title: String,
        items: List<TuiSelectItem<T>>,
        placeholder: String,
        allowCustomInput: Boolean,
        customMapper: ((String) -> T?)?,
        hotkeys: Map<Char, T>,
    ): T? {
        stopSpinner()
        val term = jlineTerminal
        if (term == null || !ansiEnabled || items.isEmpty()) {
            return super.selectOption(title, items, placeholder, allowCustomInput, customMapper, hotkeys)
        }
        return runRawModalSelector(term, title, items, allowCustomInput, customMapper, hotkeys)
    }

    private fun <T> runRawModalSelector(
        term: JLineTerminal,
        title: String,
        items: List<TuiSelectItem<T>>,
        allowCustomInput: Boolean,
        customMapper: ((String) -> T?)?,
        hotkeys: Map<Char, T>,
    ): T? {
        val theme = TuiTheme(ansi = true)
        val writer = term.writer()
        val reader = term.reader()
        val savedAttrs = term.enterRawMode()
        var query = ""
        var selectedIdx = items.indexOfFirst { it.active }.takeIf { it >= 0 } ?: 0
        var renderedLines = 0
        val maxVisible = ((term.height.takeIf { it > 10 } ?: 24) - 9).coerceIn(4, 10)

        fun filtered(): List<TuiSelectItem<T>> {
            val q = query.trim().lowercase()
            if (q.isEmpty()) return items
            return items.filter { it.label.lowercase().contains(q) || it.detail.lowercase().contains(q) }
        }

        fun eraseRendered() {
            if (renderedLines > 0) {
                writer.print("\r\u001B[${renderedLines}A\u001B[J")
                writer.flush()
                renderedLines = 0
            }
        }

        fun draw() {
            eraseRendered()
            val list = filtered()
            if (selectedIdx >= list.size) selectedIdx = (list.size - 1).coerceAtLeast(0)
            val width = terminalWidth.coerceIn(58, 92)
            val inner = width - 4
            val body = mutableListOf<String>()

            val searchHint = when {
                hotkeys.isNotEmpty() -> theme.dim("↑↓ navigate · enter confirm · ${hotkeys.keys.joinToString("/")} shortcut · esc cancel")
                query.isEmpty() -> theme.dim("type to filter…")
                else -> theme.accent(sanitizeTerminalText(query))
            }
            if (hotkeys.isEmpty()) {
                body += "${theme.dim("Filter:")} $searchHint"
                body += theme.border("─".repeat(inner))
            }

            if (list.isEmpty()) {
                val emptyMsg = if (allowCustomInput && query.isNotBlank()) {
                    "Press Enter to use '${sanitizeTerminalText(query)}'"
                } else {
                    "No matching items"
                }
                body += theme.dim("  $emptyMsg")
            } else {
                val scrollStart = when {
                    list.size <= maxVisible -> 0
                    selectedIdx < maxVisible / 2 -> 0
                    selectedIdx > list.size - (maxVisible - maxVisible / 2) -> (list.size - maxVisible).coerceAtLeast(0)
                    else -> selectedIdx - maxVisible / 2
                }
                val slice = list.subList(scrollStart, (scrollStart + maxVisible).coerceAtMost(list.size))
                slice.forEachIndexed { offset, item ->
                    val realIdx = scrollStart + offset
                    val isSel = realIdx == selectedIdx
                    val prefix = if (isSel) "❯ " else if (item.active) "★ " else "  "
                    val badgePlain = item.badge.trim()
                    val badgeCol = if (badgePlain.isEmpty()) 0 else TuiTheme.displayWidth(badgePlain) + 2
                    val maxLeft = (inner - badgeCol - 2).coerceAtLeast(16)
                    val labelPart = sanitizeTerminalText(item.label)
                    val detailPart = if (item.detail.isNotBlank()) "  ${sanitizeTerminalText(item.detail)}" else ""
                    val leftPlain = TuiTheme.truncatePlain("$prefix$labelPart$detailPart", maxLeft)
                    val gap = (inner - TuiTheme.displayWidth(leftPlain) - TuiTheme.displayWidth(badgePlain)).coerceAtLeast(1)
                    val row = if (isSel) {
                        val padded = leftPlain + " ".repeat(gap) + badgePlain
                        val extra = (inner - TuiTheme.displayWidth(padded)).coerceAtLeast(0)
                        theme.selectedRow(padded + " ".repeat(extra))
                    } else {
                        val styledLeft = if (item.active) {
                            theme.accent(prefix) + theme.bold(TuiTheme.truncatePlain(labelPart, maxLeft - 2)) +
                                if (detailPart.isNotBlank()) theme.dim(TuiTheme.truncatePlain(detailPart, (maxLeft - TuiTheme.displayWidth(labelPart) - 2).coerceAtLeast(0))) else ""
                        } else {
                            prefix + TuiTheme.truncatePlain(labelPart, maxLeft - 2) +
                                if (detailPart.isNotBlank()) theme.dim(TuiTheme.truncatePlain(detailPart, (maxLeft - TuiTheme.displayWidth(labelPart) - 2).coerceAtLeast(0))) else ""
                        }
                        val styledBadge = when {
                            badgePlain.isEmpty() -> ""
                            item.badgeOk -> theme.ok(badgePlain)
                            else -> theme.dim(badgePlain)
                        }
                        val actualGap = (inner - TuiTheme.visibleWidth(styledLeft) - TuiTheme.displayWidth(badgePlain)).coerceAtLeast(1)
                        styledLeft + " ".repeat(actualGap) + styledBadge
                    }
                    body += row
                }
                if (list.size > maxVisible) {
                    body += theme.dim("  showing ${scrollStart + 1}-${(scrollStart + slice.size)} of ${list.size}")
                }
            }

            body += ""
            body += if (hotkeys.isNotEmpty()) {
                theme.dim("↑↓ choose · enter confirm · ${hotkeys.keys.joinToString("/")} shortcut · esc cancel")
            } else {
                theme.dim("↑↓ navigate · type to filter · enter select · esc cancel")
            }
            val boxLines = theme.box(title, body, width)
            boxLines.forEach { writer.println(it) }
            writer.flush()
            renderedLines = boxLines.size
        }

        writer.print("\u001B[?25l") // hide cursor
        writer.flush()
        try {
            while (true) {
                draw()
                val ch = reader.read()
                if (ch < 0 || ch == 3 || ch == 4) return null // EOF / Ctrl+C / Ctrl+D
                when (ch) {
                    13, 10 -> { // Enter
                        val list = filtered()
                        if (list.isNotEmpty() && selectedIdx in list.indices) return list[selectedIdx].value
                        if (allowCustomInput && customMapper != null && query.isNotBlank()) return customMapper(query.trim())
                        return null
                    }
                    27 -> { // ESC or ANSI arrow sequence
                        val next = reader.read(35L)
                        if (next == -2 || next < 0) return null // Bare Esc -> cancel
                        if (next == '['.code || next == 'O'.code) {
                            when (val seq = reader.read(35L)) {
                                'A'.code -> { // Up
                                    val sz = filtered().size
                                    if (sz > 0) selectedIdx = if (selectedIdx <= 0) sz - 1 else selectedIdx - 1
                                }
                                'B'.code -> { // Down
                                    val sz = filtered().size
                                    if (sz > 0) selectedIdx = (selectedIdx + 1) % sz
                                }
                                'H'.code -> selectedIdx = 0
                                'F'.code -> selectedIdx = (filtered().size - 1).coerceAtLeast(0)
                                '5'.code, '6'.code -> { // PageUp / PageDown
                                    val isUp = seq == '5'.code
                                    reader.read(35L) // consume '~'
                                    val sz = filtered().size
                                    if (sz > 0) selectedIdx = if (isUp) (selectedIdx - 5).coerceAtLeast(0) else (selectedIdx + 5).coerceAtMost(sz - 1)
                                }
                            }
                        }
                    }
                    16 -> { // Ctrl+P (Up)
                        val sz = filtered().size
                        if (sz > 0) selectedIdx = if (selectedIdx <= 0) sz - 1 else selectedIdx - 1
                    }
                    14 -> { // Ctrl+N (Down)
                        val sz = filtered().size
                        if (sz > 0) selectedIdx = (selectedIdx + 1) % sz
                    }
                    127, 8 -> { // Backspace
                        if (query.isNotEmpty()) {
                            query = query.dropLast(1)
                            selectedIdx = 0
                        }
                    }
                    21 -> { // Ctrl+U clear filter
                        query = ""
                        selectedIdx = 0
                    }
                    else -> if (ch >= 32) {
                        val c = ch.toChar()
                        if (hotkeys.isNotEmpty() && query.isEmpty()) {
                            hotkeys[c.lowercaseChar()]?.let { return it }
                        } else {
                            query += c
                            selectedIdx = 0
                        }
                    }
                }
            }
        } finally {
            eraseRendered()
            writer.print("\u001B[?25h") // restore cursor
            writer.flush()
            runCatching { term.setAttributes(savedAttrs) }
        }
    }

    override fun setInterruptHandler(handler: () -> Unit) {
        jlineTerminal?.handle(JLineTerminal.Signal.INT) { handler() }
    }

    override fun flush() {
        jlineTerminal?.flush()
        rawWriter.flush()
    }

    override fun close() {
        stopSpinner()
        runCatching { jlineTerminal?.close() }
    }
}
