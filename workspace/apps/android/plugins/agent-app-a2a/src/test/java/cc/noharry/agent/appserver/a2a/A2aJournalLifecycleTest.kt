@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class,
    cc.noharry.agent.a2a.ExperimentalA2aClientApi::class)
package cc.noharry.agent.appserver.a2a

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.a2a.*
import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.appendAppDeliveryRecord
import java.io.File
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class A2aJournalLifecycleTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var host: PluginHost
    private lateinit var ctx: PluginContext
    @After fun close() {
        A2aDelegations.stop()
        if (::host.isInitialized) host.setEnabled("a2a", false)
        AppServerTesting.reset()
    }
    @Test fun concurrentTrackingOfOneTaskLeavesOnlyOneRemotePoller() = runBlocking {
        capture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val appends = AtomicInteger()
        val facts = object : PluginFacts by ctx.facts {
            override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long {
                if (kind == "delegated" && appends.incrementAndGet() == 1) { entered.complete(Unit); release.await() }
                return ctx.facts.append(threadId, kind, body, key)
            }
        }
        A2aDelegations.start(object : PluginContext by ctx { override val facts = facts })
        val polls = AtomicInteger()
        val polled = CompletableDeferred<Unit>()
        val first = JournalHangingClient { polls.incrementAndGet(); polled.complete(Unit) }
        val second = JournalHangingClient { polls.incrementAndGet(); polled.complete(Unit) }
        val task = A2aDelegation("Fixture", "same-task", "request", System.currentTimeMillis(), threadId = "origin")
        val remote = RemoteAgentRef("fixture", URI("https://example.com/a2a"))
        val firstTrack = async(start = CoroutineStart.UNDISPATCHED) { A2aDelegations.track(task, first, remote) }
        withTimeout(5000) { entered.await() }
        val secondTrack = async(start = CoroutineStart.UNDISPATCHED) { A2aDelegations.track(task, second, remote) }
        release.complete(Unit)
        withTimeout(5000) { firstTrack.await(); secondTrack.await() }
        withTimeout(8000) { polled.await() }
        delay(500)
        assertEquals("A task must have one poll owner after two concurrent track calls", 1, polls.get())
    }
    @Test fun aLargeSettledReportCanCommitAndRetainItsFullPayloadAfterRestart() = runBlocking {
        capture()
        val journal = A2aJournal(ctx.facts)
        val task = A2aDelegation("Fixture", "large-task", "request", System.currentTimeMillis(), threadId = "origin")
        val entry = journal.delegated(task)
        val text = "x".repeat(80_000)
        val logged = journal.report(task.taskId, "DONE", A2aReport(text, text, task.taskId),
            entry.view.copy(stage = DelegationStage.REPORTING, outcome = text, said = text), DelegationStage.DONE, "", emptyList())
        assertEquals(text, logged.report.model)
        host.setEnabled("a2a", false)
        AppServerTesting.reset()
        capture()
        val restored = A2aJournal(ctx.facts).read().reports.values.single()
        assertEquals(text, restored.report.model)
        assertEquals(text, restored.report.display)
    }
    @Test fun startupResumeCannotCloseANewerTrackOfTheSameTask() = runBlocking {
        capture()
        val journal = A2aJournal(ctx.facts)
        val task = A2aDelegation("Fixture", "resume-task", "request", System.currentTimeMillis(), threadId = "origin")
        journal.delegated(task)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delivered = CompletableDeferred<Unit>()
        val polled = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val facts = object : PluginFacts by ctx.facts {
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val base = ctx.facts.projection(projection)
                return object : FactView<S> by base {
                    override suspend fun host(): S {
                        val state = base.host()
                        // initialize/read, resume/read, then the old resume's missing-settings settle/read.
                        if (reads.incrementAndGet() == 3) { entered.complete(Unit); release.await() }
                        return state
                    }
                }
            }
        }
        A2aDelegations.start(object : PluginContext by ctx {
            override val facts = facts
            override suspend fun deliver(delivery: Delivery) { delivered.complete(Unit) }
        })
        withTimeout(5000) { entered.await() }
        val track = async(start = CoroutineStart.UNDISPATCHED) {
            A2aDelegations.track(task, JournalHangingClient { polled.complete(Unit) }, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
        }
        // A serialized implementation may hold track until resume finishes; the old implementation completes it now.
        withTimeoutOrNull(1000) { track.await() }
        release.complete(Unit)
        withTimeout(8000) { track.await(); polled.await() }
        assertTrue("A stale startup recovery must not close the newly tracked round", journal.read().entries.getValue(task.taskId).open)
    }
    @Test fun theJournalFollowsTheHostStreamAloneSoNoConversationIsReadForIt() = runBlocking {
        // Q9: the journal is on the host stream; following every log read each conversation at a start and a turn.
        capture()
        val everyLog = AtomicInteger()
        val hostAlone = CompletableDeferred<Unit>()
        val facts = object : PluginFacts by ctx.facts {
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val base = ctx.facts.projection(projection)
                return object : FactView<S> by base {
                    override fun follow(listener: (String?, S) -> Unit): AutoCloseable { everyLog.incrementAndGet(); return base.follow(listener) }
                    override fun followHost(listener: (S) -> Unit): AutoCloseable { hostAlone.complete(Unit); return base.followHost(listener) }
                }
            }
        }
        A2aDelegations.start(object : PluginContext by ctx { override val facts = facts })
        withTimeout(5000) { hostAlone.await() }
        assertEquals("no follower of every log", 0, everyLog.get())
    }

    @Test fun cancellationDuringInitialJournalCommitCannotLeaveANewPollerBehind() = runBlocking {
        capture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val cancellationRead = CompletableDeferred<Unit>()
        val blocked = AtomicBoolean()
        val facts = object : PluginFacts by ctx.facts {
            override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long {
                if (kind == "delegated") { blocked.set(true); entered.complete(Unit); release.await(); blocked.set(false) }
                return ctx.facts.append(threadId, kind, body, key)
            }
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val base = ctx.facts.projection(projection)
                return object : FactView<S> by base {
                    override suspend fun host(): S = base.host().also { if (blocked.get()) cancellationRead.complete(Unit) }
                }
            }
        }
        A2aDelegations.start(object : PluginContext by ctx { override val facts = facts })
        val task = A2aDelegation("Fixture", "cancel-task", "request", System.currentTimeMillis(), threadId = "origin")
        val track = async(start = CoroutineStart.UNDISPATCHED) {
            A2aDelegations.track(task, JournalHangingClient {}, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
        }
        withTimeout(5000) { entered.await() }
        A2aDelegations.cancel(task.taskId)
        withTimeoutOrNull(1000) { cancellationRead.await() }
        release.complete(Unit)
        withTimeout(5000) { track.await() }
        val journal = A2aJournal(ctx.facts)
        withTimeoutOrNull(1000) {
            while (journal.read().entries[task.taskId]?.open != false) delay(10)
        }
        assertFalse("Cancellation must serialize with the pending track commit", journal.read().entries.getValue(task.taskId).open)
    }
    @Test fun preUpgradeLegacyDelegationsFileIsNotImportedAndDoesNotBlockTracking() = runBlocking {
        capture()
        val file = File(app.noBackupFilesDir, "a2a-delegations.json")
        file.writeText("""[{"agentLabel":"Fixture","taskId":"old-task","request":"old request","startedAt":1,"profileId":"profile"}]""")
        A2aDelegations.start(ctx)
        val polled = CompletableDeferred<Unit>()
        val task = A2aDelegation("Fixture", "new-task", "new request", System.currentTimeMillis(), threadId = "origin")
        withTimeout(5000) {
            A2aDelegations.track(task, JournalHangingClient { polled.complete(Unit) }, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
            polled.await()
        }
        assertFalse(File(file.parentFile, "legacy-0.5").exists())
        assertEquals(setOf("new-task"), A2aJournal(ctx.facts).read().entries.keys)
    }
    @Test fun aValidLongRemoteTaskIdentifierDoesNotOverflowFactIdempotencyKeys() = runBlocking {
        capture()
        val journal = A2aJournal(ctx.facts)
        val id = "remote-task-" + "x".repeat(240)
        val delegation = A2aDelegation("Fixture", id, "request", System.currentTimeMillis(), threadId = "origin")
        val first = journal.delegated(delegation)
        journal.delegated(delegation)
        assertEquals(setOf(id), journal.read().entries.keys)
        val report = journal.report(id, "DONE", A2aReport("result", "model result", id), first.view,
            DelegationStage.DONE, "", emptyList())
        assertEquals(id, report.report.taskId)
        assertEquals(report, journal.report(id, "DONE", report.report, first.view, DelegationStage.DONE, "", emptyList()))
    }
    @Test fun cancellationStillCallsTheRemoteForAPooledClient() = cancelRemote(ownedClient = false)
    @Test fun cancellationKeepsARestoredOwnedClientOpenUntilItsRemoteRequestFinishes() = cancelRemote(ownedClient = true)

    private fun cancelRemote(ownedClient: Boolean) = runBlocking {
        capture()
        A2aDelegations.start(ctx)
        val polled = CompletableDeferred<Unit>()
        val cancelled = AtomicInteger()
        val closed = AtomicBoolean()
        val cancelledWhileOpen = AtomicBoolean()
        val client = object : JournalHangingClient({ polled.complete(Unit) }) {
            override suspend fun cancelTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> {
                cancelled.incrementAndGet()
                cancelledWhileOpen.set(!closed.get())
                return A2aResult.Success(A2aTask(taskId, status = A2aTask.Status.CANCELLED))
            }
            override fun close() { closed.set(true) }
        }
        if (ownedClient) {
            // resume() owns clients it creates; reproduce that lease without changing production entry points.
            val field = A2aDelegations.javaClass.getDeclaredField("host").apply { isAccessible = true }
            val owned = field.get(A2aDelegations)!!
            owned.javaClass.getDeclaredMethod("own", A2aClient::class.java).apply { isAccessible = true }.invoke(owned, client)
        }
        val task = A2aDelegation("Fixture", "remote-cancel", "request", System.currentTimeMillis(), threadId = "origin")
        A2aDelegations.track(task, client, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
        withTimeout(8000) { polled.await() }
        A2aDelegations.cancel(task.taskId)
        val journal = A2aJournal(ctx.facts)
        withTimeout(5000) { while (journal.read().entries.getValue(task.taskId).view.stage != DelegationStage.CANCELLED) delay(10) }
        withTimeoutOrNull(1000) { while (cancelled.get() == 0) delay(10) }
        assertEquals("Local cancellation must still reach the remote", 1, cancelled.get())
        assertTrue("The owned client's lease must survive until cancelTask", cancelledWhileOpen.get())
        assertEquals("Only a resume-owned client closes after the cancellation", ownedClient, closed.get())
    }
    @Test fun actualFollowerCommitsItsReportBeforeStableDeliveryAndP12DoneConsumesItAfterRestart() = runBlocking {
        capture()
        val deliveries = kotlinx.coroutines.channels.Channel<Delivery>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        fun attach() {
            val real = ctx
            A2aDelegations.start(object : PluginContext by real {
                override fun currentThread(): String? = "other-selected-thread"
                override suspend fun deliver(delivery: Delivery) {
                        val state = A2aJournal(real.facts).read()
                        assertFalse(state.entries.getValue("settled-task").open)
                        assertEquals(delivery.key, state.reports.values.single().report.deliveryKey)
                        assertEquals("origin", delivery.threadId)
                    deliveries.trySend(delivery)
                }
            })
        }
        attach()
        val task = A2aDelegation("Fixture", "settled-task", "request", System.currentTimeMillis(), threadId = "origin")
        val client = object : JournalHangingClient({}) {
            override suspend fun getTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> = A2aResult.Success(
                A2aTask(taskId, "remote-context", A2aTask.Status.COMPLETED, statusMessage = A2aMessage(role = A2aMessage.Role.AGENT, parts = listOf(A2aPart.Text("Settled fixture")))))
        }
        A2aDelegations.track(task, client, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
        val first = withTimeout(8000) { deliveries.receive() }
        A2aDelegations.stop(); host.setEnabled("a2a", false); AppServerTesting.reset(); capture(); attach()
        val restored = withTimeout(5000) { deliveries.receive() }
        assertEquals(first.key, restored.key)
        assertEquals(first.threadId, restored.threadId)
        val runtime = withContext(Dispatchers.IO) { AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).buildStore() }
        try { runtime.appendAppDeliveryRecord(SessionEventPayload.DeliveryDone(requireNotNull(first.key), "origin", "delivery-turn", "TURN")) }
        finally { runtime.closeAndJoin() }
        assertTrue(A2aJournal(ctx.facts).read().reports.isEmpty())
        A2aDelegations.stop(); host.setEnabled("a2a", false); AppServerTesting.reset(); capture()
        assertTrue(A2aJournal(ctx.facts).read().reports.isEmpty())
    }
    private fun capture() {
        host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "a2a"
            override fun apply(context: PluginContext) { ctx = context }
        }), object : PluginSwitches {
            override fun isOn(id: String) = true
            override fun set(id: String, on: Boolean) = Unit
        })
        host.startAll()
    }

    @Test fun corruptPreUpgradeDelegationsDoNotPreventNewTrackingOrCreateImportFacts() = runBlocking {
        capture()
        val file = File(app.noBackupFilesDir, "a2a-delegations.json")
        val damaged = "[{\"taskId\":\"old-task\",\"request\":\"broken\""
        file.writeText(damaged)
        A2aDelegations.start(ctx)
        val polled = CompletableDeferred<Unit>()
        val task = A2aDelegation("Fixture", "new-task", "new request", System.currentTimeMillis(), threadId = "origin")
        withTimeout(5000) {
            A2aDelegations.track(task, JournalHangingClient { polled.complete(Unit) }, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
            polled.await()
        }
        assertFalse(File(file.parentFile, "legacy-0.5").exists())
        assertEquals(setOf("new-task"), A2aJournal(ctx.facts).read().entries.keys)
        val runtime = withContext(Dispatchers.IO) { AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).buildStore() }
        try { assertEquals(0, runtime.hostLog.events().count { (it.payload as? SessionEventPayload.Fact)?.kind == "import.failed" }) }
        finally { runtime.closeAndJoin() }
    }

    @Test fun startupWaitHasABoundedDeadlineAndThrowsNormalExceptionNotCancellation() = kotlinx.coroutines.test.runTest {
        val waiting = CompletableDeferred<Unit>()
        val call = async { runCatching { awaitDelegationStartup(waiting) } }
        testScheduler.advanceTimeBy(30_001)
        val failure = call.await().exceptionOrNull()
        assertTrue("Startup timeout must not abort the turn as CancellationException, got $failure", failure is IllegalStateException)
        assertFalse(failure is CancellationException)
        assertFalse("Timing out one tool must not cancel shared startup", waiting.isCancelled)
    }

    @Test fun aCancellationWriteFailureIsContainedAndCanBeRetried() = runBlocking {
        capture()
        val reject = AtomicBoolean()
        val facts = object : PluginFacts by ctx.facts {
            override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long {
                if (kind == "state" && reject.get()) throw java.io.IOException("fixture store closing")
                return ctx.facts.append(threadId, kind, body, key)
            }
        }
        A2aDelegations.start(object : PluginContext by ctx { override val facts = facts })
        val polled = CompletableDeferred<Unit>()
        val task = A2aDelegation("Fixture", "cancel-write", "request", System.currentTimeMillis())
        A2aDelegations.track(task, JournalHangingClient { polled.complete(Unit) }, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
        withTimeout(5000) { polled.await() }
        reject.set(true)
        org.robolectric.shadows.ShadowLog.clear()
        A2aDelegations.cancel(task.taskId)
        withTimeout(5000) { while (org.robolectric.shadows.ShadowLog.getLogsForTag("DebugA2aDelegation").none {
            it.msg.startsWith("A2A cancellation failed")
        }) delay(10) }
        reject.set(false)
        A2aDelegations.cancel(task.taskId)
        withTimeout(5000) { while (A2aJournal(ctx.facts).read().entries.getValue(task.taskId).open) delay(10) }
        assertEquals(DelegationStage.CANCELLED, A2aJournal(ctx.facts).read().entries.getValue(task.taskId).view.stage)
    }

    @Test fun clearDoesNotWaitForASuspendedFollowerCleanup() = runBlocking {
        capture()
        A2aDelegations.start(ctx)
        val polled = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val client = object : JournalHangingClient({}) {
            override suspend fun getTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> {
                try { polled.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { release.await(); finished.complete(Unit) } }
            }
        }
        A2aDelegations.track(A2aDelegation("Fixture", "cleared", "request", System.currentTimeMillis()), client, RemoteAgentRef("fixture", URI("https://example.com/a2a")))
        withTimeout(5000) { polled.await() }
        val caller = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val clear = caller.submit { A2aDelegations.clear() }
            try { clear.get(1, java.util.concurrent.TimeUnit.SECONDS) }
            finally { release.complete(Unit) }
            withTimeout(5000) { finished.await() }
            assertTrue(A2aDelegations.views.value.isEmpty())
        } finally { caller.shutdownNow(); release.complete(Unit) }
    }

    @Test fun aDuplicateTrackWaitingForOldCleanupCannotWriteIntoTheClearedStore() = runBlocking {
        capture()
        A2aDelegations.start(contextWithoutJournalFollower())
        val polled = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val client = object : JournalHangingClient({}) {
            override suspend fun getTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> {
                try { polled.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { cleanup.complete(Unit); release.await(); finished.complete(Unit) } }
            }
        }
        val task = A2aDelegation("Fixture", "same-task-clear", "request", System.currentTimeMillis())
        val remote = RemoteAgentRef("fixture", URI("https://example.com/a2a"))
        A2aDelegations.track(task, client, remote)
        withTimeout(5000) { polled.await() }
        val replacing = async { runCatching { A2aDelegations.track(task, JournalHangingClient {}, remote) } }
        try {
            withTimeout(5000) { cleanup.await() }
            A2aDelegations.clear()
            AppServerTesting.reset()
            val root = File(app.noBackupFilesDir, "app-server")
            check(!root.exists() || root.deleteRecursively())
            release.complete(Unit)
            withTimeout(5000) { finished.await() }
            val outcome = withTimeout(5000) { replacing.await() }
            val failure = outcome.exceptionOrNull()
            assertTrue("Plugin clear/stop must report IllegalStateException rather than cancelling caller turn, got $failure", failure is IllegalStateException)
            assertFalse(failure is CancellationException)
            assertTrue("The old operation must not resurrect its delegation", A2aJournal(ctx.facts).read().entries.isEmpty())
        } finally { release.complete(Unit); replacing.cancel() }
    }

    private fun contextWithoutJournalFollower(): PluginContext {
        // The standalone fixture resets the store before it deletes the root. Keep its passive reader
        // idle through that reset while the test still exercises real journal reads and writes.
        val facts = object : PluginFacts by ctx.facts {
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val view = ctx.facts.projection(projection)
                return object : FactView<S> by view {
                    override fun followHost(listener: (S) -> Unit): AutoCloseable = AutoCloseable {}
                }
            }
        }
        return object : PluginContext by ctx { override val facts = facts }
    }
}

private open class JournalHangingClient(private val onPoll: () -> Unit) : A2aClient {
    override suspend fun getAgentCard(remote: RemoteAgentRef): A2aResult<A2aAgentCard> = error("unused")
    override suspend fun sendMessage(remote: RemoteAgentRef, request: A2aSendMessageRequest): A2aResult<A2aSendMessageResult> = error("unused")
    override fun streamMessage(remote: RemoteAgentRef, request: A2aSendMessageRequest): Flow<A2aStreamEvent> = emptyFlow()
    override suspend fun getTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> { onPoll(); awaitCancellation() }
    override suspend fun cancelTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> = error("unused")
    override fun resubscribeTask(remote: RemoteAgentRef, taskId: String): Flow<A2aStreamEvent> = emptyFlow()
    override fun close() = Unit
}
