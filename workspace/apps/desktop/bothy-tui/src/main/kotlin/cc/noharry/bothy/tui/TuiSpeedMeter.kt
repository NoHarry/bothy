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
    private var currentTurnTokPerSec: Double? = null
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
        currentTurnTokPerSec = null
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
            if (currentTurnTokPerSec == null) {
                currentTurnTokPerSec = (roundDeltaChars / CHARS_PER_TOKEN_ESTIMATE) * 1000.0 / elapsed.toDouble()
            }
        }
    }

    fun onToolCompleted(nowMs: Long = clockMs()) {
        pausedForTool = false
        roundStartMs = nowMs
        roundFirstDeltaMs = 0L
        lastDeltaMs = nowMs
        roundDeltaChars = 0
    }

    fun onUsageSnapshot(usage: UsageDto, nowMs: Long = clockMs()) {
        val generated = maxOf(usage.outputTokens, usage.reasoningTokens).toLong()
        if (generated <= 0L) return
        val preDeltaMs = if (roundFirstDeltaMs > 0L && roundStartMs > 0L) (roundFirstDeltaMs - roundStartMs).coerceAtLeast(0L) else 0L
        val postDeltaMs = if (roundFirstDeltaMs > 0L) (nowMs - roundFirstDeltaMs).coerceAtLeast(100L) else 0L
        val impliedPostRate = if (postDeltaMs > 0L) generated * 1000.0 / postDeltaMs.toDouble() else 0.0
        val hasHiddenNonStreamedTokens = usage.reasoningTokens > 0 ||
            (preDeltaMs >= 3_000L && (generated > roundDeltaChars * 2L + 200L || impliedPostRate > 1_000.0))
        val start = when {
            hasHiddenNonStreamedTokens && roundStartMs > 0L -> roundStartMs
            roundFirstDeltaMs > 0L -> roundFirstDeltaMs
            roundStartMs > 0L -> roundStartMs
            else -> turnStartMs
        }
        val genMs = (nowMs - start).coerceAtLeast(100L)
        totalGenTokens += generated
        totalGenMillis += genMs
        val rate = generated * 1000.0 / genMs.toDouble()
        currentTurnTokPerSec = rate
        lastExactTokPerSec = rate
        roundStartMs = nowMs
        roundFirstDeltaMs = 0L
        lastDeltaMs = nowMs
        roundDeltaChars = 0
    }

    /** Returns true while model generation is paused waiting on tool execution. */
    fun isToolPaused(): Boolean = pausedForTool

    internal fun roundDeltaCharsForTests(): Int = roundDeltaChars

    /** Milliseconds elapsed since the latest model stream delta (or round/turn start if none yet). */
    fun idleMillis(nowMs: Long = clockMs()): Long {
        val ref = when {
            lastDeltaMs > 0L -> lastDeltaMs
            roundStartMs > 0L -> roundStartMs
            else -> turnStartMs
        }
        return if (ref > 0L) (nowMs - ref).coerceAtLeast(0L) else 0L
    }

    /** Returns `(tokPerSec, isEstimate)` for the active turn only; freezes same-turn rate during tool waits and returns `null` when silent > 3s. */
    fun liveRate(nowMs: Long = clockMs()): Pair<Double?, Boolean> {
        if (pausedForTool) return currentTurnTokPerSec to false
        val idleSinceLast = idleMillis(nowMs)
        if (roundFirstDeltaMs > 0L && roundDeltaChars >= 16) {
            val activeMs = nowMs - roundFirstDeltaMs
            if (activeMs >= 350L && idleSinceLast <= 3_000L) {
                val est = (roundDeltaChars / CHARS_PER_TOKEN_ESTIMATE) * 1000.0 / activeMs.toDouble()
                return est to true
            }
        }
        if (idleSinceLast > 3_000L) return null to false
        return currentTurnTokPerSec to false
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
