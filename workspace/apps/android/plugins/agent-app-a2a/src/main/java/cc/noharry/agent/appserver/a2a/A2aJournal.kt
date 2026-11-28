@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.a2a

import android.content.Context
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.appserver.server.PluginFacts
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** A2A effects and reports commit before tool results or delivery. The view and polling jobs are disposable. */
internal class A2aJournal(private val facts: PluginFacts) {
    val view = facts.projection(A2aProjection)
    private val lock = Mutex()

    suspend fun read(): A2aLogState = materializeA2aState(facts, view.host())

    suspend fun delegated(delegation: A2aDelegation): A2aEntry = lock.withLock {
        appendA2aFact(facts, "delegated", delegation.json(), key = a2aFactKey("task", delegation.taskId))
        checkNotNull(read().entries[delegation.taskId])
    }

    suspend fun answered(taskId: String) = lock.withLock {
        if (read().entries[taskId]?.question != null) facts.append(null, "answered", buildJsonObject { put("taskId", taskId) })
    }

    /** Repeated identical polls do not append. Time alone is not a state change. */
    suspend fun state(taskId: String, view: DelegationView, open: Boolean) = lock.withLock {
        val previous = read().entries[taskId] ?: return@withLock
        if (previous.open == open && previous.view.copy(updatedAtEpochMillis = 0) == view.copy(updatedAtEpochMillis = 0)) return@withLock
        appendA2aFact(facts, "state", buildJsonObject {
            put("taskId", taskId); put("state", view.stage.name); put("open", open)
            put("at", view.updatedAtEpochMillis)
            put("view", Json.encodeToJsonElement(DelegationView.serializer(), view))
            putJsonObject("about") { put("thread", previous.delegation.threadId) }
        })
    }

    suspend fun report(taskId: String, kind: String, report: A2aReport, view: DelegationView,
        stage: DelegationStage, question: String, pictures: List<String>,
    ): A2aLoggedReport = lock.withLock {
        val state = read()
        val entry = checkNotNull(state.entries[taskId])
        if (!entry.open) state.reports.values.lastOrNull { it.taskId == taskId }?.let { return@withLock it }
        val number = entry.reportNumber + 1
        val deliveryKey = "a2a:$taskId:$number"
        appendA2aFact(facts, "report", buildJsonObject {
            put("taskId", taskId); put("number", number); put("kind", kind); put("stage", stage.name)
            put("display", report.display); put("model", report.model); put("question", question); put("deliveryKey", deliveryKey)
            put("view", Json.encodeToJsonElement(DelegationView.serializer(), view))
            putJsonArray("pictures") { pictures.forEach { add(it) } }
            putJsonObject("about") { put("thread", entry.delegation.threadId) }
        }, key = a2aFactKey("report", taskId, number))
        checkNotNull(read().reports[deliveryKey])
    }
}

private val legacyDelegationFiles = Any()

/** Only this plugin's old conversation copies go; profiles and access credentials are configuration. */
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
