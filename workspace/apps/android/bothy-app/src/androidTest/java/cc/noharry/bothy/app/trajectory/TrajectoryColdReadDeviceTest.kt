@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.app.trajectory

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.Context
import android.content.ContextWrapper
import cc.noharry.agent.RecordedTurn
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.android.AndroidAgentRuntime
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import org.junit.runner.RunWith

/** Public log API acceptance on app-private device storage. Every test owns only its isolated fixture root. */
@RunWith(AndroidJUnit4::class)
class TrajectoryColdReadDeviceTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture by lazy { File(target.noBackupFilesDir, "trajectory-public-${UUID.randomUUID()}").apply { mkdirs() } }
    private val context by lazy { object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = fixture
        override fun getFilesDir(): File = File(fixture, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(fixture, "cache").apply { mkdirs() }
    } }
    private val root get() = File(fixture, "storage")
    private val unusedModel = object : ModelClient {
        override fun complete(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent> = error("Read-only device checks never call a model")
    }

    @After fun removeOnlyOwnedFixture() {
        check(fixture.canonicalFile.parentFile == target.noBackupFilesDir.canonicalFile)
        check(fixture.name.startsWith("trajectory-public-"))
        fixture.deleteRecursively()
    }

    @Test fun canonicalLogReopensAndKeepsThreadsIsolated() = runBlocking {
        val model = object : ModelClient {
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""), ModelEvent.Completed,
            )
        }
        try {
            val writer = AndroidAgentRuntime.builder(context).storage(root).model(model).buildAsync()
            val before = try {
                writer.startThread(ThreadOptions(threadId = "first")).run("hello", TurnOptions(turnId = "turn-first"))
                writer.startThread(ThreadOptions(threadId = "second")).run("hello", TurnOptions(turnId = "turn-second"))
                writer.diagnostics.replaySessionEvents("first", "turn-first")
            } finally { writer.closeAndJoin() }
            val reader = AndroidAgentRuntime.builder(context).storage(root).model(model).buildAsync()
            try {
                assertEquals(before, reader.diagnostics.replaySessionEvents("first", "turn-first"))
                assertTrue(before.all { it.schemaVersion == 3 && it.threadId == "first" })
                assertTrue(before.any { it.type == SessionEventType.RUN_FINISHED })
                assertTrue(reader.diagnostics.querySessionEvents(SessionEventQuery("first", turnId = "turn-second")).isEmpty())
                assertTrue(reader.diagnostics.logStatus("first").durable)
                reader.deleteThread("first")
                assertTrue(reader.diagnostics.replaySessionEvents("first", "turn-first").isEmpty())
                assertTrue(reader.diagnostics.replaySessionEvents("second", "turn-second").isNotEmpty())
            } finally { reader.closeAndJoin() }
        } finally { root.deleteRecursively() }
    }

    @Test fun coldPagingReturnsEveryDurableRecordInOrderWithoutDuplicates() = runBlocking {
        val writer = store()
        val expected = try {
            val thread = writer.startThread(ThreadOptions(threadId = "paged"))
            repeat(5) { thread.record(RecordedTurn("request-$it", "reply-$it", "fixture", turnId = "turn-$it")) }
            writer.diagnostics.querySessionEvents(SessionEventQuery("paged"))
        } finally { writer.closeAndJoin() }
        val reader = store()
        try {
            val pages = mutableListOf<SessionEvent>()
            while (true) {
                val page = reader.diagnostics.querySessionEvents(SessionEventQuery("paged", afterSeq = pages.lastOrNull()?.seq, limit = 3))
                if (page.isEmpty()) break
                pages += page
            }
            assertTrue(expected.isNotEmpty())
            assertEquals(expected, pages)
            assertEquals(pages.size, pages.map { it.seq }.distinct().size)
            assertEquals(5, pages.count { it.payload is SessionEventPayload.RunFinished })
        } finally { reader.closeAndJoin() }
    }

    @Test fun deletionWaitsForAnAdmittedColdReaderAndDoesNotCutOffItsResult() = runBlocking {
        val writer = store()
        val expected = try {
            writer.startThread(ThreadOptions(threadId = "held")).record(RecordedTurn("question", "reply", "fixture", turnId = "one"))
            writer.diagnostics.replaySessionEvents("held", "one")
        } finally { writer.closeAndJoin() }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val projection = HeldFinishes(entered, release)
        val reader = AndroidAgentRuntime.builder(context).storage(root).model(unusedModel).projection(projection).buildAsync()
        try {
            coroutineScope {
                // Replay owns the cold load. Resuming a handle first would test its generation check instead of a read.
                val read = async(Dispatchers.IO) {
                    reader.diagnostics.replaySessionEvents("held", "one")
                }
                try {
                    assertTrue("reader did not enter the cold fold", entered.await(10, TimeUnit.SECONDS))
                    val deleted = async(Dispatchers.IO) { reader.deleteThread("held"); true }
                    assertNull("delete finished while the read held its log", withTimeoutOrNull(200) { deleted.await() })
                    release.countDown()
                    val actual = read.await()
                    assertEquals(expected, actual)
                    assertEquals(1, actual.count { it.payload is SessionEventPayload.RunFinished })
                    assertTrue(deleted.await())
                    assertFalse(reader.diagnostics.logStatus("held").exists)
                } finally { release.countDown() }
            }
        } finally { reader.closeAndJoin() }
    }

    @Test fun theDatabaseStaysInPrivateNoBackupOutsideTheWorkspace() = runBlocking {
        val runtime = store()
        try { runtime.startThread(ThreadOptions(threadId = "shape")).record(RecordedTurn("q", "a", "fixture")) }
        finally { runtime.closeAndJoin() }
        assertTrue(File(root, "log.db").isFile)
        assertTrue(root.canonicalPath.startsWith(target.noBackupFilesDir.canonicalPath + File.separator))
        assertFalse(root.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator))
        assertFalse(File(root, "shape").exists())
    }

    @Test fun aDeletedThreadStaysDeletedWhenAnotherProcessWouldReopenTheDatabase() = runBlocking {
        val writer = store()
        try {
            for (id in listOf("gone", "kept")) writer.startThread(ThreadOptions(threadId = id)).record(RecordedTurn("q", "a", "fixture"))
        } finally { writer.closeAndJoin() }
        val remover = store()
        try { remover.deleteThread("gone") } finally { remover.closeAndJoin() }
        val reader = store()
        try {
            assertFalse(reader.diagnostics.logStatus("gone").exists)
            assertTrue(reader.diagnostics.querySessionEvents(SessionEventQuery("gone")).isEmpty())
            assertEquals(listOf("kept"), reader.listThreads().map { it.id })
            assertTrue(reader.diagnostics.querySessionEvents(SessionEventQuery("kept")).isNotEmpty())
        } finally { reader.closeAndJoin() }
    }

    private suspend fun store() = AndroidAgentRuntime.builder(context).storage(root).model(unusedModel).buildAsync()
}

private class HeldFinishes(private val entered: CountDownLatch, private val release: CountDownLatch) : LogProjection<Int> {
    override val id = "held-finishes"
    override val version = 1
    override fun initial() = 0
    override fun apply(state: Int, event: SessionEvent): Int {
        if (event.payload !is SessionEventPayload.RunFinished) return state
        entered.countDown()
        check(release.await(10, TimeUnit.SECONDS)) { "Cold reader was never released" }
        return state + 1
    }
}
