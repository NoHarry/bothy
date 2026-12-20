package cc.noharry.bothy.desktop.tools.process

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Non-destructive page returned by [BoundedOutputBuffer.readFrom]. */
data class OutputWindow(
    val text: String,
    val nextOffset: Long,
    val lostChars: Long,
    val hasMore: Boolean,
    val complete: Boolean,
    val encodedLength: Int = text.length,
)

/**
 * Thread-safe bounded retained output ring buffer with stateful incremental UTF-8 decoding (preventing multi-byte
 * split corruption across chunk boundaries) and non-destructive cursor-based reads with surrogate-pair safety and
 * JSON-encoded length budgeting.
 */
class BoundedOutputBuffer(private val maxRetainedChars: Int = 131_072) {
    init {
        require(maxRetainedChars >= 16) { "maxRetainedChars must be at least 16." }
    }

    private val lock = Any()
    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pendingBytes = ByteArray(0)
    private val textBuf = StringBuilder()
    private var retainedStart = 0L
    private var totalWrittenBytes = 0L
    private var finished = false

    fun append(bytes: ByteArray, length: Int) {
        if (length <= 0) return
        synchronized(lock) {
            totalWrittenBytes += length
            val combined = ByteArray(pendingBytes.size + length)
            pendingBytes.copyInto(combined)
            bytes.copyInto(combined, destinationOffset = pendingBytes.size, startIndex = 0, endIndex = length)
            decodeIntoBuffer(combined, endOfInput = false)
        }
    }

    fun finish() {
        synchronized(lock) {
            if (finished) return
            decodeIntoBuffer(pendingBytes, endOfInput = true)
            pendingBytes = ByteArray(0)
            finished = true
        }
    }

    /** Validates that [offset] is in bounds and does not split a retained UTF-16 surrogate pair. */
    fun validateOffset(offset: Long) {
        synchronized(lock) {
            validateOffsetLocked(offset)
        }
    }

    /**
     * Reads up to [maxChars] UTF-16 code units (and at most [maxEncodedChars] JSON-escaped chars) starting at absolute
     * character [offset] without mutating buffer state.
     */
    fun readFrom(
        offset: Long,
        maxChars: Int,
        maxEncodedChars: Int = Int.MAX_VALUE,
    ): OutputWindow {
        require(maxChars > 0) { "maxChars must be positive." }
        require(maxEncodedChars > 0) { "maxEncodedChars must be positive." }
        synchronized(lock) {
            validateOffsetLocked(offset)
            val end = retainedStart + textBuf.length
            val lost = (retainedStart - offset).coerceAtLeast(0L)
            val effectiveStart = maxOf(offset, retainedStart)
            val localStart = (effectiveStart - retainedStart).toInt()
            val available = textBuf.length - localStart
            if (available <= 0) {
                return OutputWindow(
                    text = "",
                    nextOffset = effectiveStart,
                    lostChars = lost,
                    hasMore = false,
                    complete = finished,
                    encodedLength = 0,
                )
            }
            val maxLocalEnd = minOf(textBuf.length, localStart + maxChars)
            var cursor = localStart
            var encodedUsed = 0
            while (cursor < maxLocalEnd) {
                val ch = textBuf[cursor]
                val isPair = Character.isHighSurrogate(ch) &&
                    cursor + 1 < textBuf.length &&
                    Character.isLowSurrogate(textBuf[cursor + 1])
                val stepChars = if (isPair) 2 else 1
                if (cursor + stepChars > maxLocalEnd && cursor > localStart) break
                val stepEncoded = if (isPair) 2 else jsonEncodedCharLength(ch)
                if (encodedUsed + stepEncoded > maxEncodedChars && cursor > localStart) break
                cursor += stepChars
                encodedUsed += stepEncoded
            }
            val slice = textBuf.substring(localStart, cursor)
            val nextOffset = effectiveStart + slice.length
            val hasMore = nextOffset < end
            return OutputWindow(
                text = slice,
                nextOffset = nextOffset,
                lostChars = lost,
                hasMore = hasMore,
                complete = finished && !hasMore,
                encodedLength = encodedUsed,
            )
        }
    }

    fun producedEnd(): Long = synchronized(lock) { retainedStart + textBuf.length }

    /** Non-destructively returns up to the last [maxChars] retained characters (and [maxEncodedChars] JSON-escaped chars, surrogate-safe). */
    fun readTail(maxChars: Int, maxEncodedChars: Int = Int.MAX_VALUE): String {
        require(maxChars > 0) { "maxChars must be positive." }
        require(maxEncodedChars > 0) { "maxEncodedChars must be positive." }
        synchronized(lock) {
            if (textBuf.isEmpty()) return ""
            var cursor = textBuf.length
            var charsUsed = 0
            var encodedUsed = 0
            while (cursor > 0) {
                val isPair = cursor >= 2 &&
                    Character.isLowSurrogate(textBuf[cursor - 1]) &&
                    Character.isHighSurrogate(textBuf[cursor - 2])
                val stepChars = if (isPair) 2 else 1
                val stepEncoded = if (isPair) 2 else jsonEncodedCharLength(textBuf[cursor - 1])
                if (charsUsed + stepChars > maxChars) break
                if (encodedUsed + stepEncoded > maxEncodedChars) break
                cursor -= stepChars
                charsUsed += stepChars
                encodedUsed += stepEncoded
            }
            return textBuf.substring(cursor)
        }
    }

    fun retainedStart(): Long = synchronized(lock) { retainedStart }

    fun totalBytes(): Long = synchronized(lock) { totalWrittenBytes }

    fun isFinished(): Boolean = synchronized(lock) { finished }

    private fun validateOffsetLocked(offset: Long) {
        val end = retainedStart + textBuf.length
        if (offset < 0L || offset > end) {
            throw ProcessValidationException(
                code = ProcessErrorCodes.INVALID_CURSOR,
                message = "Output cursor offset $offset is out of bounds (valid range: 0..$end).",
                hint = "Pass 'next_cursor' returned by a previous tool call, or omit 'cursor' to read from the start.",
            )
        }
        if (offset > retainedStart && offset < end) {
            val local = (offset - retainedStart).toInt()
            if (local > 0 && Character.isLowSurrogate(textBuf[local]) && Character.isHighSurrogate(textBuf[local - 1])) {
                throw ProcessValidationException(
                    code = ProcessErrorCodes.INVALID_CURSOR,
                    message = "Output cursor offset $offset splits a UTF-16 surrogate pair.",
                    hint = "Pass 'next_cursor' returned by a previous tool call.",
                )
            }
        }
    }

    private fun decodeIntoBuffer(input: ByteArray, endOfInput: Boolean) {
        val inBuf = ByteBuffer.wrap(input)
        val outBuf = CharBuffer.allocate(maxOf(64, input.size + 4))
        while (true) {
            outBuf.clear()
            val result = decoder.decode(inBuf, outBuf, endOfInput)
            outBuf.flip()
            if (outBuf.hasRemaining()) appendCharsBounded(outBuf)
            if (!result.isOverflow) break
        }
        if (endOfInput) {
            outBuf.clear()
            decoder.flush(outBuf)
            outBuf.flip()
            if (outBuf.hasRemaining()) appendCharsBounded(outBuf)
            decoder.reset()
        }
        val rem = inBuf.remaining()
        pendingBytes = if (rem > 0) ByteArray(rem).also { inBuf.get(it) } else ByteArray(0)
    }

    private fun appendCharsBounded(chars: CharBuffer) {
        textBuf.append(chars)
        val excess = textBuf.length - maxRetainedChars
        if (excess > 0) {
            val cut = adjustSurrogateBoundary(textBuf, excess)
            textBuf.delete(0, cut)
            retainedStart += cut
        }
    }

    private fun adjustSurrogateBoundary(seq: CharSequence, index: Int): Int {
        if (index <= 0 || index >= seq.length) return index.coerceIn(0, seq.length)
        return if (Character.isLowSurrogate(seq[index])) index + 1 else index
    }

    companion object {
        internal fun jsonEncodedCharLength(ch: Char): Int = when (ch) {
            '"', '\\', '\b', '\u000C', '\n', '\r', '\t' -> 2
            else -> if (ch.code < 0x20) 6 else 1
        }
    }
}
