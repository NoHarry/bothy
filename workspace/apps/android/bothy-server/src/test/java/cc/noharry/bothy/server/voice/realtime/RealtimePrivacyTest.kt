@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class, cc.noharry.agent.spi.InternalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice.realtime

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ClientInfo
import cc.noharry.agent.appserver.protocol.client.ServerClient
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionJson
import cc.noharry.bothy.server.server.ServerLink
import cc.noharry.bothy.server.voice.VoiceHistory
import cc.noharry.bothy.server.voice.VoiceLog
import cc.noharry.bothy.voice.NearSpeechGate
import cc.noharry.bothy.voice.VoiceAudioSource
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Synthetic service events and real storage: no microphone or remote service is opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RealtimePrivacyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val taskFacts = LinkedBlockingQueue<List<SessionEvent>>()
    private val endingFacts = LinkedBlockingQueue<List<SessionEvent>>()
    private lateinit var ctx: PluginContext
    private lateinit var client: ServerClient

    @Test fun onlyActedSpeechReachesTheOriginalThreadBeforeItsRecordedReply() {
        startServer()
        val origin = ctx.currentThread()!!
        val service = MockWebServer()
        val toolResults = LinkedBlockingQueue<String>()
        service.enqueue(connection())
        service.enqueue(connection(toolResults))
        val voice = voice(service)
        try {
            voice.start()
            val socket = sockets.poll(10, TimeUnit.SECONDS)!!
            ignoredSpeech(socket, voice, origin)
            acceptedSpeech(socket, voice, origin)
            delayedSelection(socket, origin)
            replacedAndReconnected(socket, voice, origin, toolResults)
        } finally {
            voice.stop()
            service.shutdown()
            onMain { client.close() }
            main.cancel()
            AppServerTesting.reset()
        }
    }

    @Test fun aToolResultReplyCannotAcceptOverlappingSpeech() =
        verifyToolResultReplyPrivacy(speechBeforeResult = true)

    @Test fun toolResultAudioCannotAcceptSpeechThatStartsWhileWaitingForTheReply() =
        verifyToolResultReplyPrivacy(speechBeforeResult = false)

    @Test fun rejectedToolResultSendStillDisownsTheOpenResponse() = runBlocking {
        val history = RealtimeInputHistory(this)
        history.toolResultAttempted(sourceResponseOpen = true, sent = false)
        history.begin("overlap")
        history.heard("bystander", 0L, 1L, "overlap")
        assertTrue(history.uncorrelated)
        assertNull(history.accept())

        history.responseDone()
        history.begin("fresh")
        assertFalse("a rejected send has no result reply to wait for", history.uncorrelated)
    }

    private fun verifyToolResultReplyPrivacy(speechBeforeResult: Boolean) {
        startServer()
        val thread = ctx.currentThread()!!
        val service = MockWebServer()
        val result = CompletableDeferred<String>()
        val requests = LinkedBlockingQueue<String>()
        val toolResults = LinkedBlockingQueue<String>()
        service.enqueue(connection(toolResults))
        val voice = voice(service, RealtimeAgent { request, _, _ ->
            requests += request
            result.await()
        })
        try {
            voice.start()
            val socket = sockets.poll(10, TimeUnit.SECONDS)!!
            started(socket)
            completed(socket, "Synthetic first request")
            tool(socket, ASK_XIAOBO, callId = "first")
            assertTrue(requests.poll(10, TimeUnit.SECONDS).orEmpty().contains("Synthetic first request"))
            if (speechBeforeResult) {
                socket.send("""{"type":"response.done"}""")
                bystanderSpeech(socket, voice)
            }
            result.complete("Synthetic task result")
            val firstResult = toolResults.poll(10, TimeUnit.SECONDS).orEmpty()
            assertTrue(firstResult.contains("Synthetic task result"))
            if (!speechBeforeResult) {
                // The fast result crosses the end of the response that called the tool.
                socket.send("""{"type":"response.done"}""")
                bystanderSpeech(socket, voice)
                val pcm = Base64.getEncoder().encodeToString(ByteArray(32))
                socket.send("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
            }
            verifyToolResultFollowUp(socket, voice, thread, requests, toolResults)
        } finally {
            voice.stop()
            service.shutdown()
            onMain { client.close() }
            main.cancel()
            AppServerTesting.reset()
        }
    }

    private fun verifyToolResultFollowUp(
        socket: WebSocket,
        voice: RealtimeVoice,
        thread: String,
        requests: LinkedBlockingQueue<String>,
        toolResults: LinkedBlockingQueue<String>,
    ) {
        replied(socket, "Synthetic tool result explanation")
        tool(socket, ASK_XIAOBO, callId = "follow-up")
        val followUp = toolResults.poll(10, TimeUnit.SECONDS).orEmpty()
        assertEquals("the result reply must not accept the bystander's ASR", 1, heard(thread).size)
        assertTrue("the result reply must not use the ASR as the recorded turn's user side",
            events(thread).none { (it.payload as? SessionEventPayload.RunStarted)?.kind == "RECORDED" })
        assertTrue("the ASR must never be handed to a tool", requests.isEmpty())
        assertTrue("the ambiguous call must be answered as ignored", IGNORED_CALL_RESULT in followUp)
        assertTrue("the ASR must remain out of feedback", voice.state.value.segments.none { it.text == "bystander" })
        assertTrue("the ASR must remain out of diagnostics", VoiceLog.snapshot().none { "bystander" in it })
        // One completion can cover both the original result and the ignored follow-up result.
        socket.send("""{"type":"response.done"}""")

        started(socket)
        completed(socket, "Synthetic new addressed question")
        replied(socket, "Synthetic direct answer")
        waitFor { events(thread).any { (it.payload as? SessionEventPayload.RunStarted)?.kind == "RECORDED" } }
        assertEquals("a fresh addressed request can be accepted", 2, heard(thread).size)
    }

    private fun bystanderSpeech(socket: WebSocket, voice: RealtimeVoice) {
        started(socket)
        waitFor { voice.state.value.micActive }
        completed(socket, "bystander")
        waitFor { !voice.state.value.micActive }
    }

    private fun ignoredSpeech(socket: WebSocket, voice: RealtimeVoice, thread: String) {
        started(socket)
        completed(socket, "Synthetic bystander conversation")
        drain()
        assertTrue("final ASR without a model response must stay out of storage", heard(thread).isEmpty())
        assertTrue("unconfirmed ASR must not be marked submitted", voice.state.value.segments.isEmpty())
        assertTrue("unconfirmed text must also stay out of feedback diagnostics", VoiceLog.snapshot().none { "Synthetic bystander" in it })
        socket.send("""{"type":"response.done"}""")
        drain()
        assertTrue(heard(thread).isEmpty())
    }

    private fun acceptedSpeech(socket: WebSocket, voice: RealtimeVoice, thread: String) {
        val start = System.currentTimeMillis()
        started(socket)
        drain()
        completed(socket, "Synthetic addressed question")
        replied(socket, "Synthetic answer")
        waitFor { events(thread).any { (it.payload as? SessionEventPayload.RunStarted)?.kind == "RECORDED" } }
        val facts = heard(thread)
        assertEquals(1, facts.size)
        val body = ((facts.single().payload as SessionEventPayload.Fact).body as SessionJson.Object).values
        val from = (body.getValue("startMs") as SessionJson.Number).literal.toLong()
        val to = (body.getValue("endMs") as SessionJson.Number).literal.toLong()
        assertTrue("start must describe this utterance, not device boot", from in start - 100..to)
        val recorded = events(thread).first { (it.payload as? SessionEventPayload.RunStarted)?.kind == "RECORDED" }
        assertTrue("accepted heard fact must precede its recorded turn", facts.single().seq < recorded.seq)
        assertEquals(1, voice.state.value.segments.count { it.text == "Synthetic addressed question" && it.submitted })
        replied(socket, "Duplicate response event")
        socket.send("""{"type":"response.done"}""")
        drain()
        assertEquals("one heard fact per accepted input", 1, heard(thread).size)
    }

    private fun delayedSelection(socket: WebSocket, origin: String) {
        started(socket)
        completed(socket, "Synthetic delayed question")
        drain()
        onMain { ctx.turns.newConversation() }
        waitFor { ctx.currentThread()?.let { it != origin } == true }
        val other = ctx.currentThread()!!
        val refused = onMain { localRealtimeAgent(app).run("Synthetic task after selection", 100, origin) }
        assertTrue("a delayed task cannot enter a different selected thread", refused.contains("对话已切换"))
        replied(socket, "Synthetic delayed answer")
        waitFor { heard(origin).size == 2 }
        waitFor { events(origin).count { (it.payload as? SessionEventPayload.RunStarted)?.kind == "RECORDED" } == 2 }
        assertTrue("waiting for acceptance must not move speech to the newly selected thread", heard(other).isEmpty())
        socket.send("""{"type":"response.done"}""")
        drain()
    }

    private fun replacedAndReconnected(
        socket: WebSocket,
        voice: RealtimeVoice,
        origin: String,
        toolResults: LinkedBlockingQueue<String>,
    ) {
        val other = ctx.currentThread()!!
        started(socket)
        completed(socket, "Synthetic replaced speech")
        started(socket)
        completed(socket, "Synthetic ambiguous speech")
        replied(socket, "A reply with no input correlation")
        socket.send("""{"type":"response.done"}""")
        drain()
        assertTrue("an uncorrelated reply cannot confirm a replacement input", heard(other).isEmpty())
        started(socket)
        started(socket)
        completed(socket, "Synthetic no-id replacement")
        socket.send("""{"type":"response.done"}""")
        completed(socket, "Synthetic no-id retired input")
        replied(socket, "Uncorrelated reply after done")
        socket.send("""{"type":"response.done"}""")
        drain()
        assertTrue("response completion cannot revive an overlapped final without an id", heard(other).isEmpty())
        started(socket)
        completed(socket, "Synthetic disconnected speech")
        socket.close(1001, "synthetic disconnect")
        val next = sockets.poll(10, TimeUnit.SECONDS)!!
        replied(next, "An old unpaired reply")
        drain()
        assertTrue(heard(other).isEmpty())
        overlappedIds(next, other)
        confirmedTools(next, voice, other, toolResults)
        failedHistory(next, other)
        started(next)
        completed(next, "Synthetic stopped speech")
        drain()
        voice.stop()
        replied(next, "A reply after stop")
        drain()
        assertEquals(2, heard(other).size)
        assertEquals(2, heard(origin).size)
    }

    private fun overlappedIds(socket: WebSocket, thread: String) {
        socket.send("""{"type":"conversation.item.input_audio_transcription.started","item_id":"old"}""")
        socket.send("""{"type":"conversation.item.input_audio_transcription.started","item_id":"new"}""")
        socket.send("""{"type":"response.done"}""")
        socket.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"old","text":"Synthetic retired input"}""")
        replied(socket, "Uncorrelated reply")
        socket.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"new","text":"Synthetic overlapped input"}""")
        replied(socket, "Another uncorrelated reply")
        socket.send("""{"type":"response.done"}""")
        drain()
        assertTrue("old response completion cannot revive retired or ambiguous input", heard(thread).isEmpty())
    }

    private fun failedHistory(socket: WebSocket, thread: String) {
        VoiceHistory.attach(object : PluginContext by ctx {
            override val facts = object : PluginFacts by ctx.facts {
                override suspend fun append(threadId: String?, kind: String, body: kotlinx.serialization.json.JsonObject, key: String?): Long {
                    throw IOException("synthetic history failure")
                }
            }
        })
        val before = events(thread).size
        started(socket)
        completed(socket, "Synthetic failing history")
        replied(socket, "Synthetic uncommitted answer")
        tool(socket, ASK_XIAOBO)
        socket.send("""{"type":"response.done"}""")
        drain()
        assertEquals("a failed history barrier cannot be followed by a recorded turn", before, events(thread).size)
        assertTrue("a failed history barrier cannot invoke the task", taskFacts.isEmpty())
    }

    private fun confirmedTools(socket: WebSocket, voice: RealtimeVoice, thread: String, toolResults: LinkedBlockingQueue<String>) {
        started(socket)
        completed(socket, "Synthetic unknown tool input")
        tool(socket, "unknown-tool")
        assertTrue(toolResults.poll(10, TimeUnit.SECONDS).orEmpty().contains("unknown-tool"))
        socket.send("""{"type":"response.done"}""")
        drain()
        assertTrue("an unknown tool does not accept speech", heard(thread).isEmpty())
        bystanderSpeech(socket, voice)
        replied(socket, "Synthetic unknown tool result")
        socket.send("""{"type":"response.done"}""")
        drain()
        assertTrue("an unknown tool's result reply cannot accept unrelated speech", heard(thread).isEmpty())
        started(socket)
        completed(socket, "Synthetic task input")
        tool(socket, ASK_XIAOBO)
        val atTask = taskFacts.poll(10, TimeUnit.SECONDS)!!
        assertEquals("heard must be durable before invoking the task", 1,
            atTask.count { (it.payload as? SessionEventPayload.Fact)?.kind == "heard" })
        assertTrue(toolResults.poll(10, TimeUnit.SECONDS).orEmpty().contains("Synthetic task result"))
        socket.send("""{"type":"response.done"}""")
        replied(socket, "Synthetic tool result explanation")
        socket.send("""{"type":"response.done"}""")
        drain()
        started(socket)
        completed(socket, "Synthetic explicit ending")
        tool(socket, END_CONVERSATION)
        waitFor { endingFacts.isNotEmpty() }
        assertEquals("heard must precede the ending callback", 2, endingFacts.poll()!!.size)
        socket.send("""{"type":"response.done"}""")
        drain()
    }

    private fun startServer() {
        val probe = object : AppServerPlugin {
            override val id = "voice"
            override fun apply(context: PluginContext) {
                ctx = context
                ServerLink.attach(ctx)
                VoiceHistory.attach(ctx)
            }
        }
        AppServer.install(app, AppServerConfig(name = "voice-privacy-test", plugins = listOf(probe), simulatedBackend = true))
        client = ServerClient(AppServer.connect(app), ClientInfo("privacy-test"), scope = main)
        onMain { client.connect(); ctx.turns.newConversation() }
        waitFor { ctx.currentThread() != null }
    }

    private fun voice(
        service: MockWebServer,
        agent: RealtimeAgent = RealtimeAgent { _, _, thread -> taskFacts += events(thread!!); "Synthetic task result" },
    ) = RealtimeVoice(
        app, RealtimeConfig(enabled = true), VoiceAudioSource { emptyFlow() }, NearSpeechGate(null),
        agent,
        false, {}, { endingFacts += heard(ctx.currentThread()!!) }, OkHttpClient(), "synthetic-key",
        service.url("/").toString().replace("http", "ws"),
    )

    private fun connection(toolResults: LinkedBlockingQueue<String>? = null) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if ("\"session.create\"" in text) {
                webSocket.send("""{"type":"session.created","session":{"id":"synthetic"}}""")
                sockets += webSocket
            }
            if ("\"role\":\"tool\"" in text) toolResults?.add(text)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    })

    private fun started(socket: WebSocket) { socket.send("""{"type":"conversation.item.input_audio_transcription.started"}""") }
    private fun completed(socket: WebSocket, text: String) { socket.send("""{"type":"conversation.item.input_audio_transcription.completed","text":"$text"}""") }
    private fun replied(socket: WebSocket, text: String) { socket.send("""{"type":"response.output_text.done","text":"$text"}""") }
    private fun tool(socket: WebSocket, name: String, callId: String = name) {
        socket.send("""{"type":"response.function_call_arguments.done","items":[{"call_id":"$callId","name":"$name","arguments":"{}"}]}""")
    }
    private fun heard(thread: String) = events(thread).filter { (it.payload as? SessionEventPayload.Fact)?.kind == "heard" }
    private fun events(thread: String): List<SessionEvent> = runBlocking(Dispatchers.IO) {
        val store = AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).buildStore()
        try { store.diagnostics.querySessionEvents(SessionEventQuery(thread)) } finally { store.closeAndJoin() }
    }

    private fun drain() { repeat(20) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); Thread.sleep(10) } }
    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < until) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5)); Thread.sleep(5) }
        assertTrue("condition timed out", condition())
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val result = main.async { block() }
        waitFor { result.isCompleted }
        return result.getCompleted()
    }
}
