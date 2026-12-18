package cc.noharry.agent.appserver.a2a

import android.content.Context
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.protocol.DelegationView
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class A2aEntry(
    val delegation: A2aDelegation,
    val view: DelegationView,
    val open: Boolean = true,
    val question: A2aPendingQuestion? = null,
    val reportNumber: Int = 0,
)

internal data class A2aLoggedReport(
    val deliveryKey: String,
    val taskId: String,
    val kind: String,
    val stage: DelegationStage,
    val report: A2aReport,
    val pictures: List<String> = emptyList(),
)

internal data class A2aLogState(
    val entries: Map<String, A2aEntry> = emptyMap(),
    val reports: Map<String, A2aLoggedReport> = emptyMap(),
    val deliveredKeys: Set<String> = emptySet(),
) {
    fun questions(agentLabel: String, nowMillis: Long): List<A2aPendingQuestion> =
        entries.values.mapNotNull { entry ->
            entry.question?.takeIf { it.agentLabel == agentLabel && nowMillis - it.askedAtEpochMillis <= PENDING_QUESTION_TTL_MS }
        }.sortedBy { it.askedAtEpochMillis }
}

/** Coroutine-safe in-memory delegation journal (zero SQLite / legacy PluginFacts). */
internal class A2aJournal {
    private val lock = Mutex()
    private var current = A2aLogState()

    suspend fun read(): A2aLogState = lock.withLock { current }

    suspend fun delegated(delegation: A2aDelegation): A2aEntry = lock.withLock {
        current.entries[delegation.taskId]?.let { return@withLock it }
        val view = DelegationView(
            taskId = delegation.taskId,
            profileId = delegation.profileId,
            agentLabel = delegation.agentLabel,
            request = delegation.instruction,
            stage = DelegationStage.DELIVERED,
            startedAtEpochMillis = delegation.startedAtEpochMillis,
            updatedAtEpochMillis = delegation.startedAtEpochMillis,
        )
        val entry = A2aEntry(delegation = delegation, view = view, open = true)
        current = current.copy(entries = current.entries + (delegation.taskId to entry))
        entry
    }

    suspend fun answered(taskId: String) = lock.withLock {
        val entry = current.entries[taskId] ?: return@withLock
        if (entry.question == null) return@withLock
        current = current.copy(entries = current.entries + (taskId to entry.copy(question = null)))
    }

    suspend fun state(taskId: String, view: DelegationView, open: Boolean) = lock.withLock {
        val previous = current.entries[taskId] ?: return@withLock
        if (previous.open == open && previous.view.copy(updatedAtEpochMillis = 0) == view.copy(updatedAtEpochMillis = 0)) return@withLock
        current = current.copy(entries = current.entries + (taskId to previous.copy(view = view, open = open)))
    }

    suspend fun report(
        taskId: String,
        kind: String,
        report: A2aReport,
        view: DelegationView,
        stage: DelegationStage,
        question: String,
        pictures: List<String>,
    ): A2aLoggedReport = lock.withLock {
        val entry = checkNotNull(current.entries[taskId])
        if (!entry.open) current.reports.values.lastOrNull { it.taskId == taskId }?.let { return@withLock it }
        val number = entry.reportNumber + 1
        val deliveryKey = "a2a:$taskId:$number"
        val pendingQuestion = if (stage == DelegationStage.ASKING && question.isNotBlank()) {
            A2aPendingQuestion(entry.delegation.agentLabel, taskId, question, view.updatedAtEpochMillis)
        } else null
        val updatedEntry = entry.copy(
            view = view,
            open = false,
            question = pendingQuestion,
            reportNumber = number,
        )
        val logged = A2aLoggedReport(
            deliveryKey = deliveryKey,
            taskId = taskId,
            kind = kind,
            stage = stage,
            report = report.copy(taskId = taskId, deliveryKey = deliveryKey, threadId = entry.delegation.threadId),
            pictures = pictures,
        )
        current = current.copy(
            entries = current.entries + (taskId to updatedEntry),
            reports = current.reports + (deliveryKey to logged),
        )
        logged
    }

    suspend fun markDelivered(taskId: String) = lock.withLock {
        val matching = current.reports.values.filter { it.taskId == taskId }
        if (matching.isEmpty()) return@withLock
        val nextDelivered = current.deliveredKeys + matching.map { it.deliveryKey }
        val entry = current.entries[taskId]
        val finalStage = matching.last().stage
        val nextEntries = if (entry != null) {
            current.entries + (taskId to entry.copy(view = entry.view.copy(stage = finalStage)))
        } else current.entries
        current = current.copy(entries = nextEntries, deliveredKeys = nextDelivered)
    }
}

private const val PENDING_QUESTION_TTL_MS = 30 * 60 * 1_000L
private val legacyDelegationFiles = Any()

internal fun clearA2aLegacyFiles(context: Context, listArchive: (File) -> Array<File>? = { it.listFiles() }): Boolean = synchronized(legacyDelegationFiles) {
    val root = context.noBackupFilesDir
    val archive = File(root, "legacy-0.5")
    val entries = if (archive.isDirectory) listArchive(archive) ?: return@synchronized false else emptyArray()
    val sources = listOf(File(root, "a2a-delegations.json")) + entries.filter {
        it.name == "a2a-delegations.json" || Regex("a2a-delegations-(?:corrupt-)?[0-9a-f]{64}\\.json").matches(it.name)
    }
    val removed = sources.map { !it.exists() || it.delete() }.all { it }
    if (archive.isDirectory && archive.listFiles()?.isEmpty() == true) archive.delete()
    removed
}
