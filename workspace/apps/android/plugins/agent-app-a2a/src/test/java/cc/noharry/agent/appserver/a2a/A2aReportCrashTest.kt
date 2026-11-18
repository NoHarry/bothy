@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.a2a.ExperimentalA2aClientApi::class)

package cc.noharry.agent.appserver.a2a

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.*
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.runtime.generatedImageBytes
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.appendAppDeliveryRecord
import cc.noharry.agent.spi.*
import java.io.File
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class A2aReportCrashTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var host: PluginHost
    private lateinit var context: PluginContext
    private lateinit var journal: A2aJournal
    private val delegation = A2aDelegation("Fixture agent", "task", "original request", System.currentTimeMillis(), "profile", "origin", "remote-context")

    @After fun close() {
        if (::host.isInitialized) host.setEnabled("a2a", false)
        AppServerTesting.reset()
    }

    @Test fun aReportCommittedBeforeDeliveryRestoresTheSameKeyAndOriginUntilP12CompletesIt() = runBlocking {
        start()
        val entry = journal.delegated(delegation)
        val report = journal.report("task", "DONE", A2aReport("result", "model result", "task"), entry.view,
            DelegationStage.DONE, "", emptyList())
        restart()
        val restored = journal.read().reports.values.single()
        assertEquals(report, restored)
        val delivery = restored.report.toDelivery(app)
        assertEquals("a2a:task:1", delivery.key)
        assertEquals("origin", delivery.threadId)
        val runtime = runtime(model = true)
        try {
            runtime.appendAppDeliveryRecord(SessionEventPayload.DeliveryQueued(delivery.key!!, "a2a", "origin",
                delivery.shown, delivery.title, delivery.forModel, null, false))
            runtime.appendAppDeliveryRecord(SessionEventPayload.DeliveryClaimed(delivery.key!!, "origin", "delivered", null))
            runtime.startThread(ThreadOptions(threadId = "origin")).run(delivery.forModel, TurnOptions(turnId = "delivered"))
            runtime.appendAppDeliveryRecord(SessionEventPayload.DeliveryDone(delivery.key!!, "origin", "delivered", "TURN"))
        } finally { runtime.closeAndJoin() }
        assertTrue(journal.read().reports.isEmpty())
        assertEquals(DelegationStage.DONE, journal.read().entries.getValue("task").view.stage)
        restart()
        assertTrue(journal.read().reports.isEmpty())
        assertEquals(1, facts("report").size)
    }

    @Test fun questionsRestoreExpireByLoggedTimeAndAreClosedByADurableAnswer() = runBlocking {
        start()
        val entry = journal.delegated(delegation)
        journal.report("task", "ASKING", A2aReport("question", "question for model", "task"), entry.view,
            DelegationStage.ASKING, "Which fixture?", emptyList())
        restart()
        val state = journal.read()
        val question = state.questions("Fixture agent", System.currentTimeMillis()).single()
        assertEquals("Which fixture?", question.question)
        assertTrue(state.questions("Fixture agent", question.askedAtEpochMillis + A2A_QUESTION_TTL_MS + 1).isEmpty())
        journal.answered("task")
        restart()
        assertTrue(journal.read().questions("Fixture agent", System.currentTimeMillis()).isEmpty())
        assertEquals(1, facts("answered").size)
    }

    @Test fun unchangedPollsAppendNothingAndLegacyRowsImportOnceBeforeTheirFileIsDeleted() = runBlocking {
        start()
        val file = File(app.noBackupFilesDir, "a2a-delegations.json")
        file.writeBytes(javaClass.getResourceAsStream("/legacy-0.5/a2a-delegations.json")!!.readBytes())
        journal.importLegacy(file)
        assertFalse(file.exists())
        assertEquals(3, journal.read().entries.size)
        assertTrue(journal.read().entries.values.all { it.delegation.threadId == null })
        file.writeBytes(javaClass.getResourceAsStream("/legacy-0.5/a2a-delegations.json")!!.readBytes())
        journal.importLegacy(file)
        assertEquals(3, facts("delegated").size)
        val entry = journal.read().entries.values.first()
        val view = entry.view.copy(stage = DelegationStage.WORKING, statusText = "progress", updatedAtEpochMillis = 1)
        journal.state(entry.delegation.taskId, view, open = true)
        journal.state(entry.delegation.taskId, view.copy(updatedAtEpochMillis = 99), open = true)
        assertEquals(1, facts("state").size)
        restart()
        assertEquals("progress", journal.read().entries.getValue(entry.delegation.taskId).view.statusText)
    }

    @Test fun reportPicturesRemainReadableFromHostBlobsAfterRestartWithoutGeneratedFiles() = runBlocking {
        start()
        val server = MockWebServer()
        server.start()
        try {
            val png = byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13)
            server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png)))
            val id = "0f9866f0-1d06-4b26-b0c2-150168931aa1"
            val remote = cc.noharry.agent.a2a.RemoteAgentRef("fixture", java.net.URI(server.url("/a2a").toString()))
            val picture = fetchReportPictures(app, remote, id, listOf("/files/$id/1.png" to "caption"), facts = context.facts).single()
            assertNotNull(picture.sha256)
            assertTrue(picture.reference.startsWith("generated-images/_host/"))
            assertFalse(File(app.filesDir, "generated-images").exists())
            restart()
            assertArrayEquals(png, generatedImageBytes(app, picture.reference))
        } finally { server.shutdown() }
    }

    @Test fun largeRequestsAndProgressRestoreInFullWhileProjectionSnapshotsKeepOnlyTheirBlobReferences() = runBlocking {
        start()
        val text = "fixture payload ".repeat(6_000)
        val entry = journal.delegated(delegation.copy(instruction = text))
        journal.state("task", entry.view.copy(stage = DelegationStage.WORKING, statusText = text), open = true)
        restart()
        val restored = journal.read().entries.getValue("task")
        assertEquals(text, restored.delegation.instruction)
        assertEquals(text, restored.view.request)
        assertEquals(text, restored.view.statusText)
        val source = context.facts.projection(A2aProjection).host()
        assertTrue(A2aProjection.encode(source).toByteArray().size < 64 * 1024)
        assertFalse(A2aProjection.encode(source).contains(text))
    }

    private fun start() {
        host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "a2a"
            override fun apply(ctx: PluginContext) { context = ctx; journal = A2aJournal(ctx.facts) }
        }), object : PluginSwitches {
            override fun isOn(id: String) = true
            override fun set(id: String, on: Boolean) = Unit
        })
        host.startAll()
        shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun restart() { host.setEnabled("a2a", false); AppServerTesting.reset(); start() }
    private suspend fun runtime(model: Boolean = false): AgentRuntime = withContext(Dispatchers.IO) {
        val builder = AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server"))
        if (model) builder.model(object : cc.noharry.agent.spi.model.ModelClient {
            override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = kotlinx.coroutines.flow.flowOf(
                cc.noharry.agent.spi.model.ModelEvent.TextDelta("answer"), cc.noharry.agent.spi.model.ModelEvent.Completed)
        }).build() else builder.buildStore()
    }
    private suspend fun facts(kind: String): List<SessionEvent> {
        val runtime = runtime()
        return try { runtime.hostLog.events().filter { (it.payload as? SessionEventPayload.Fact)?.kind == kind } }
        finally { runtime.closeAndJoin() }
    }
}
