package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.AssignmentDto
import cc.noharry.agent.appserver.protocol.AssignmentListResult
import cc.noharry.agent.appserver.protocol.AssignmentModeDto
import cc.noharry.agent.appserver.protocol.AssignmentResultStatusDto
import cc.noharry.agent.appserver.protocol.AssignmentStateDto
import cc.noharry.agent.appserver.protocol.AssignmentUpdatedNotification
import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.SwarmMemberDto
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmRosterChangedNotification
import cc.noharry.agent.appserver.protocol.SwarmStatusResult

/** Honest user-facing status classification distinguishing reported results from silent/empty parks. */
enum class HonestAssignmentTone {
    RUNNING,
    REPORTED,
    MISSING_RESULT,
    FAILED,
    INTERRUPTED,
    CANCELLED,
    IDLE,
}

data class HonestStatusDisplay(
    val label: String,
    val badge: String,
    val tone: HonestAssignmentTone,
    val detail: String? = null,
)

/**
 * Live, deterministic Swarm Board & Assignment state maintained on lossless Channel A
 * (`board/updated`, `swarm/rosterChanged`, `assignment/updated`) and refreshed on explicit
 * `swarm/status`, `swarm/board`, and `assignment/list` snapshots.
 */
class TuiSwarmState(private val maxMessages: Int = DEFAULT_MAX_MESSAGES) {
    private val lock = Any()
    private var sessionId: String = ""
    private var treeId: String = ""
    private var headSeq: Long = 0L
    private var stalled: Boolean = false
    private var lastEventAtMillis: Long = 0L
    private var lastSyncedAtMillis: Long = 0L
    private val membersById = LinkedHashMap<String, SwarmMemberDto>()
    private val memberSeqById = LinkedHashMap<String, Long>()
    private val tasksById = LinkedHashMap<String, BoardTaskDto>()
    private val taskSeqById = LinkedHashMap<String, Long>()
    private val messagesBySeq = LinkedHashMap<Long, BoardMessageDto>()
    private val assignmentsById = LinkedHashMap<String, AssignmentDto>()
    private val worktreeBranchesByWorkspaceId = LinkedHashMap<String, String>()

    fun snapshot(): TuiSwarmSnapshot = synchronized(lock) {
        TuiSwarmSnapshot(
            sessionId = sessionId,
            treeId = treeId,
            headSeq = headSeq,
            stalled = stalled,
            lastEventAtMillis = lastEventAtMillis,
            lastSyncedAtMillis = lastSyncedAtMillis,
            members = membersById.values.toList(),
            tasks = tasksById.values.toList(),
            messages = messagesBySeq.values.sortedBy { it.seq },
            assignments = assignmentsById.values.toList(),
            worktreeBranches = worktreeBranchesByWorkspaceId.toMap(),
        )
    }

    fun hasActivity(): Boolean = synchronized(lock) {
        membersById.isNotEmpty() || tasksById.isNotEmpty() || messagesBySeq.isNotEmpty() || assignmentsById.isNotEmpty()
    }

    fun reset(newSessionId: String = "") = synchronized(lock) {
        sessionId = newSessionId
        treeId = ""
        headSeq = 0L
        stalled = false
        lastEventAtMillis = 0L
        lastSyncedAtMillis = 0L
        membersById.clear()
        memberSeqById.clear()
        tasksById.clear()
        taskSeqById.clear()
        messagesBySeq.clear()
        assignmentsById.clear()
        worktreeBranchesByWorkspaceId.clear()
    }

    fun applyStatus(status: SwarmStatusResult) = synchronized(lock) {
        if (sessionId.isNotBlank() && status.sessionId.isNotBlank() && status.sessionId != sessionId) return@synchronized
        if (sessionId.isBlank()) sessionId = status.sessionId
        if (status.treeId.isNotBlank()) treeId = status.treeId
        val now = System.currentTimeMillis()
        lastSyncedAtMillis = now
        var changed = false
        val isFreshOrEqual = status.boardHeadSeq >= headSeq
        if (isFreshOrEqual) {
            if (status.boardHeadSeq > headSeq) changed = true
            if (status.stalled != stalled) changed = true
            headSeq = status.boardHeadSeq
            stalled = status.stalled
        }
        status.members.forEach { if (mergeMemberLocked(it, status.boardHeadSeq)) changed = true }
        status.tasks.forEach { if (mergeTaskLocked(it, status.boardHeadSeq)) changed = true }
        if (changed) lastEventAtMillis = now
    }

    fun applyBoard(board: SwarmBoardResult) = synchronized(lock) {
        if (sessionId.isNotBlank() && board.sessionId.isNotBlank() && board.sessionId != sessionId) return@synchronized
        if (sessionId.isBlank()) sessionId = board.sessionId
        if (board.treeId.isNotBlank()) treeId = board.treeId
        val now = System.currentTimeMillis()
        lastSyncedAtMillis = now
        var changed = board.headSeq > headSeq
        if (board.headSeq > headSeq) headSeq = board.headSeq
        board.tasks.forEach { if (mergeTaskLocked(it, board.headSeq)) changed = true }
        board.messages.forEach { if (upsertMessageLocked(it)) changed = true }
        if (changed) lastEventAtMillis = now
    }

    fun applyAssignmentList(result: AssignmentListResult) = synchronized(lock) {
        if (sessionId.isNotBlank() && result.sessionId.isNotBlank() && result.sessionId != sessionId) return@synchronized
        if (sessionId.isBlank()) sessionId = result.sessionId
        if (result.treeId.isNotBlank()) treeId = result.treeId
        val now = System.currentTimeMillis()
        lastSyncedAtMillis = now
        var changed = false
        result.assignments.forEach { if (mergeAssignmentLocked(it)) changed = true }
        if (changed) lastEventAtMillis = now
    }

    fun applyAssignmentUpdated(notice: AssignmentUpdatedNotification): Boolean = synchronized(lock) {
        if (!matchesActiveTreeLocked(notice.sessionId, notice.treeId)) return@synchronized false
        if (treeId.isBlank()) treeId = notice.treeId
        val incoming = notice.result?.let { res ->
            if (notice.assignment.latestResult == null || notice.assignment.latestResult?.attemptId == res.attemptId) {
                notice.assignment.copy(latestResult = res)
            } else {
                notice.assignment
            }
        } ?: notice.assignment
        val applied = mergeAssignmentLocked(incoming)
        if (applied) lastEventAtMillis = System.currentTimeMillis()
        applied
    }

    fun applyBoardUpdated(notice: BoardUpdatedNotification): Boolean = synchronized(lock) {
        if (!matchesActiveTreeLocked(notice.sessionId, notice.treeId)) return@synchronized false
        if (treeId.isBlank()) treeId = notice.treeId
        if (notice.headSeq > headSeq) headSeq = notice.headSeq
        var changed = false
        notice.message?.let { msg -> if (upsertMessageLocked(msg)) changed = true }
        notice.task?.let { task -> if (mergeTaskLocked(task, notice.headSeq)) changed = true }
        if (changed) lastEventAtMillis = System.currentTimeMillis()
        changed
    }

    fun applyRosterChanged(notice: SwarmRosterChangedNotification): Boolean = synchronized(lock) {
        if (!matchesActiveTreeLocked(notice.sessionId, notice.treeId)) return@synchronized false
        if (treeId.isBlank()) treeId = notice.treeId
        if (notice.headSeq > headSeq) headSeq = notice.headSeq
        val applied = mergeMemberLocked(notice.member, notice.headSeq)
        if (applied && notice.member.state == SwarmMemberStateDto.RUNNING) stalled = false
        if (applied) lastEventAtMillis = System.currentTimeMillis()
        applied
    }

    fun updateWorktreeBranches(branchesByWorkspaceId: Map<String, String>) = synchronized(lock) {
        worktreeBranchesByWorkspaceId.clear()
        worktreeBranchesByWorkspaceId.putAll(branchesByWorkspaceId)
    }

    fun matchesActiveTree(noticeSessionId: String, noticeTreeId: String): Boolean = synchronized(lock) {
        matchesActiveTreeLocked(noticeSessionId, noticeTreeId)
    }

    fun canonicalAssignment(assignmentId: String): AssignmentDto? = synchronized(lock) {
        assignmentsById[assignmentId]
    }

    private fun matchesActiveTreeLocked(noticeSessionId: String, noticeTreeId: String): Boolean {
        if (sessionId.isBlank() && treeId.isBlank()) return true
        return noticeSessionId == sessionId ||
            (treeId.isNotBlank() && noticeTreeId == treeId) ||
            noticeTreeId == sessionId ||
            membersById.values.any { it.sessionId == noticeSessionId } ||
            assignmentsById.values.any { it.childSessionId == noticeSessionId || it.parentSessionId == noticeSessionId }
    }

    private fun mergeAssignmentLocked(incoming: AssignmentDto): Boolean {
        val existing = assignmentsById[incoming.assignmentId]
        if (existing != null && !shouldAcceptAssignment(existing, incoming)) return false
        assignmentsById[incoming.assignmentId] = incoming
        return existing != incoming
    }

    private fun shouldAcceptAssignment(existing: AssignmentDto, incoming: AssignmentDto): Boolean {
        if (existing.state == AssignmentStateDto.CANCELLED && incoming.state != AssignmentStateDto.CANCELLED) return false
        if (incoming.state == AssignmentStateDto.CANCELLED) return true
        val existingAttempt = parseAttemptNum(existing.activeAttemptId ?: existing.latestResult?.attemptId)
        val incomingAttempt = parseAttemptNum(incoming.activeAttemptId ?: incoming.latestResult?.attemptId)
        if (incomingAttempt < existingAttempt) return false
        if (incomingAttempt > existingAttempt) return true
        val existingRank = assignmentStateRank(existing.state)
        val incomingRank = assignmentStateRank(incoming.state)
        if (incomingRank < existingRank) return false
        if (incomingRank > existingRank) return true
        if (incoming.updatedAtEpochMillis < existing.updatedAtEpochMillis) return false
        if (existing.latestResult != null && incoming.latestResult == null) return false
        return true
    }

    private fun parseAttemptNum(attemptId: String?): Long =
        attemptId?.dropWhile { !it.isDigit() }?.takeWhile { it.isDigit() }?.toLongOrNull() ?: 0L

    private fun assignmentStateRank(state: AssignmentStateDto): Int = when (state) {
        AssignmentStateDto.CREATED -> 0
        AssignmentStateDto.RUNNING -> 1
        AssignmentStateDto.SETTLED -> 2
        AssignmentStateDto.CONSUMED -> 3
        AssignmentStateDto.CANCELLED -> 4
    }

    private fun mergeMemberLocked(incoming: SwarmMemberDto, incomingSeq: Long): Boolean {
        val existing = membersById[incoming.memberId]
        val existingSeq = memberSeqById[incoming.memberId] ?: -1L
        if (existing != null && !shouldAcceptMember(existing, existingSeq, incoming, incomingSeq)) return false
        membersById[incoming.memberId] = incoming
        memberSeqById[incoming.memberId] = maxOf(existingSeq, incomingSeq)
        return existing != incoming
    }

    private fun shouldAcceptMember(
        existing: SwarmMemberDto,
        existingSeq: Long,
        incoming: SwarmMemberDto,
        incomingSeq: Long,
    ): Boolean = when {
        existing.state == SwarmMemberStateDto.CLOSED && incoming.state != SwarmMemberStateDto.CLOSED -> false
        incoming.generation < existing.generation -> false
        incoming.generation > existing.generation -> true
        incoming.state == SwarmMemberStateDto.CLOSED -> true
        incomingSeq < existingSeq -> false
        incomingSeq > existingSeq -> true
        else -> memberStateRank(incoming.state) >= memberStateRank(existing.state)
    }

    private fun mergeTaskLocked(incoming: BoardTaskDto, incomingSeq: Long): Boolean {
        val existing = tasksById[incoming.taskId]
        val existingSeq = taskSeqById[incoming.taskId] ?: -1L
        if (existing != null) {
            if (incoming.updatedAtEpochMillis < existing.updatedAtEpochMillis) return false
            if (incoming.updatedAtEpochMillis == existing.updatedAtEpochMillis) {
                if (incomingSeq < existingSeq) return false
                if (incomingSeq == existingSeq && taskStatusRank(incoming.status) < taskStatusRank(existing.status)) return false
            }
        }
        tasksById[incoming.taskId] = incoming
        taskSeqById[incoming.taskId] = maxOf(existingSeq, incomingSeq)
        return existing != incoming
    }

    private fun upsertMessageLocked(msg: BoardMessageDto): Boolean {
        val existed = messagesBySeq[msg.seq]
        if (existed == msg) return false
        messagesBySeq[msg.seq] = msg
        while (messagesBySeq.size > maxMessages) {
            val oldest = messagesBySeq.keys.minOrNull() ?: break
            messagesBySeq.remove(oldest)
        }
        return true
    }

    private fun memberStateRank(state: SwarmMemberStateDto): Int = when (state) {
        SwarmMemberStateDto.REGISTERED -> 0
        SwarmMemberStateDto.READY -> 1
        SwarmMemberStateDto.RUNNING -> 2
        SwarmMemberStateDto.PARKING -> 3
        SwarmMemberStateDto.PARKED -> 4
        SwarmMemberStateDto.FAILED, SwarmMemberStateDto.BLOCKED -> 5
        SwarmMemberStateDto.CLOSING -> 6
        SwarmMemberStateDto.CLOSED -> 7
    }

    private fun taskStatusRank(status: String): Int = when (status.trim().uppercase()) {
        "OPEN" -> 0
        "IN_PROGRESS", "BLOCKED" -> 1
        "DONE", "COMPLETED", "CANCELLED" -> 2
        else -> 0
    }

    companion object {
        const val DEFAULT_MAX_MESSAGES: Int = 200
    }
}

/** Immutable render snapshot produced by [TuiSwarmState]. */
data class TuiSwarmSnapshot(
    val sessionId: String = "",
    val treeId: String = "",
    val headSeq: Long = 0L,
    val stalled: Boolean = false,
    val lastEventAtMillis: Long = 0L,
    val lastSyncedAtMillis: Long = 0L,
    val members: List<SwarmMemberDto> = emptyList(),
    val tasks: List<BoardTaskDto> = emptyList(),
    val messages: List<BoardMessageDto> = emptyList(),
    val assignments: List<AssignmentDto> = emptyList(),
    val worktreeBranches: Map<String, String> = emptyMap(),
) {
    val runningCount: Int
        get() = members.count {
            it.state.isRunning() && assignmentForSession(it.sessionId)?.state != AssignmentStateDto.CANCELLED
        }

    private fun SwarmMemberStateDto.isRunning(): Boolean =
        this == SwarmMemberStateDto.RUNNING || this == SwarmMemberStateDto.READY || this == SwarmMemberStateDto.PARKING

    val parkedCount: Int get() = members.count { it.state == SwarmMemberStateDto.PARKED }
    val blockedCount: Int get() = members.count { it.state == SwarmMemberStateDto.BLOCKED || it.state == SwarmMemberStateDto.FAILED }
    val missingResultCount: Int get() = members.count { honestStatusFor(it).tone == HonestAssignmentTone.MISSING_RESULT }
    val reportedCount: Int get() = members.count { honestStatusFor(it).tone == HonestAssignmentTone.REPORTED }

    fun branchFor(member: SwarmMemberDto): String? =
        member.workspaceId?.let { wsId -> worktreeBranches[wsId] ?: wsId }

    fun assignmentForSession(childSessionId: String): AssignmentDto? =
        assignments.lastOrNull { it.childSessionId == childSessionId }

    fun oneShotAssignments(): List<AssignmentDto> {
        val swarmSessions = members.mapTo(HashSet()) { it.sessionId }
        return assignments.filter { it.mode == AssignmentModeDto.ONE_SHOT && it.childSessionId !in swarmSessions }
    }

    fun honestStatusFor(member: SwarmMemberDto): HonestStatusDisplay {
        val assign = assignmentForSession(member.sessionId)
        if (member.state == SwarmMemberStateDto.CLOSED || assign?.state == AssignmentStateDto.CANCELLED) {
            return HonestStatusDisplay("cancelled", "CANCELLED", HonestAssignmentTone.CANCELLED, assign?.cancelReason ?: member.lastError)
        }
        val assignmentActive = assign != null && (
            assign.state == AssignmentStateDto.CREATED ||
                assign.state == AssignmentStateDto.RUNNING ||
                !assign.activeAttemptId.isNullOrBlank()
            )
        if (member.state.isRunning()) {
            return HonestStatusDisplay("running", member.state.name, HonestAssignmentTone.RUNNING)
        }
        if (assignmentActive) {
            return HonestStatusDisplay("running", "RUNNING", HonestAssignmentTone.RUNNING)
        }
        val latest = assign?.latestResult
        if (latest != null) {
            return when (latest.status) {
                AssignmentResultStatusDto.SUCCEEDED -> HonestStatusDisplay("reported", "REPORTED", HonestAssignmentTone.REPORTED)
                AssignmentResultStatusDto.MISSING_RESULT -> HonestStatusDisplay(
                    "missing result",
                    "MISSING RESULT",
                    HonestAssignmentTone.MISSING_RESULT,
                    latest.missingResultReason ?: "Ended without report",
                )
                AssignmentResultStatusDto.BLOCKED -> HonestStatusDisplay("blocked", "BLOCKED", HonestAssignmentTone.FAILED, latest.errorMessage ?: member.lastError)
                AssignmentResultStatusDto.FAILED -> HonestStatusDisplay("failed", "FAILED", HonestAssignmentTone.FAILED, latest.errorMessage ?: member.lastError)
                AssignmentResultStatusDto.INTERRUPTED -> HonestStatusDisplay("interrupted", "INTERRUPTED", HonestAssignmentTone.INTERRUPTED, latest.errorMessage)
                AssignmentResultStatusDto.CANCELLED -> HonestStatusDisplay("cancelled", "CANCELLED", HonestAssignmentTone.CANCELLED, assign.cancelReason)
            }
        }
        return when (member.state) {
            SwarmMemberStateDto.FAILED, SwarmMemberStateDto.BLOCKED ->
                HonestStatusDisplay("failed", member.state.name, HonestAssignmentTone.FAILED, member.lastError)
            SwarmMemberStateDto.PARKED -> HonestStatusDisplay("parked", "PARKED", HonestAssignmentTone.IDLE)
            SwarmMemberStateDto.REGISTERED -> HonestStatusDisplay("running", "REGISTERED", HonestAssignmentTone.RUNNING)
            else -> HonestStatusDisplay(member.state.name.lowercase(), member.state.name, HonestAssignmentTone.IDLE)
        }
    }

    fun honestStatusForAssignment(assign: AssignmentDto): HonestStatusDisplay {
        if (assign.state == AssignmentStateDto.CANCELLED) {
            return HonestStatusDisplay("cancelled", "CANCELLED", HonestAssignmentTone.CANCELLED, assign.cancelReason)
        }
        if (assign.state == AssignmentStateDto.CREATED || assign.state == AssignmentStateDto.RUNNING || !assign.activeAttemptId.isNullOrBlank()) {
            return HonestStatusDisplay("running", "RUNNING", HonestAssignmentTone.RUNNING)
        }
        val latest = assign.latestResult
        return when (latest?.status) {
            AssignmentResultStatusDto.SUCCEEDED -> HonestStatusDisplay("reported", "REPORTED", HonestAssignmentTone.REPORTED)
            AssignmentResultStatusDto.MISSING_RESULT -> HonestStatusDisplay(
                "missing result",
                "MISSING RESULT",
                HonestAssignmentTone.MISSING_RESULT,
                latest.missingResultReason ?: "Ended without report",
            )
            AssignmentResultStatusDto.BLOCKED -> HonestStatusDisplay("blocked", "BLOCKED", HonestAssignmentTone.FAILED, latest.errorMessage)
            AssignmentResultStatusDto.FAILED -> HonestStatusDisplay("failed", "FAILED", HonestAssignmentTone.FAILED, latest.errorMessage)
            AssignmentResultStatusDto.INTERRUPTED -> HonestStatusDisplay("interrupted", "INTERRUPTED", HonestAssignmentTone.INTERRUPTED, latest.errorMessage)
            AssignmentResultStatusDto.CANCELLED -> HonestStatusDisplay("cancelled", "CANCELLED", HonestAssignmentTone.CANCELLED, assign.cancelReason)
            null -> HonestStatusDisplay("reported", assign.state.name, HonestAssignmentTone.REPORTED)
        }
    }
}

/** Parsed `/swarm ...` slash command. */
sealed interface ParsedSwarmCommand {
    data object ToggleOrShow : ParsedSwarmCommand
    data class LaunchTask(val prompt: String) : ParsedSwarmCommand
    data class Post(val body: String, val directedTo: String? = null) : ParsedSwarmCommand
    data class Close(val memberId: String?, val reason: String? = null) : ParsedSwarmCommand
    data class UsageError(val message: String) : ParsedSwarmCommand
}

/** Parsed `/worktrees` / `/worktree ...` slash command. */
sealed interface ParsedWorktreeCommand {
    data object ListAll : ParsedWorktreeCommand
    data class Diff(val worktreeId: String) : ParsedWorktreeCommand
    data class Merge(val worktreeId: String, val confirm: Boolean) : ParsedWorktreeCommand
    data class Discard(val worktreeId: String, val confirm: Boolean) : ParsedWorktreeCommand
    data class UsageError(val message: String) : ParsedWorktreeCommand
}

/** Pure, deterministic command parsers for `/swarm`, `@worker <msg>`, and `/worktree` / `/worktrees`. */
object TuiSwarmCommandParser {
    fun parseSwarm(rawArg: String): ParsedSwarmCommand {
        val trimmed = rawArg.trim()
        if (trimmed.isEmpty() || trimmed.equals("status", true) || trimmed.equals("board", true) || trimmed.equals("open", true) || trimmed.equals("panel", true)) {
            return ParsedSwarmCommand.ToggleOrShow
        }
        val parts = trimmed.split(Regex("\\s+"), limit = 2)
        val sub = parts[0].lowercase()
        val rest = parts.getOrNull(1)?.trim().orEmpty()
        return when (sub) {
            "help", "-h", "--help" -> ParsedSwarmCommand.UsageError("Usage: /swarm <task> | /swarm | /swarm post <message> | @worker <msg> | /swarm close <member|all>")
            "post" -> parseSwarmPost(rest)
            "close" -> parseSwarmClose(rest)
            else -> ParsedSwarmCommand.LaunchTask(trimmed)
        }
    }

    /**
     * Parses a direct `@<handle> <message>` shortcut when `<handle>` matches an active (non-closed)
     * swarm member handle (avoiding conflicts with `@path/to/file` mentions).
     */
    fun parseDirectWorkerPost(rawText: String, members: List<SwarmMemberDto>): ParsedSwarmCommand.Post? {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("@") || members.isEmpty()) return null
        val split = trimmed.split(Regex("\\s+"), limit = 2)
        val token = split.getOrNull(0)?.removePrefix("@")?.trim().orEmpty()
        val remainder = split.getOrNull(1)?.trim().orEmpty()
        if (token.isEmpty() || remainder.isEmpty() || '/' in token || '\\' in token) return null
        val activeMember = members.firstOrNull {
            it.state != SwarmMemberStateDto.CLOSED && it.name.equals(token, ignoreCase = true)
        } ?: return null
        return ParsedSwarmCommand.Post(body = "@${activeMember.name} $remainder", directedTo = activeMember.memberId)
    }

    fun parseWorktree(cmd: String, rawArg: String): ParsedWorktreeCommand {
        val trimmed = rawArg.trim()
        if (cmd.equals("/worktrees", true) && trimmed.isEmpty()) return ParsedWorktreeCommand.ListAll
        if (trimmed.isEmpty() || trimmed.equals("list", true)) return ParsedWorktreeCommand.ListAll
        val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val action = tokens.first().lowercase()
        val tail = tokens.drop(1)
        return when (action) {
            "diff" -> tail.firstOrNull()?.let(ParsedWorktreeCommand::Diff)
                ?: ParsedWorktreeCommand.UsageError("Usage: /worktree diff <id>")
            "merge", "integrate" -> parseConfirmedWorktreeAction(tail, isMerge = true)
            "discard", "remove" -> parseConfirmedWorktreeAction(tail, isMerge = false)
            else -> ParsedWorktreeCommand.UsageError(
                "Usage: /worktrees | /worktree diff <id> | /worktree merge <id> --confirm | /worktree discard <id> --confirm",
            )
        }
    }

    private fun parseSwarmPost(rest: String): ParsedSwarmCommand {
        if (rest.isBlank()) return ParsedSwarmCommand.UsageError("Usage: /swarm post [--to <member>] <message>")
        if (rest.startsWith("--to ")) {
            val split = rest.removePrefix("--to ").trim().split(Regex("\\s+"), limit = 2)
            val target = split.getOrNull(0)?.takeIf { it.isNotBlank() }
            val body = split.getOrNull(1)?.trim().orEmpty()
            return if (target != null && body.isNotBlank()) ParsedSwarmCommand.Post(body, directedTo = target)
            else ParsedSwarmCommand.UsageError("Usage: /swarm post --to <member> <message>")
        }
        return ParsedSwarmCommand.Post(rest)
    }

    private fun parseSwarmClose(rest: String): ParsedSwarmCommand {
        if (rest.isBlank()) return ParsedSwarmCommand.UsageError("Usage: /swarm close <member|all> [reason]")
        val split = rest.split(Regex("\\s+"), limit = 2)
        val target = split[0]
        val reason = split.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        return if (target.equals("all", true)) ParsedSwarmCommand.Close(null, reason)
        else ParsedSwarmCommand.Close(target, reason)
    }

    private fun parseConfirmedWorktreeAction(tail: List<String>, isMerge: Boolean): ParsedWorktreeCommand {
        val confirm = tail.any { it.equals("--confirm", true) || it.equals("confirm", true) }
        val id = tail.firstOrNull { !it.equals("--confirm", true) && !it.equals("confirm", true) }
        if (id.isNullOrBlank()) {
            val verb = if (isMerge) "merge" else "discard"
            return ParsedWorktreeCommand.UsageError("Usage: /worktree $verb <id> --confirm")
        }
        return if (isMerge) ParsedWorktreeCommand.Merge(id, confirm) else ParsedWorktreeCommand.Discard(id, confirm)
    }
}
