@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.a2a.ExperimentalA2aClientApi::class)

package cc.noharry.agent.appserver.a2a

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.a2a.*
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.runtime.LogProjectionHarness
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.model.*
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** No test writes P12 records itself. Only a SIGKILL ends the producing process. */
internal object A2aKillProof {
    fun run() {
        for (cut in listOf("report", "queued", "done")) {
            val root = Files.createTempDirectory("a2a-kill-").toFile()
            try {
                launch(root, "produce", cut, kill = true)
                repeat(2) { launch(root, "recover", cut, kill = false) }
                assertEquals("$cut: exactly one request saw the remote report", listOf("report"), File(root, "model-requests").readLines())
            } finally { root.deleteRecursively() }
        }
    }

    private fun launch(root: File, mode: String, cut: String, kill: Boolean) {
        val marker = File(root, "ready")
        marker.delete()
        val output = File(root, "$mode-output")
        val cp = checkNotNull(System.getProperty("bothy.a2aKillClasspath")) { "Test runtime classpath is required for the separate process" }
        val java = File(System.getProperty("java.home"), "bin/java").path
        val temporary = File(root, "tmp").apply { mkdirs() }
        val command = listOf(java, "-Dbothy.a2aKillRoot=${root.path}", "-Dbothy.a2aKillMode=$mode", "-Dbothy.a2aKillCut=$cut",
            "-Djava.io.tmpdir=${temporary.path}", "-cp", cp, A2aKillMain::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output).start()
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            while (!marker.exists() && process.isAlive && System.nanoTime() < until) Thread.sleep(10)
            assertTrue("$mode/$cut reached its durable boundary: ${output.readText().takeLast(8000)}", marker.isFile)
            assertEquals(mode, marker.readText())
            if (kill) {
                assertTrue(process.isAlive)
                process.destroyForcibly()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertNotEquals(0, process.exitValue())
            } else {
                assertTrue("recovery exited", process.waitFor(30, TimeUnit.SECONDS))
                assertEquals(output.readText().takeLast(8000), 0, process.exitValue())
            }
        } finally { process.destroyForcibly(); process.waitFor(10, TimeUnit.SECONDS) }
    }
}

internal object A2aKillMain {
    @JvmStatic fun main(args: Array<String>) {
        val result = JUnitCore().run(Request.method(A2aProcessWorkload::class.java, "exercise"))
        result.failures.forEach { it.exception.printStackTrace() }
        kotlin.system.exitProcess(if (result.wasSuccessful()) 0 else 1)
    }
}

/** Each child process uses this root for actual app-private data, so restarts share only persisted data. */
class A2aProcessApplication : Application() {
    override fun getNoBackupFilesDir(): File = owned("no_backup") ?: super.getNoBackupFilesDir()
    override fun getFilesDir(): File = owned("files") ?: super.getFilesDir()
    override fun getCacheDir(): File = owned("cache") ?: super.getCacheDir()
    private fun owned(name: String): File? = System.getProperty("bothy.a2aKillRoot")?.let { File(it, name).apply { mkdirs() } }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = A2aProcessApplication::class)
class A2aProcessWorkload {
    private val app: Application by lazy { ApplicationProvider.getApplicationContext() }
    private val root get() = File(System.getProperty("bothy.a2aKillRoot"))
    private val mode get() = System.getProperty("bothy.a2aKillMode")
    private val cut get() = System.getProperty("bothy.a2aKillCut")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var ctx: PluginContext
    private lateinit var client: ServerClient

    @Test fun exercise() {
        assumeTrue("Only the separate-process driver runs this workload", System.getProperty("bothy.a2aKillRoot") != null)
        start()
        if (mode == "produce") produce() else recover()
    }

    private fun start() {
        app.getSharedPreferences("app_server_plugins", 0).edit().putBoolean("a2a", true).commit()
        AppServer.install(app, AppServerConfig("a2a-process-fixture", simulatedBackend = true,
            simulatedModel = { object : ModelClient {
                override fun complete(request: ModelRequest): Flow<ModelEvent> {
                    assertTrue("The real model request must contain the report", request.messages.toString().contains(REPORT))
                    FileOutputStream(File(root, "model-requests"), true).use { it.write("report\n".toByteArray()); it.fd.sync() }
                    return flowOf(ModelEvent.ToolCall("finish-fixture", "finish", """{"response":"fixture delivered"}"""), ModelEvent.Completed)
                }
            } }, plugins = listOf(object : AppServerPlugin {
                override val id = "a2a"
                override fun apply(context: PluginContext) {
                    ctx = context
                    val intercepted = object : PluginContext by context {
                        override suspend fun deliver(delivery: Delivery) {
                            if (mode == "produce" && cut == "report") {
                                assertTrue(events().none { it.payload is SessionEventPayload.DeliveryQueued })
                                boundary()
                            }
                            context.deliver(delivery)
                            if (mode == "produce" && cut == "queued") {
                                val events = events()
                                assertEquals(1, events.count { it.payload is SessionEventPayload.DeliveryQueued })
                                assertTrue(events.none { it.payload is SessionEventPayload.DeliveryClaimed })
                                boundary()
                            }
                        }
                    }
                    A2aDelegations.start(intercepted)
                    context.onStop(A2aDelegations::stop)
                }
            })))
        client = ServerClient(AppServer.connect(app), ClientInfo("a2a-process-fixture"), ClientCapabilities(presentation = true), scope)
        onMain {
            client.connect()
            client.notify(PresentationReports.STATE, PresentationState(ready = true,
                readingUntilEpochMillis = if (mode == "produce" && cut != "done") Long.MAX_VALUE else 0))
            delay(50)
            withTimeout(15_000) { while (client.state.value.activeSessionId.isBlank()) delay(10) }
        }
    }

    private fun produce() {
        onMain {
            val origin = client.state.value.activeSessionId
            A2aDelegations.track(A2aDelegation("Fixture", "kill-task", "original fixture request", System.currentTimeMillis(), threadId = origin),
                CompletedFixtureClient(), RemoteAgentRef("fixture", URI("https://example.com/a2a")))
            withTimeout(90_000) {
                while (true) {
                    if (cut == "done" && events().any { it.payload is SessionEventPayload.DeliveryDone } &&
                        File(root, "model-requests").takeIf { it.exists() }?.readLines() == listOf("report")) boundary()
                    delay(10)
                }
            }
        }
        error("The producing process must be killed")
    }

    private fun recover() {
        try { onMain {
            withTimeout(30_000) { while (events().none { it.payload is SessionEventPayload.DeliveryDone }) delay(10) }
            val events = events()
            val reports = events.filter { (it.payload as? SessionEventPayload.Fact)?.kind == "report" }
            val queued = events.mapNotNull { it.payload as? SessionEventPayload.DeliveryQueued }
            val claimed = events.mapNotNull { it.payload as? SessionEventPayload.DeliveryClaimed }
            val done = events.mapNotNull { it.payload as? SessionEventPayload.DeliveryDone }.single()
            assertEquals(1, reports.size); assertEquals(1, queued.size); assertEquals(1, claimed.size)
            assertEquals("a2a:kill-task:1", done.key)
            assertEquals(queued.single().key, done.key)
            assertEquals(queued.single().thread, done.thread)
            assertEquals("TURN", done.outcome)
            val state = A2aJournal(ctx.facts).read()
            assertTrue(state.reports.isEmpty())
            assertEquals(DelegationStage.DONE, state.entries.getValue("kill-task").view.stage)
            LogProjectionHarness.check(A2aProjection, events, ctx.facts.projection(A2aProjection).host(), snapshots = events.size)
            withStore { runtime ->
                val query = SessionEventQuery(done.thread, turnId = done.turn)
                withTimeout(30_000) { while (runtime.diagnostics.querySessionEvents(query).none { it.payload is SessionEventPayload.RunFinished }) delay(10) }
                val turn = runtime.diagnostics.querySessionEvents(query)
                assertEquals(1, turn.count { it.payload is SessionEventPayload.RunStarted })
                assertEquals(1, turn.count { it.payload is SessionEventPayload.RunFinished })
                assertTrue(turn.any { (it.payload as? SessionEventPayload.UserMessage)?.text?.contains(REPORT) == true })
                val end = turn.mapNotNull { it.payload as? SessionEventPayload.RunFinished }.single()
                if (cut == "done" && end.recovered && end.finalResponse.isEmpty()) {
                    // F8 acknowledges acceptance by the model, which the fsynced request observation proved before kill.
                    assertEquals("INTERRUPTED", end.status)
                    assertEquals("PROCESS_ENDED", end.error?.code)
                } else {
                    assertEquals("COMPLETED", end.status)
                    assertEquals("fixture delivered", end.finalResponse)
                    assertTrue(runtime.resumeThread(done.thread).items().any { it is cc.noharry.agent.ThreadItem.AgentMessage && "fixture delivered" in it.text })
                }
            }
            assertEquals(listOf("report"), File(root, "model-requests").readLines())
        } } finally {
            onMain { client.close() }
            A2aDelegations.stop(); scope.cancel(); AppServerTesting.reset()
        }
        val marker = File(root, "ready.tmp")
        marker.writeText("recover")
        Files.move(marker.toPath(), File(root, "ready").toPath(), ATOMIC_MOVE)
    }

    private suspend fun boundary(): Nothing {
        val marker = File(root, "ready.tmp")
        FileOutputStream(marker).use { it.write("produce".toByteArray()); it.fd.sync() }
        Files.move(marker.toPath(), File(root, "ready").toPath(), ATOMIC_MOVE)
        awaitCancellation()
    }
    private suspend fun events() = withStore { it.hostLog.events() }
    private suspend fun <T> withStore(block: suspend (cc.noharry.agent.AgentRuntime) -> T): T = withContext(Dispatchers.IO) {
        val runtime = AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).buildStore()
        try { block(runtime) } finally { runtime.closeAndJoin() }
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val result = scope.async { block() }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(100)
        while (!result.isCompleted && System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5)); Thread.sleep(5)
        }
        return result.getCompleted()
    }
}

private class CompletedFixtureClient : A2aClient {
    override suspend fun getTask(remote: RemoteAgentRef, taskId: String) = A2aResult.Success(A2aTask(taskId,
        status = A2aTask.Status.COMPLETED, statusMessage = A2aMessage(role = A2aMessage.Role.AGENT, parts = listOf(A2aPart.Text(REPORT)))))
    override suspend fun getAgentCard(remote: RemoteAgentRef): A2aResult<A2aAgentCard> = error("unused")
    override suspend fun sendMessage(remote: RemoteAgentRef, request: A2aSendMessageRequest): A2aResult<A2aSendMessageResult> = error("unused")
    override fun streamMessage(remote: RemoteAgentRef, request: A2aSendMessageRequest): Flow<A2aStreamEvent> = emptyFlow()
    override suspend fun cancelTask(remote: RemoteAgentRef, taskId: String): A2aResult<A2aTask> = error("unused")
    override fun resubscribeTask(remote: RemoteAgentRef, taskId: String): Flow<A2aStreamEvent> = emptyFlow()
    override fun close() = Unit
}

private const val REPORT = "REMOTE_REPORT_SENTINEL"
