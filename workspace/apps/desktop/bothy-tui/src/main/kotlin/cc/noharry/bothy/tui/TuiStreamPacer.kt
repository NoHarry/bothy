package cc.noharry.bothy.tui

import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * Age-bounded, zero-shift two-gear reveal pacer for streaming assistant text (UI thread only).
 *
 * - Tiny trickles (<= 4 chars) emit immediately on the next frame with zero added lag.
 * - Moderate bursts glide smoothly at ~50 FPS without abrupt threshold jumps.
 * - Age pressure (>= [MAX_LAG_MILLIS]) or large backlogs smoothly engage CatchUp so queued text
 *   converges promptly instead of lagging behind fast models or stalling on tail characters.
 */
internal class TuiStreamPacer(
    private val clockNanos: () -> Long = System::nanoTime,
) {
    private data class QueueKey(val itemId: String, val attemptId: String?)
    private class QueueChunk(
        val key: QueueKey,
        val text: String,
        val enqueuedAtNanos: Long,
        var offset: Int = 0,
    ) {
        val remaining: Int get() = text.length - offset
    }

    private val chunks = ArrayDeque<QueueChunk>()
    private var totalPendingChars: Int = 0
    private var catchUpMode: Boolean = false

    fun hasPending(): Boolean = totalPendingChars > 0

    fun pendingChars(): Int = totalPendingChars

    fun isCatchUpMode(): Boolean = catchUpMode

    fun oldestAgeMillis(nowNanos: Long = clockNanos()): Long {
        val head = chunks.firstOrNull() ?: return 0L
        return TimeUnit.NANOSECONDS.toMillis((nowNanos - head.enqueuedAtNanos).coerceAtLeast(0L))
    }

    fun enqueue(delta: TuiTraceEvent.TextDelta, nowNanos: Long = clockNanos()) {
        if (delta.text.isEmpty()) return
        chunks.addLast(QueueChunk(QueueKey(delta.itemId, delta.attemptId), delta.text, nowNanos))
        totalPendingChars += delta.text.length
    }

    /** Emits at most one paced visual slice for the current display frame. */
    fun drainFrame(nowNanos: Long = clockNanos(), emit: (TuiTraceEvent.TextDelta) -> Unit): Boolean {
        while (chunks.isNotEmpty() && chunks.first().remaining <= 0) chunks.removeFirst()
        if (chunks.isEmpty()) { totalPendingChars = 0; catchUpMode = false; return false }
        val ageMs = oldestAgeMillis(nowNanos)
        updateGear(totalPendingChars, ageMs)
        var budget = stepCharsFor(totalPendingChars, ageMs)
        var emitted = false
        while (budget > 0 && chunks.isNotEmpty()) {
            val cur = chunks.first()
            if (cur.remaining <= 0) { chunks.removeFirst(); continue }
            val take = safeSliceLength(cur.text, cur.offset, budget)
            val slice = cur.text.substring(cur.offset, cur.offset + take)
            cur.offset += take
            totalPendingChars = (totalPendingChars - take).coerceAtLeast(0)
            if (cur.remaining <= 0) chunks.removeFirst()
            emit(TuiTraceEvent.TextDelta(cur.key.itemId, slice, cur.key.attemptId))
            emitted = true
            budget -= take
        }
        if (totalPendingChars == 0) catchUpMode = false
        return emitted
    }

    /** Immediately flushes all queued text in strict FIFO order. */
    fun flushAll(emit: (TuiTraceEvent.TextDelta) -> Unit): Boolean {
        var emitted = false
        while (chunks.isNotEmpty()) {
            val cur = chunks.removeFirst()
            if (cur.remaining > 0) {
                emit(TuiTraceEvent.TextDelta(cur.key.itemId, cur.text.substring(cur.offset), cur.key.attemptId))
                emitted = true
            }
        }
        totalPendingChars = 0
        catchUpMode = false
        return emitted
    }

    /** Drops any unrendered buffered deltas invalidated by a retry. */
    fun invalidate(attemptId: String?, itemIds: Collection<String>) {
        val idSet = itemIds.toSet()
        chunks.removeAll { (attemptId != null && it.key.attemptId == attemptId) || it.key.itemId in idSet }
        totalPendingChars = chunks.sumOf { it.remaining }
        if (totalPendingChars == 0) catchUpMode = false
    }

    fun clear() {
        chunks.clear()
        totalPendingChars = 0
        catchUpMode = false
    }

    private fun updateGear(backlog: Int, ageMs: Long) {
        if (!catchUpMode && (backlog >= ENTER_CATCH_UP_CHARS || ageMs >= MAX_LAG_MILLIS)) catchUpMode = true
        else if (catchUpMode && backlog <= EXIT_CATCH_UP_CHARS && ageMs < MAX_LAG_MILLIS / 2) catchUpMode = false
    }

    private fun stepCharsFor(backlog: Int, ageMs: Long): Int = when {
        backlog <= 4 -> backlog
        ageMs >= SEVERE_LAG_MILLIS -> backlog
        catchUpMode -> ceil(backlog / 2.5).toInt().coerceAtLeast(12)
        ageMs >= MAX_LAG_MILLIS / 2 -> ceil(backlog / 3.5).toInt().coerceAtLeast(4)
        else -> ceil(backlog / 5.0).toInt().coerceAtLeast(2)
    }

    private fun safeSliceLength(text: String, offset: Int, requested: Int): Int {
        val avail = text.length - offset
        if (requested >= avail) return avail
        var len = requested.coerceAtLeast(1)
        if (offset + len < text.length && text[offset + len - 1].isHighSurrogate()) len++
        return len.coerceAtMost(avail)
    }

    companion object {
        private const val ENTER_CATCH_UP_CHARS = 120
        private const val EXIT_CATCH_UP_CHARS = 16
        private const val MAX_LAG_MILLIS = 120L
        private const val SEVERE_LAG_MILLIS = 220L
    }
}

/** Terminal item/attempt lifecycle guard preventing late or invalidated deltas from polluting UI state. */
internal class TurnEventLifecycle {
    val invalidatedAttempts = mutableSetOf<String>()
    val invalidatedItemIds = mutableSetOf<String>()
    val completedReasoningIds = mutableSetOf<String>()
    val completedAssistantIds = mutableSetOf<String>()
    val completedToolIds = mutableSetOf<String>()
    val streamedItemsByAttempt = mutableMapOf<String, MutableSet<String>>()

    fun clear() {
        invalidatedAttempts.clear(); invalidatedItemIds.clear()
        completedReasoningIds.clear(); completedAssistantIds.clear(); completedToolIds.clear()
        streamedItemsByAttempt.clear()
    }

    fun isInvalidated(itemId: String, attemptId: String?): Boolean =
        itemId in invalidatedItemIds || (!attemptId.isNullOrBlank() && attemptId in invalidatedAttempts)

    fun acceptsReasoningDelta(itemId: String, attemptId: String?): Boolean =
        !isInvalidated(itemId, attemptId) && itemId !in completedReasoningIds && itemId !in completedAssistantIds

    fun acceptsAssistantDelta(itemId: String, attemptId: String?): Boolean =
        !isInvalidated(itemId, attemptId) && itemId !in completedAssistantIds

    fun recordStreamed(attemptId: String?, itemId: String) {
        if (!attemptId.isNullOrBlank()) streamedItemsByAttempt.getOrPut(attemptId) { mutableSetOf() }.add(itemId)
    }

    fun recordInvalidated(attemptId: String, itemIds: List<String>): Set<String> {
        if (attemptId.isNotBlank()) invalidatedAttempts += attemptId
        val all = itemIds.toSet() + streamedItemsByAttempt.remove(attemptId).orEmpty()
        invalidatedItemIds += all
        return all
    }
}
