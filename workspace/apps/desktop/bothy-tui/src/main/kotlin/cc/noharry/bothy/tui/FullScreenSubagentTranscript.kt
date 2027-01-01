package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.AssignmentDto
import cc.noharry.agent.appserver.protocol.AssignmentModeDto
import cc.noharry.agent.appserver.protocol.AssignmentResultDto
import cc.noharry.agent.appserver.protocol.AssignmentResultStatusDto
import cc.noharry.agent.appserver.protocol.AssignmentStateDto
import cc.noharry.agent.appserver.protocol.AssignmentUpdatedNotification

/** Keeps one transcript block per child for both assignment snapshots and legacy events. */
internal class FullScreenSubagentTranscript(
    private val entries: MutableList<TranscriptEntry>,
    private val redactor: TuiRedactor,
    private val subagentTracker: TuiSubagentTracker,
) {
    fun onAssignmentUpdated(notice: AssignmentUpdatedNotification) {
        upsertOneShotAssignment(notice.assignment, notice.result)
    }

    fun syncOneShotAssignments(assignments: List<AssignmentDto>) {
        assignments.forEach { assign ->
            if (assign.mode == AssignmentModeDto.ONE_SHOT) upsertOneShotAssignment(assign, assign.latestResult)
        }
    }

    private fun upsertOneShotAssignment(assign: AssignmentDto, explicitResult: AssignmentResultDto?) {
        if (assign.mode != AssignmentModeDto.ONE_SHOT) return
        val label = redactor.clean(assign.label?.takeIf { it.isNotBlank() } ?: assign.displayName.ifBlank { assign.handle })
        val result = explicitResult ?: assign.latestResult
        val isActive = assign.state == AssignmentStateDto.CREATED || assign.state == AssignmentStateDto.RUNNING || !assign.activeAttemptId.isNullOrBlank()
        val status = when {
            assign.state == AssignmentStateDto.CANCELLED -> "CANCELLED"
            isActive -> "RUNNING"
            else -> when (result?.status) {
                AssignmentResultStatusDto.SUCCEEDED -> "COMPLETED"
                AssignmentResultStatusDto.MISSING_RESULT -> "MISSING_RESULT"
                AssignmentResultStatusDto.BLOCKED -> "FAILED"
                AssignmentResultStatusDto.FAILED -> "FAILED"
                AssignmentResultStatusDto.INTERRUPTED -> "INTERRUPTED"
                AssignmentResultStatusDto.CANCELLED -> "CANCELLED"
                null -> "COMPLETED"
            }
        }
        val finishedAt = if (status == "RUNNING") null else (result?.settledAtEpochMillis ?: assign.updatedAtEpochMillis).takeIf { it > 0L } ?: System.currentTimeMillis()
        val startedAt = assign.createdAtEpochMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        upsert(assign.childSessionId, label, status, startedAt, finishedAt)
    }

    fun applySubagentEvent(event: TuiTraceEvent.SubagentEvent) {
        val record = subagentTracker.onEvent(event.copy(label = event.label?.let(redactor::clean)))
        upsert(record.childSessionId, record.label, record.status, record.startedAtMs, record.finishedAtMs)
    }

    private fun upsert(child: String, label: String, status: String, startedAt: Long, finishedAt: Long?) {
        val existing = entries.asReversed().filterIsInstance<TranscriptEntry.SubagentBlock>()
            .firstOrNull { it.childSessionId == child }
        if (existing == null) {
            entries += TranscriptEntry.SubagentBlock(child, label, status, startedAt, finishedAt)
        } else {
            existing.label = label
            existing.status = status
            existing.finishedAtMs = finishedAt
            existing.revision++
        }
    }
}
