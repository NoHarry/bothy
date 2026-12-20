package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.UsageDto

/**
 * Accurate model-generation throughput meter (tok/s) that measures ONLY active model generation windows,
 * freezing cleanly during tool execution / TTFT waits instead of decaying downward across wall-clock time.
 */
internal class TuiSpeedMeter(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var turnStartMs: Long = 0L
    private var roundStartMs: Long = 0L
    private var roundFirstDeltaMs: Long = 0L
    private var lastDeltaMs: Long = 0L
    private var roundDeltaChars: Int = 0
    private var pausedForTool: Boolean = false
    private var totalGenTokens: Long = 0L
    private var totalGenMillis: Long = 0L
    var lastExactTokPerSec: Double? = null
        private set

    fun startTurn(nowMs: Long = clockMs()) {
        turnStartMs = nowMs
        roundStartMs = nowMs
        roundFirstDeltaMs = 0L
        lastDeltaMs = 0L
        roundDeltaChars = 0
        pausedForTool = false
        totalGenTokens = 0L
        totalGenMillis = 0L
    }

    fun onGenerationDelta(charCount: Int, nowMs: Long = clockMs()) {
        if (charCount <= 0) return
        pausedForTool = false
        if (roundFirstDeltaMs == 0L) roundFirstDeltaMs = nowMs
        lastDeltaMs = nowMs
        roundDeltaChars += charCount
    }

    fun onToolStarted(nowMs: Long = clockMs()) {
        pausedForTool = true
        if (roundFirstDeltaMs > 0L && roundDeltaChars >= 12) {
            val elapsed = (nowMs - roundFirstDeltaMs).coerceAtLeast(150L)
            if (lastExactTokPerSec == null) {
                lastExactTokPerSec = (roundDeltaChars / CHARS_PER_TOKEN_ESTIMATE) * 1000.0 / elapsed.toDouble()
            }
        }
    }

    fun onToolCompleted(nowMs: Long = clockMs()) {
        pausedForTool = false
        roundStartMs = nowMs
        roundFirstDeltaMs = 0L
        roundDeltaChars = 0
    }

    fun onUsageSnapshot(usage: UsageDto, nowMs: Long = clockMs()) {
        val generated = maxOf(usage.outputTokens, usage.reasoningTokens).toLong()
        if (generated <= 0L) return
        val start = when {
            roundFirstDeltaMs > 0L -> roundFirstDeltaMs
            roundStartMs > 0L -> roundStartMs
            else -> turnStartMs
        }
        val genMs = (nowMs - start).coerceAtLeast(100L)
        totalGenTokens += generated
        totalGenMillis += genMs
        lastExactTokPerSec = generated * 1000.0 / genMs.toDouble()
        roundStartMs = nowMs
        roundFirstDeltaMs = 0L
        roundDeltaChars = 0
    }

    /** Returns `(tokPerSec, isEstimate)`. Freezes cleanly during tool waits instead of decaying. */
    fun liveRate(nowMs: Long = clockMs()): Pair<Double?, Boolean> {
        if (!pausedForTool && roundFirstDeltaMs > 0L && roundDeltaChars >= 16) {
            val activeMs = nowMs - roundFirstDeltaMs
            val idleSinceLast = nowMs - lastDeltaMs
            if (activeMs >= 350L && idleSinceLast <= 2_500L) {
                val est = (roundDeltaChars / CHARS_PER_TOKEN_ESTIMATE) * 1000.0 / activeMs.toDouble()
                return est to true
            }
        }
        return lastExactTokPerSec to false
    }

    fun finishTurn(summaryUsage: UsageDto, summaryDurationMs: Long): Double? {
        if (totalGenTokens > 0L && totalGenMillis > 0L) {
            lastExactTokPerSec = totalGenTokens * 1000.0 / totalGenMillis.toDouble()
            return lastExactTokPerSec
        }
        val generated = maxOf(summaryUsage.outputTokens, summaryUsage.reasoningTokens)
        if (generated > 0 && summaryDurationMs > 0L) {
            lastExactTokPerSec = generated * 1000.0 / summaryDurationMs.toDouble()
            return lastExactTokPerSec
        }
        return lastExactTokPerSec
    }

    companion object {
        private const val CHARS_PER_TOKEN_ESTIMATE = 3.6
    }
}
