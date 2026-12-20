@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.app.trajectory

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.noharry.agent.TurnInput
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.DeleteTreeResult
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.file.engine.FlogSessionStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Public `.flog` log API acceptance on app-private device storage. Every test owns only its isolated fixture root. */
@RunWith(AndroidJUnit4::class)
class TrajectoryColdReadDeviceTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixture by lazy {
        File(target.noBackupFilesDir, "trajectory-public-${UUID.randomUUID()}").apply { mkdirs() }
    }
    private val context by lazy {
        object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = fixture
            override fun getFilesDir(): File = File(fixture, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(fixture, "cache").apply { mkdirs() }
        }
    }
    private val root get() = File(fixture, "storage")
    private val unusedModel = object : ModelClient {
        override fun complete(request: ModelRequest): Flow<ModelEvent> =
            error("Read-only device checks never call a model")
    }
    private val replyModel = object : ModelClient {
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(
            ModelEvent.TextDelta("done"),
            ModelEvent.Completed,
        )
    }

    @After
    fun removeOnlyOwnedFixture() {
        check(fixture.canonicalFile.parentFile == target.noBackupFilesDir.canonicalFile)
        check(fixture.name.startsWith("trajectory-public-"))
        fixture.deleteRecursively()
    }

    @Test
    fun canonicalLogReopensAndKeepsSessionsIsolated() = runBlocking {
        val before = withRuntime(replyModel) { store, runtime ->
            val first = runtime.createSession(SessionOptions(sessionId = SessionId("first")))
            val second = runtime.createSession(SessionOptions(sessionId = SessionId("second")))
            assertEquals(TurnStatus.COMPLETED, first.startTurn(TurnInput.text("hello"), TurnOptions(turnId = "turn-first")).await().status)
            assertEquals(TurnStatus.COMPLETED, second.startTurn(TurnInput.text("hello"), TurnOptions(turnId = "turn-second")).await().status)
            store.loadEvents(TreeId("first"), StreamId("first"), turnId = TurnId("turn-first"))
        }
        withRuntime(unusedModel) { store, runtime ->
            val reopened = store.loadEvents(TreeId("first"), StreamId("first"), turnId = TurnId("turn-first"))
            assertTrue(before.isNotEmpty())
            assertEquals(before, reopened)
            assertTrue(reopened.all { it.streamId == StreamId("first") && it.turnId == TurnId("turn-first") })
            assertTrue(store.loadEvents(TreeId("first"), StreamId("first"), turnId = TurnId("turn-second")).isEmpty())
            assertNotNull(store.getSummary(SessionId("first")))
            assertTrue(runtime.deleteSession(SessionId("first")))
            assertTrue(store.loadEvents(TreeId("first"), StreamId("first"), turnId = TurnId("turn-first")).isEmpty())
            assertTrue(store.loadEvents(TreeId("second"), StreamId("second"), turnId = TurnId("turn-second")).isNotEmpty())
        }
    }

    @Test
    fun coldPagingReturnsEveryDurableRecordInOrderWithoutDuplicates() = runBlocking {
        val expected = withRuntime(replyModel) { store, runtime ->
            val session = runtime.createSession(SessionOptions(sessionId = SessionId("paged")))
            repeat(5) { idx ->
                val result = session.startTurn(TurnInput.text("request-$idx"), TurnOptions(turnId = "turn-$idx")).await()
                assertEquals(TurnStatus.COMPLETED, result.status)
            }
            store.loadEvents(TreeId("paged"), StreamId("paged"))
        }
        withRuntime(unusedModel) { store, runtime ->
            val pages = mutableListOf<StoredEvent>()
            while (true) {
                val after = pages.lastOrNull()?.seq ?: 0L
                val page = store.loadEvents(TreeId("paged"), StreamId("paged"), afterSeq = after, limit = 3)
                if (page.isEmpty()) break
                pages += page
            }
            assertTrue(expected.isNotEmpty())
            assertEquals(expected, pages)
            assertEquals(pages.size, pages.map { it.seq }.distinct().size)
            val snapshot = runtime.openSession(SessionId("paged")).snapshot()
            assertEquals(5, snapshot.items.count { it is SessionItem.AgentMessage })
        }
    }

    @Test
    fun activeLeaseFencesDeletionWhileLockFreeColdReadsStayConsistent() = runBlocking {
        val expected = withRuntime(replyModel) { store, runtime ->
            val session = runtime.createSession(SessionOptions(sessionId = SessionId("held")))
            assertEquals(TurnStatus.COMPLETED, session.startTurn(TurnInput.text("question"), TurnOptions(turnId = "one")).await().status)
            store.loadEvents(TreeId("held"), StreamId("held"), turnId = TurnId("one"))
        }
        val store = FlogSessionStore(root.path)
        try {
            val acquired = store.acquire(TreeId("held"), holderHint = "device-test")
            assertTrue("Expected Acquired lease, got $acquired", acquired is AcquireResult.Acquired)
            val lease = (acquired as AcquireResult.Acquired).lease
            try {
                val coldRead = store.loadEvents(TreeId("held"), StreamId("held"), turnId = TurnId("one"))
                assertEquals(expected, coldRead)
                val blockedDelete = store.deleteTree(TreeId("held"))
                assertTrue("Delete must be fenced while lease is held, got $blockedDelete", blockedDelete is DeleteTreeResult.Busy)
            } finally {
                lease.release()
            }
            val deleted = store.deleteTree(TreeId("held"))
            assertTrue("Expected Deleted after lease release, got $deleted", deleted is DeleteTreeResult.Deleted)
            assertNull(store.getSummary(SessionId("held")))
            assertTrue(store.loadEvents(TreeId("held"), StreamId("held")).isEmpty())
        } finally {
            store.close()
        }
    }

    @Test
    fun theFlogStoreStaysInPrivateNoBackupOutsideTheWorkspace() = runBlocking {
        withRuntime(replyModel) { _, runtime ->
            val session = runtime.createSession(SessionOptions(sessionId = SessionId("shape")))
            assertEquals(TurnStatus.COMPLETED, session.startTurn(TurnInput.text("q")).await().status)
        }
        assertFalse(File(root, "log.db").exists())
        assertTrue(File(root, "trees").walkTopDown().any { it.isFile && it.name == "shape.flog" })
        assertTrue(File(root, "owners").walkTopDown().any { it.isFile && it.name == "shape.lock" })
        assertTrue(root.canonicalPath.startsWith(target.noBackupFilesDir.canonicalPath + File.separator))
        assertFalse(root.canonicalPath.startsWith(context.filesDir.canonicalPath + File.separator))
        assertFalse(File(root, "shape").exists())
    }

    @Test
    fun aDeletedSessionStaysDeletedWhenAnotherStoreReopensStorage() = runBlocking {
        withRuntime(replyModel) { _, runtime ->
            for (id in listOf("gone", "kept")) {
                val session = runtime.createSession(SessionOptions(sessionId = SessionId(id)))
                assertEquals(TurnStatus.COMPLETED, session.startTurn(TurnInput.text("q")).await().status)
            }
        }
        withRuntime(unusedModel) { _, remover ->
            assertTrue(remover.deleteSession(SessionId("gone")))
        }
        withRuntime(unusedModel) { store, reader ->
            assertNull(store.getSummary(SessionId("gone")))
            assertTrue(store.loadEvents(TreeId("gone"), StreamId("gone")).isEmpty())
            assertEquals(listOf(SessionId("kept")), reader.listSessions().items.map { it.id })
            assertTrue(store.loadEvents(TreeId("kept"), StreamId("kept")).isNotEmpty())
        }
    }

    private suspend fun <T> withRuntime(
        model: ModelClient,
        block: suspend (FlogSessionStore, DefaultAgentRuntime) -> T,
    ): T {
        val store = FlogSessionStore(root.path)
        val runtime = DefaultAgentRuntime(store, RuntimeConfig(modelClient = model))
        return try {
            block(store, runtime)
        } finally {
            runtime.shutdown()
            store.close()
        }
    }
}
