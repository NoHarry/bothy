@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice.realtime

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.StoredEvent
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.bothy.protocol.BothyState
import cc.noharry.bothy.protocol.BothyStateRequests
import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.voice
import cc.noharry.bothy.server.server.BothyServer
import cc.noharry.bothy.server.server.ServerLink
import cc.noharry.bothy.server.voice.VoiceController
import cc.noharry.bothy.server.voice.VoiceLog
import cc.noharry.bothy.voice.NearSpeechGate
import cc.noharry.bothy.voice.VoiceAudioSource
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies B2 + B3 + B4/D9 + D5 + Section 5.2 directly through the REAL [localRealtimeAgent] path and REAL `.flog`
 * [cc.noharry.agent.store.file.engine.FlogSessionStore]:
 * - Explicit `ask_xiaobo` arguments ARE persisted in `.flog` and sent to the model verbatim.
 * - Bystander ASR, Doubao-only small talk, and recent 15s ASR NEVER enter `.flog`, NEVER enter any [ModelRequest],
 *   NEVER accumulate in `VoiceSessionState.segments`, and NEVER enter [VoiceLog].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class RealtimePrivacyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sockets = LinkedBlockingQueue<WebSocket>()
    private val openedSockets = mutableListOf<WebSocket>()
    private val seenModelRequests = CopyOnWriteArrayList<String>()
    private val httpClient = OkHttpClient()
    private val clientState = MutableStateFlow(BothyState())
    private lateinit var host: AndroidAppServerHost
    private lateinit var client: AppClient
    private var collectorJob: Job? = null

    @Test fun realAgentPathExcludesBystanderDoubaoSmallTalkAndRecentAsrFromFlogAndModel() {
        val firstTaskGate = CompletableDeferred<Unit>()
        val taskAGate = CompletableDeferred<Unit>()
        startServer(onModelRequest = { reqText ->
            if ("FIRST_TASK" in reqText) firstTaskGate.await()
            if ("TASK_A" in reqText && "TASK_B" !in reqText) taskAGate.await()
        })
        val origin = ServerLink.currentThread()!!
        val service = MockWebServer()
        val toolResults = LinkedBlockingQueue<String>()
        service.enqueue(connection(toolResults))
        service.enqueue(connection(toolResults))
        val voice = voice(service, localRealtimeAgent(app))
        try {
            voice.start()
            val socket = sockets.poll(10, TimeUnit.SECONDS)!!

            started(socket, "b1")
            completed(socket, "BYSTANDER_UNANSWERED_001", "b1")
            socket.send("""{"type":"response.done"}""")
            drain()
            assertTrue("B2: bystander speech must never populate segments", voice.state.value.segments.isEmpty())

            started(socket, "d1")
            completed(socket, "DOUBAO_SMALLTALK_USER_002", "d1")
            replied(socket, "DOUBAO_SMALLTALK_REPLY_002")
            socket.send("""{"type":"response.done"}""")
            drain()
            assertNull("D13/R8: RealtimeShown.exchange must be cleared after Doubao-only sentence end", RealtimeShown.exchange.value)
            assertNull("D13/R8: protocol voice.realtime must not broadcast retained Doubao-only speech", clientState.value.voice.realtime)
            assertEquals("D13/R8: liveText must be cleared after sentence end", "", voice.state.value.liveText)
            assertFalse("Doubao-only user speech must not enter .flog", "DOUBAO_SMALLTALK_USER_002" in allStorePayloadText(origin))
            assertFalse("Doubao-only reply must not enter .flog", "DOUBAO_SMALLTALK_REPLY_002" in allStorePayloadText(origin))

            started(socket, "t1")
            completed(socket, "RECENT_15S_ASR_003", "t1")
            tool(socket, ASK_XIAOBO, callId = "call-1", request = "FIRST_TASK")
            waitFor { seenModelRequests.any { "FIRST_TASK" in it } }
            started(socket, "b2")
            completed(socket, "BYSTANDER_OVERLAP_004", "b2")
            firstTaskGate.complete(Unit)
            val res1 = pollIdling(toolResults)
            assertTrue("real Xiaobo turn must complete: $res1", "xiaobo-ok" in res1)
            val pcm = Base64.getEncoder().encodeToString(ByteArray(32))
            socket.send("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
            replied(socket, "DOUBAO_EXPLAINING_RESULT_1")
            socket.send("""{"type":"response.done"}""")
            drain()

            started(socket, "t2")
            completed(socket, "TWO_TOOLS_RECENT_ASR_005", "t2")
            socket.send(
                """{"type":"response.function_call_arguments.done","items":[""" +
                    """{"call_id":"call-2a","name":"$ASK_XIAOBO","arguments":"{\"request\":\"TASK_A\"}"},""" +
                    """{"call_id":"call-2b","name":"$ASK_XIAOBO","arguments":"{\"request\":\"TASK_B\"}"}""" +
                    """]}""",
            )
            waitFor { seenModelRequests.any { "TASK_A" in it } }
            drain()
            taskAGate.complete(Unit)
            val resA = pollIdling(toolResults)
            val resB = pollIdling(toolResults)
            assertFalse("neither ask_xiaobo call should be rejected as echo", IGNORED_CALL_RESULT in resA || IGNORED_CALL_RESULT in resB)
            assertTrue("at least one real reply returned: $resA / $resB", "xiaobo-ok" in resA || "xiaobo-ok" in resB)
            waitFor { seenModelRequests.any { "TASK_A" in it } && seenModelRequests.any { "TASK_B" in it } && !ServerLink.turns.running }
            socket.send("""{"type":"response.done"}""")
            drain()

            started(socket, "old-id")
            started(socket, "new-id")
            socket.send("""{"type":"response.done"}""")
            completed(socket, "BYSTANDER_RETIRED_006", "old-id")
            completed(socket, "BYSTANDER_DISCONNECTED_007", "new-id")
            socket.close(1001, "synthetic disconnect")
            val reconnected = sockets.poll(10, TimeUnit.SECONDS)!!
            replied(reconnected, "DOUBAO_ORPHAN_REPLY_007")
            started(reconnected, "stop-id")
            completed(reconnected, "BYSTANDER_AFTER_STOP_008", "stop-id")
            drain()
            voice.stop()
            replied(reconnected, "DOUBAO_AFTER_STOP_008")
            drain()

            val dbDump = allStorePayloadText(origin)
            val allModelText = seenModelRequests.joinToString("\n")
            listOf("FIRST_TASK", "TASK_A", "TASK_B").forEach { expected ->
                assertTrue("explicit ask_xiaobo request must be persisted in .flog: $expected", expected in dbDump)
                assertTrue("explicit ask_xiaobo request must reach ModelRequest: $expected", expected in allModelText)
            }
            val userHeaders = ServerLink.turns.state.value.items.filterIsInstance<ConversationItem.TurnHeader>().map { it.fullText }
            assertTrue("UI shows exact FIRST_TASK: $userHeaders", userHeaders.any { it == "FIRST_TASK" })

            assertTrue("B2: voice.state.segments must remain empty", voice.state.value.segments.isEmpty())
            listOf(
                "BYSTANDER_UNANSWERED_001",
                "DOUBAO_SMALLTALK_USER_002",
                "DOUBAO_SMALLTALK_REPLY_002",
                "RECENT_15S_ASR_003",
                "BYSTANDER_OVERLAP_004",
                "DOUBAO_EXPLAINING_RESULT_1",
                "TWO_TOOLS_RECENT_ASR_005",
                "BYSTANDER_RETIRED_006",
                "BYSTANDER_DISCONNECTED_007",
                "DOUBAO_ORPHAN_REPLY_007",
                "BYSTANDER_AFTER_STOP_008",
                "DOUBAO_AFTER_STOP_008",
                "用户原话",
                "此前语音对话上下文",
            ).forEach { forbidden ->
                assertFalse("B3/B4/D9: forbidden text leaked into .flog: $forbidden", forbidden in dbDump)
                assertFalse("B4/D9: forbidden text leaked into ModelRequest: $forbidden", forbidden in allModelText)
                assertTrue("S-B5: forbidden ASR leaked into VoiceLog: $forbidden", VoiceLog.snapshot().none { forbidden in it })
            }
        } finally {
            tearDownRealtime(voice, service)
        }
    }

    @Test fun explicitAskXiaoboIsRecordedVerbatimAndDropConditionsSurfaceVisibleNotices() {
        startServer()
        val origin = ServerLink.currentThread()!!
        val service = MockWebServer()
        val toolResults = LinkedBlockingQueue<String>()
        service.enqueue(connection(toolResults))
        val voice = voice(service, localRealtimeAgent(app))
        try {
            voice.start()
            val socket = sockets.poll(10, TimeUnit.SECONDS)!!

            started(socket, "ctx-1")
            completed(socket, "明天深圳下雨吗", "ctx-1")
            replied(socket, "明天深圳大概率阵雨")
            socket.send("""{"type":"response.done"}""")
            drain()

            started(socket, "act-1")
            completed(socket, "那帮我记一下带伞", "act-1")
            tool(socket, ASK_XIAOBO, callId = "c-act-1", request = "设置带伞提醒")
            val firstResult = pollIdling(toolResults)
            assertTrue("Xiaobo completed first request: $firstResult", "xiaobo-ok" in firstResult)

            started(socket, "act-2")
            completed(socket, "顺便查一下电量", "act-2")
            tool(socket, ASK_XIAOBO, callId = "c-act-2", request = "查询电量")
            val secondResult = pollIdling(toolResults)
            assertFalse("overlapping user ask_xiaobo must not be falsely rejected", IGNORED_CALL_RESULT in secondResult)
            assertTrue("Xiaobo completed second request: $secondResult", "xiaobo-ok" in secondResult)
            socket.send("""{"type":"response.done"}""")
            drain()

            val dbText = allStorePayloadText(origin)
            val modelText = seenModelRequests.joinToString("\n")
            assertTrue("explicit ask_xiaobo requests recorded in .flog", "设置带伞提醒" in dbText && "查询电量" in dbText)
            assertTrue("explicit ask_xiaobo requests reached ModelRequest", "设置带伞提醒" in modelText && "查询电量" in modelText)
            listOf("明天深圳下雨吗", "明天深圳大概率阵雨", "那帮我记一下带伞", "顺便查一下电量").forEach { excluded ->
                assertFalse("D9: unforwarded speech must not enter .flog: $excluded", excluded in dbText)
                assertFalse("D9: unforwarded speech must not enter ModelRequest: $excluded", excluded in modelText)
            }
            assertTrue("B2: segments stay empty", voice.state.value.segments.isEmpty())

            onMain { ServerLink.turns.newConversation() }
            waitFor { ServerLink.currentThread()?.let { it != origin } == true }
            val refused = onMain { localRealtimeAgent(app).run("切换后的延迟请求", 100, origin) }
            assertTrue("thread switch must refuse launching on stale thread", "对话已切换" in refused)
            assertTrue(
                "user-visible notice must explain the dropped request",
                VoiceController.notice.value?.args?.any { "对话已切换" in it } == true,
            )

            VoiceController.clearNotice()
            var lateSpoken = 0
            voice.tellLate("规划结果已播报") { lateSpoken++ }
            waitFor { lateSpoken == 1 }
            started(socket, "echo-1")
            completed(socket, "规划结果已播报", "echo-1")
            tool(socket, ASK_XIAOBO, callId = "c-echo", request = "误触发请求")
            val echoRes = pollIdling(toolResults)
            assertTrue("echo call returns IGNORED_CALL_RESULT", IGNORED_CALL_RESULT in echoRes)
            waitFor { VoiceController.notice.value?.args?.any { "播报" in it && "忽略" in it } == true }
            assertTrue("voice state message also notes echo ignore", voice.state.value.message.orEmpty().contains("忽略"))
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
        collectorJob?.cancel()
        client.close()
        main.cancel()
        VoiceController.clearNotice()
        BothyServer.resetForTests()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun startServer(onModelRequest: (suspend (String) -> Unit)? = null) {
        seenModelRequests.clear()
        host = BothyServer.installForTests(
            app = app,
            modelClientFactory = WireModelClientFactory {
                object : ModelClient {
                    override fun complete(request: ModelRequest) = flow {
                        val summary = request.messages.joinToString("\n") { it.toString() }
                        seenModelRequests += summary
                        onModelRequest?.invoke(summary)
                        emit(ModelEvent.TextDelta("xiaobo-ok"))
                        emit(ModelEvent.Completed)
                    }
                }
            },
        )
        client = AppClient(BothyServer.connect(app), scope = main)
        onMain {
            val init = client.initialize(InitializeParams("privacy-test", "1.0.0"))
            val domain = client.request(BothyStateRequests.READ, cc.noharry.agent.appserver.protocol.Empty)
            val created = client.createSession(SessionCreateParams())
            client.subscribe(created.sessionId, focus = true)
            val read = client.readSession(SessionReadParams(created.sessionId))
            clientState.value = BothyState.fromInitialize(init = init, focusedRead = read, domain = domain)
            collectorJob = main.launch {
                client.notifications.collect { note -> clientState.value = clientState.value.after(note) }
            }
            ServerLink.turns.newConversation()
        }
        waitFor { ServerLink.currentThread() != null }
    }

    private fun voice(service: MockWebServer, agent: RealtimeAgent) = RealtimeVoice(
        app, RealtimeConfig(enabled = true, lateSpeech = true), VoiceAudioSource { emptyFlow() }, NearSpeechGate(null),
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

    private fun allEvents(thread: String): List<StoredEvent> = runBlocking(Dispatchers.IO) {
        val treeId = host.flogStore.getSummary(SessionId(thread))?.treeId ?: TreeId(thread)
        runCatching { host.flogStore.loadEvents(treeId, StreamId(thread)) }.getOrDefault(emptyList())
    }

    private fun allStorePayloadText(thread: String): String = allEvents(thread).joinToString("\n") { it.payloadJson }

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
