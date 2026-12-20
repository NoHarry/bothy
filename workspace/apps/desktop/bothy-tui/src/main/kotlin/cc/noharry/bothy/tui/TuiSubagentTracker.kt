package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.TurnStatus

/** Snapshot of one spawned subagent session tracked for Grok Build-style inline & dashboard views. */
internal data class TuiSubagentRecord(
    val childSessionId: String,
    val label: String,
    val status: String, // RUNNING, COMPLETED, FAILED, INTERRUPTED
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
) {
    val isRunning: Boolean get() = status == "RUNNING"
    fun durationSecs(nowMs: Long = System.currentTimeMillis()): Double =
        (((finishedAtMs ?: nowMs) - startedAtMs).coerceAtLeast(0L)) / 1000.0
}

/** Tracks standalone subagent lifecycle events (`session/subagentEvent`) for the active session. */
internal class TuiSubagentTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val records = LinkedHashMap<String, TuiSubagentRecord>()

    fun onEvent(ev: TuiTraceEvent.SubagentEvent): TuiSubagentRecord {
        val now = clockMs()
        val existing = records[ev.childSessionId]
        val next = if (ev.kind.equals("settled", ignoreCase = true) || ev.status != null) {
            val finalStatus = when (ev.status) {
                TurnStatus.FAILED -> "FAILED"
                TurnStatus.INTERRUPTED -> "INTERRUPTED"
                else -> "COMPLETED"
            }
            (existing ?: TuiSubagentRecord(ev.childSessionId, ev.label?.ifBlank { null } ?: ev.childSessionId.take(8), "RUNNING", now))
                .copy(status = finalStatus, finishedAtMs = now)
        } else {
            val cleanLabel = ev.label?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.label ?: ev.childSessionId.take(8)
            TuiSubagentRecord(ev.childSessionId, cleanLabel, "RUNNING", existing?.startedAtMs ?: now, null)
        }
        records[ev.childSessionId] = next
        return next
    }

    fun all(): List<TuiSubagentRecord> = records.values.toList()
    fun runningCount(): Int = records.values.count { it.isRunning }
    fun hasAny(): Boolean = records.isNotEmpty()
    fun clear() { records.clear() }
}
