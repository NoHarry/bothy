@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.bothy.client.protocol.BothyClient
import cc.noharry.bothy.client.protocol.USER_STEERING_LABEL
import cc.noharry.bothy.client.protocol.USER_TURN_LABEL
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.protocol.stableItemId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val MAX_CJK_TITLE_LEN = 24
private const val MAX_LATIN_TITLE_LEN = 38
private const val MIN_WORD_BOUNDARY_LEN = 12

private val WHITESPACE_RE = Regex("\\s+")
private val ORDERED_LIST_PREFIX_RE = Regex("^\\d+[.)]\\s+")
private val CHECKBOX_PREFIX_RE = Regex("^\\[[ xX]\\]\\s+")

private val DEFAULT_UNTITLED_TITLES = setOf(
    "new chat",
    "new conversation",
    "new thread",
    "untitled",
    "新对话",
    "未命名",
)

/** Returns true when [title] is blank or a known untitled/new-chat placeholder (case-insensitive). */
fun isDefaultUntitledThreadTitle(title: String?): Boolean {
    val normalized = title?.trim().orEmpty()
    if (normalized.isEmpty()) return true
    return normalized.lowercase() in DEFAULT_UNTITLED_TITLES
}

/**
 * Derives a compact, human-readable thread title from a user's prompt.
 *
 * Strips leading `@path/to/file` mentions, leading markdown headings/bullets/code fences, collapses
 * whitespace/newlines, and truncates cleanly to <= 24 chars (CJK) or <= 38 chars (Latin, preferring
 * a word boundary), appending `…` only when truncated. Returns empty string if nothing meaningful remains.
 */
fun deriveAutoThreadTitle(prompt: String): String {
    val cleaned = cleanPromptForTitle(prompt)
    if (cleaned.isEmpty()) return ""
    val maxLen = if (containsCjk(cleaned)) MAX_CJK_TITLE_LEN else MAX_LATIN_TITLE_LEN
    if (cleaned.length <= maxLen) return cleaned
    return truncateTitle(cleaned, maxLen, preferWordBoundary = !containsCjk(cleaned))
}

private fun cleanPromptForTitle(prompt: String): String {
    var current = prompt.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (current.isEmpty()) return ""
    var iterations = 0
    while (current.isNotEmpty() && iterations < 64) {
        val next = stripOneLeadingToken(current)
        if (next == current) break
        current = next
        iterations++
    }
    if (current.isEmpty()) return ""
    val withoutFences = current.lineSequence()
        .filterNot(::isStandaloneFenceLine)
        .joinToString(" ")
    return WHITESPACE_RE.replace(withoutFences, " ").trim()
}

private fun stripOneLeadingToken(text: String): String {
    val trimmed = text.trimStart()
    if (trimmed.isEmpty()) return ""
    stripLeadingMention(trimmed)?.let { return it }
    stripLeadingCodeFence(trimmed)?.let { return it }
    stripLeadingMarkdownPrefix(trimmed)?.let { return it }
    return trimmed
}

private fun stripLeadingMention(text: String): String? {
    if (!text.startsWith('@')) return null
    var end = 1
    while (end < text.length && !text[end].isWhitespace()) end++
    return text.substring(end).trimStart()
}

private fun stripLeadingCodeFence(text: String): String? {
    val fenceChar = when {
        text.startsWith("```") -> '`'
        text.startsWith("~~~") -> '~'
        else -> return null
    }
    var fenceLen = 0
    while (fenceLen < text.length && text[fenceLen] == fenceChar) fenceLen++
    val newline = text.indexOf('\n')
    if (newline >= 0) return text.substring(newline + 1).trimStart()
    val rest = text.substring(fenceLen).trim()
    val closing = fenceChar.toString().repeat(fenceLen)
    return if (rest.endsWith(closing)) {
        rest.dropLast(closing.length).trim()
    } else {
        ""
    }
}

private fun stripLeadingMarkdownPrefix(text: String): String? {
    if (text.startsWith('#')) {
        var hashes = 0
        while (hashes < text.length && text[hashes] == '#') hashes++
        if (hashes == text.length) return ""
        if (text[hashes].isWhitespace() || hashes >= 2) {
            return text.substring(hashes).trimStart()
        }
    }
    if (text.startsWith('>')) return text.substring(1).trimStart()
    if (text.length >= 2 && text[0] in charArrayOf('-', '*', '+', '•') && text[1].isWhitespace()) {
        val afterBullet = text.substring(2).trimStart()
        val checkbox = CHECKBOX_PREFIX_RE.find(afterBullet)
        return if (checkbox != null) afterBullet.substring(checkbox.range.last + 1).trimStart() else afterBullet
    }
    val ordered = ORDERED_LIST_PREFIX_RE.find(text)
    if (ordered != null) return text.substring(ordered.range.last + 1).trimStart()
    return null
}

private fun isStandaloneFenceLine(line: String): Boolean {
    val t = line.trim()
    if (t.length < 3) return false
    return t.all { it == '`' } || t.all { it == '~' }
}

private fun containsCjk(text: String): Boolean = text.any { ch ->
    val code = ch.code
    code in 0x4E00..0x9FFF ||
        code in 0x3400..0x4DBF ||
        code in 0x3000..0x303F ||
        code in 0x3040..0x30FF ||
        code in 0xAC00..0xD7AF ||
        code in 0xFF00..0xFFEF
}

private fun truncateTitle(text: String, maxLen: Int, preferWordBoundary: Boolean): String {
    var budget = (maxLen - 1).coerceAtLeast(1)
    if (budget < text.length && text[budget - 1].isHighSurrogate()) {
        budget = (budget - 1).coerceAtLeast(1)
    }
    var cut = text.substring(0, budget)
    if (preferWordBoundary && budget < text.length && !text[budget].isWhitespace() && !cut.last().isWhitespace()) {
        val lastSpace = cut.lastIndexOf(' ')
        if (lastSpace >= MIN_WORD_BOUNDARY_LEN) {
            cut = cut.substring(0, lastSpace)
        }
    }
    return cut.trimEnd() + "…"
}

/**
 * Optimistically auto-titles [sessionId] from the sent prompt [text] when the thread is still
 * untitled, updating local [BothyState.sessions] at 0ms and persisting via `session/updateMetadata`.
 * Returns true if an auto-title update was scheduled.
 */
internal suspend fun BothyStore.maybeAutoTitleOnSend(
    client: BothyClient,
    sessionId: String,
    text: String,
    createdSummary: SessionSummaryDto?,
): Boolean {
    val state = currentState
    val summary = state.sessions.firstOrNull { it.sessionId == sessionId } ?: createdSummary
    val eligible = if (summary != null) {
        !summary.userTitleSet && isDefaultUntitledThreadTitle(summary.title)
    } else {
        state.items.none { it is UserMessageItem }
    }
    if (!eligible) return false
    val autoTitle = deriveAutoThreadTitle(text)
    if (autoTitle.isEmpty()) return false
    applyOptimisticAutoTitle(sessionId, autoTitle, summary)
    persistAutoTitleSync(client, sessionId, autoTitle, refreshAfter = createdSummary != null)
    return true
}

/**
 * Self-heals an existing untitled thread whose loaded transcript already contains a user message.
 */
internal fun BothyStore.maybeAutoTitleLoadedSession(
    client: BothyClient,
    sessionId: String,
    readSummary: SessionSummaryDto,
) {
    if (sessionId.isEmpty() || readSummary.userTitleSet || !isDefaultUntitledThreadTitle(readSummary.title)) return
    val state = currentState
    if (state.focusedSessionId != sessionId) return
    val listed = state.sessions.firstOrNull { it.sessionId == sessionId }
    if (listed != null && (listed.userTitleSet || !isDefaultUntitledThreadTitle(listed.title))) return
    val autoTitle = state.items
        .asSequence()
        .filterIsInstance<UserMessageItem>()
        .map { deriveAutoThreadTitle(it.fullText) }
        .firstOrNull { it.isNotEmpty() }
        ?: return
    applyOptimisticAutoTitle(sessionId, autoTitle, listed ?: readSummary)
    scope.launch { persistAutoTitleSync(client, sessionId, autoTitle, refreshAfter = false) }
}

private fun BothyStore.applyOptimisticAutoTitle(
    sessionId: String,
    autoTitle: String,
    fallbackSummary: SessionSummaryDto?,
) {
    val optimistic = (fallbackSummary ?: SessionSummaryDto(sessionId = sessionId)).copy(
        title = autoTitle,
        userTitleSet = false,
    )
    upsertSessionSummary(optimistic)
}

private suspend fun BothyStore.persistAutoTitleSync(
    client: BothyClient,
    sessionId: String,
    autoTitle: String,
    refreshAfter: Boolean,
) {
    val generation = connectGen.load()
    try {
        val updated = client.updateSessionMetadata(
            SessionUpdateMetadataParams(
                sessionId = sessionId,
                title = autoTitle,
                titleIsUserSet = false,
            ),
        )
        if (!isStaleGeneration(generation) && updated.sessionId == sessionId && !updated.title.isNullOrBlank()) {
            upsertSessionSummary(updated)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // Best-effort metadata sync; local optimistic title remains visible.
    }
    if (refreshAfter && !isStaleGeneration(generation)) refreshSessions()
}

internal fun BothyStore.appendOptimisticUserMessage(sessionId: String, text: String, steering: Boolean): String {
    val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
    val rawId = "local-user:$rev"
    val item = UserMessageItem(
        id = stableItemId(rawId),
        rawItemId = rawId,
        label = if (steering) USER_STEERING_LABEL else USER_TURN_LABEL,
        preview = text,
        fullText = text,
        at = kotlin.time.Clock.System.now().toEpochMilliseconds(),
    )
    updateStateImmediate { s ->
        if (s.focusedSessionId != sessionId) s else s.copy(items = s.items + item, transcriptRevision = rev)
    }
    return rawId
}

internal fun BothyStore.bindOptimisticUserTurnId(sessionId: String, rawId: String, turnId: String) {
    if (turnId.isBlank()) return
    updateStateImmediate { s ->
        if (s.focusedSessionId != sessionId) return@updateStateImmediate s
        val updated = s.items.map { item ->
            if (item is UserMessageItem && item.rawItemId == rawId) item.copy(turnId = turnId) else item
        }
        s.copy(items = updated)
    }
}

internal fun BothyStore.removeOptimisticUserMessage(sessionId: String, rawId: String) {
    val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
    updateStateImmediate { s ->
        if (s.focusedSessionId != sessionId) s
        else s.copy(items = s.items.filterNot { it.rawItemId == rawId }, transcriptRevision = rev)
    }
}

internal fun BothyStore.upsertSessionSummary(summary: SessionSummaryDto) {
    if (disposed.load()) return
    updateStateImmediate { s ->
        val exists = s.sessions.any { it.sessionId == summary.sessionId }
        val next = if (exists) {
            s.sessions.map { if (it.sessionId == summary.sessionId) summary else it }
        } else {
            listOf(summary) + s.sessions
        }
        s.copy(sessions = next)
    }
}
