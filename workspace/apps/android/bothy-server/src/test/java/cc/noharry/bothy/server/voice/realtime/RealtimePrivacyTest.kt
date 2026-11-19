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
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.bothy.server.server.ServerLink
import cc.noharry.bothy.server.voice.VoiceController
import cc.noharry.bothy.server.voice.VoiceCredentials
import cc.noharry.bothy.server.voice.VoiceLog
import cc.noharry.bothy.voice.NearSpeechGate
import cc.noharry.bothy.voice.VoiceAudioSource
import java.io.File
import java.time.Duration
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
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

/**
 * Verifies M3 + D5 + S-B1 + S-B5 + S-B6 directly against real SQLite log.db:
 * - No voice-namespace facts ever enter log.db.
 * - Bystander ASR and Doubao-only small talk never enter log.db under any timing sequence.
 * - Doubao context enters log.db ONLY when carried into an ask_xiaobo turn.
 * - Overlapping user speech during a tool reply is NOT falsely rejected as IGNORED_CALL_RESULT (S-B1).
 * - Dropped requests due to thread switch produce user-perceptible feedback (S-B6).
 * - Non-agent / ASR speech never appears in VoiceLog (S-B5).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RealtimePrivacyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val openedSockets = mutableListOf<WebSocket>()
    private val httpClient = OkHttpClient()
    private lateinit var ctx: PluginContext
    private lateinit var client: ServerClient

    @Test fun noBystanderOrDoubaoOnlySpeechEntersLogDbAcrossAllTimingSequences() {
        startServer()
        val origin = ctx.currentThread()!!
        val service = MockWebServer()
        val toolResults = LinkedBlockingQueue<String>()
        val requests = LinkedBlockingQueue<String>()
        val firstGate = CompletableDeferred<String>()
        service.enqueue(connection(toolResults))
        service.enqueue(connection(toolResults))
        val voice = voice(service, RealtimeAgent { request, _, _ ->
            requests += request
            if ("FIRST_TASK" in request) firstGate.await() else "OK"
        })
        try {
            voice.start()
            val socket = sockets.poll(10, TimeUnit.SECONDS)!!

            // 1. Bystander ASR with no reply and no ask_xiaobo.
            started(socket, "b1")
            completed(socket, "BYSTANDER_UNANSWERED_001", "b1")
            socket.send("""{"type":"response.done"}""")
            drain()

            // 2. Doubao-only small talk (no ask_xiaobo) updates overlay UI ONLY, never log.db (D5).
            started(socket, "d1")
            completed(socket, "DOUBAO_SMALLTALK_USER_002", "d1")
            replied(socket, "DOUBAO_SMALLTALK_REPLY_002")
            socket.send("""{"type":"response.done"}""")
            drain()
            assertEquals("DOUBAO_SMALLTALK_USER_002", RealtimeShown.exchange.value?.heard)
            assertEquals("DOUBAO_SMALLTALK_REPLY_002", RealtimeShown.exchange.value?.reply)

            // 3. Back-to-back tool results + audio overlap during playback + bystander ASR during wait (M3).
            started(socket, "t1")
            completed(socket, "FIRST_TASK_USER", "t1")
            tool(socket, ASK_XIAOBO, callId = "call-1", request = "FIRST_TASK")
            val firstReq = requests.poll(10, TimeUnit.SECONDS).orEmpty()
            assertTrue("prior Doubao context is passed only on ask_xiaobo", "DOUBAO_SMALLTALK_USER_002" in firstReq)
            started(socket, "b2")
            completed(socket, "BYSTANDER_OVERLAP_003", "b2")
            firstGate.complete("RESULT_1")
            assertTrue(toolResults.poll(10, TimeUnit.SECONDS).orEmpty().contains("RESULT_1"))
            val pcm = Base64.getEncoder().encodeToString(ByteArray(32))
            socket.send("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
            replied(socket, "DOUBAO_EXPLAINING_RESULT_1")
            socket.send("""{"type":"response.done"}""")
            drain()

            // 4. Two ask_xiaobo tool calls in one response (S-B1: neither falsely rejected).
            started(socket, "t2")
            completed(socket, "TWO_TOOLS_USER", "t2")
            socket.send(
                """{"type":"response.function_call_arguments.done","items":[""" +
                    """{"call_id":"call-2a","name":"$ASK_XIAOBO","arguments":"{\"request\":\"TASK_A\"}"},""" +
                    """{"call_id":"call-2b","name":"$ASK_XIAOBO","arguments":"{\"request\":\"TASK_B\"}"}""" +
                    """]}""",
            )
            val twoRequests = setOf(requests.poll(10, TimeUnit.SECONDS), requests.poll(10, TimeUnit.SECONDS))
            assertEquals(setOf("TASK_A（用户原话：「TWO_TOOLS_USER」）", "TASK_B"), twoRequests)
            val resA = toolResults.poll(10, TimeUnit.SECONDS).orEmpty()
            val resB = toolResults.poll(10, TimeUnit.SECONDS).orEmpty()
            assertFalse("neither call should be falsely rejected", IGNORED_CALL_RESULT in resA || IGNORED_CALL_RESULT in resB)
            socket.send("""{"type":"response.done"}""")
            drain()

            // 5. Barge-in / overlapped ids / late out-of-order response.done / mid-turn reconnect / stop.
            started(socket, "old-id")
            started(socket, "new-id")
            socket.send("""{"type":"response.done"}""")
            completed(socket, "BYSTANDER_RETIRED_004", "old-id")
            completed(socket, "BYSTANDER_DISCONNECTED_005", "new-id")
            socket.close(1001, "synthetic disconnect")
            val reconnected = sockets.poll(10, TimeUnit.SECONDS)!!
            replied(reconnected, "DOUBAO_ORPHAN_REPLY_005")
            started(reconnected, "stop-id")
            completed(reconnected, "BYSTANDER_AFTER_STOP_006", "stop-id")
            drain()
            voice.stop()
            replied(reconnected, "DOUBAO_AFTER_STOP_006")
            drain()

            // Direct SQLite check: ZERO voice/* facts and ZERO bystander/Doubao-only text anywhere in log.db!
            val dbDump = allDbPayloadText(origin)
            val allFacts = allEvents(origin).mapNotNull { it.payload as? SessionEventPayload.Fact }
            assertTrue("D5: zero voice/* facts allowed in log.db", allFacts.none { it.ns == "voice" })
            listOf(
                "BYSTANDER_UNANSWERED_001",
                "DOUBAO_SMALLTALK_USER_002",
                "DOUBAO_SMALLTALK_REPLY_002",
                "BYSTANDER_OVERLAP_003",
                "DOUBAO_EXPLAINING_RESULT_1",
                "BYSTANDER_RETIRED_004",
                "BYSTANDER_DISCONNECTED_005",
                "BYSTANDER_AFTER_STOP_006",
            ).forEach { forbidden ->
                assertFalse("forbidden text leaked into log.db: $forbidden", forbidden in dbDump)
                assertTrue("S-B5: forbidden ASR leaked into VoiceLog: $forbidden", VoiceLog.snapshot().none { forbidden in it })
            }
        } finally {
            tearDownRealtime(voice, service)
        }
    }

    @Test fun doubaoContextEntersLogDbOnlyWhenCarriedIntoAskXiaoboAndOverlappingUserRequestSucceeds() {
        startServer()
        val origin = ctx.currentThread()!!
        val service = MockWebServer()
        val toolResults = LinkedBlockingQueue<String>()
        service.enqueue(connection(toolResults))
        val voice = voice(service, localRealtimeAgent(app))
        try {
            voice.start()
            val socket = sockets.poll(10, TimeUnit.SECONDS)!!

            // Doubao-only exchange first: NOT in log.db yet.
            started(socket, "ctx-1")
            completed(socket, "明天深圳下雨吗", "ctx-1")
            replied(socket, "明天深圳大概率阵雨")
            socket.send("""{"type":"response.done"}""")
            drain()
            assertFalse("Doubao-only exchange must not be in log.db before ask_xiaobo", "明天深圳下雨吗" in allDbPayloadText(origin))
            assertFalse("Doubao-only reply must not be in log.db before ask_xiaobo", "明天深圳大概率阵雨" in allDbPayloadText(origin))

            // Now user asks Xiaobo: Doubao context IS attached and persisted in the turn's input!
            started(socket, "act-1")
            completed(socket, "那帮我记一下带伞", "act-1")
            tool(socket, ASK_XIAOBO, callId = "c-act-1", request = "设置带伞提醒")
            val firstResult = pollIdling(toolResults)
            assertTrue("Xiaobo completed first request: $firstResult", "xiaobo-ok" in firstResult)

            // S-B1: user immediately makes a second request BEFORE response.done arrives -> MUST NOT be rejected!
            started(socket, "act-2")
            completed(socket, "顺便查一下电量", "act-2")
            tool(socket, ASK_XIAOBO, callId = "c-act-2", request = "查询电量")
            val secondResult = pollIdling(toolResults)
            assertFalse("S-B1: overlapping user ask_xiaobo must not be falsely rejected", IGNORED_CALL_RESULT in secondResult)
            assertTrue("Xiaobo completed second request: $secondResult", "xiaobo-ok" in secondResult)
            socket.send("""{"type":"response.done"}""")
            drain()

            val dbText = allDbPayloadText(origin)
            assertTrue("D5: Doubao context passed with ask_xiaobo is recorded in log.db", "明天深圳下雨吗" in dbText && "明天深圳大概率阵雨" in dbText)
            assertTrue("ask_xiaobo request is recorded in log.db", "设置带伞提醒" in dbText && "查询电量" in dbText)
            assertTrue("D5: zero voice/* facts in log.db", allEvents(origin).mapNotNull { it.payload as? SessionEventPayload.Fact }.none { it.ns == "voice" })

            // S-B6: thread switch during ask_xiaobo refuses cleanly AND surfaces visible user notice.
            onMain { ctx.turns.newConversation() }
            waitFor { ctx.currentThread()?.let { it != origin } == true }
            val refused = onMain { localRealtimeAgent(app).run("切换后的延迟请求", 100, origin) }
            assertTrue("thread switch must refuse launching on stale thread", "对话已切换" in refused)
            assertTrue("S-B6: user-visible notice must explain the dropped request",
                VoiceController.notice.value?.args?.any { "对话已切换" in it } == true)
        } finally {
            tearDownRealtime(voice, service)
        }
    }

    private fun tearDownRealtime(voice: RealtimeVoice, service: MockWebServer) {
        voice.stop()
        openedSockets.forEach { runCatching { it.cancel() } }
        openedSockets.clear()
        httpClient.dispatcher.cancelAll()
        httpClient.connectionPool.evictAll()
        runCatching { service.shutdown() }
        onMain { client.close() }
        main.cancel()
        AppServerTesting.reset()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun startServer() {
        val probe = object : AppServerPlugin {
            override val id = "voice"
            override fun apply(context: PluginContext) {
                ctx = context
                ServerLink.attach(ctx)
                VoiceCredentials.attach(ctx)
            }
        }
        AppServer.install(
            app,
            AppServerConfig(
                name = "voice-privacy-test",
                plugins = listOf(probe),
                simulatedBackend = true,
                simulatedModel = {
                    object : ModelClient {
                        override fun complete(request: ModelRequest) = flowOf(
                            ModelEvent.ToolCall("done", "finish", """{"response":"xiaobo-ok","outcome":"success"}"""),
                            ModelEvent.Completed,
                        )
                    }
                },
            ),
        )
        client = ServerClient(AppServer.connect(app), ClientInfo("privacy-test"), scope = main)
        onMain { client.connect(); ctx.turns.newConversation() }
        waitFor { ctx.currentThread() != null }
    }

    private fun voice(service: MockWebServer, agent: RealtimeAgent) = RealtimeVoice(
        app, RealtimeConfig(enabled = true), VoiceAudioSource { emptyFlow() }, NearSpeechGate(null),
        agent, false, {}, {}, httpClient, "synthetic-key",
        service.url("/").toString().replace("http", "ws"),
    )

    private fun connection(toolResults: LinkedBlockingQueue<String>? = null) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            if ("\"session.create\"" in text) {
                webSocket.send("""{"type":"session.created","session":{"id":"s"}}""")
                openedSockets += webSocket
                sockets += webSocket
            }
            if ("\"role\":\"tool\"" in text) toolResults?.add(text)
        }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    })

    private fun started(socket: WebSocket, itemId: String? = null) {
        val idField = itemId?.let { ""","item_id":"$it"""" }.orEmpty()
        socket.send("""{"type":"conversation.item.input_audio_transcription.started"$idField}""")
    }

    private fun completed(socket: WebSocket, text: String, itemId: String? = null) {
        val idField = itemId?.let { ""","item_id":"$it"""" }.orEmpty()
        socket.send("""{"type":"conversation.item.input_audio_transcription.completed"$idField,"text":"$text"}""")
    }

    private fun replied(socket: WebSocket, text: String) {
        socket.send("""{"type":"response.output_text.done","text":"$text"}""")
    }

    private fun pollIdling(queue: LinkedBlockingQueue<String>): String {
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            queue.poll()?.let { return it }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        return ""
    }

    private fun tool(socket: WebSocket, name: String, callId: String = "call", request: String = "synthetic") {
        socket.send("""{"type":"response.function_call_arguments.done","items":[{"call_id":"$callId","name":"$name","arguments":"{\"request\":\"$request\"}"}]}""")
    }

    private fun allEvents(thread: String): List<SessionEvent> = runBlocking(Dispatchers.IO) {
        val rt = AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).buildStore()
        try {
            val threads = rt.listThreads().map { it.id }.toSet() + thread
            rt.hostLog.events() + threads.flatMap { id ->
                runCatching { rt.diagnostics.querySessionEvents(SessionEventQuery(id)) }.getOrDefault(emptyList())
            }
        } finally {
            rt.closeAndJoin()
        }
    }

    private fun allDbPayloadText(thread: String): String = allEvents(thread).joinToString("\n") { it.payload.toString() }

    private fun drain() {
        repeat(6) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(25)
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        assertTrue(condition())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onMain(block: suspend () -> T): T {
        val deferred = main.async { block() }
        val until = System.currentTimeMillis() + 15_000
        while (!deferred.isCompleted && System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(10)
        }
        return deferred.getCompleted()
    }
}
