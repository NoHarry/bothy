@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.bothy.client.protocol.BothyClient
import cc.noharry.bothy.client.protocol.BothyRpcException
import cc.noharry.bothy.client.protocol.BothyRpcPeer
import cc.noharry.bothy.client.protocol.ClientInitPolicy
import cc.noharry.bothy.client.protocol.JsonRpcErrorOrigin
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.UrlOrigin
import cc.noharry.bothy.client.protocol.jsonRpcIdKey
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.transport.CallbackTransportSession
import cc.noharry.bothy.client.transport.InProcessJsonRpcTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class ProtocolRpcTest {
    @Test
    fun jsonRpcCodecOmitsJsonRpcFieldAndDistinguishesIntVsStringIds() {
        val intFrame = JsonRpcCodec.encode(
            JsonRpcRequest(id = JsonPrimitive(42), method = "session/list", params = JsonObject(emptyMap())),
        )
        val decodedInt = ProtocolJson.parseToJsonElement(intFrame).jsonObject
        assertFalse("jsonrpc" in decodedInt)
        assertEquals("42", decodedInt["id"]?.jsonPrimitive?.content)
        assertFalse(decodedInt["id"]?.jsonPrimitive?.isString ?: true)

        val strMsg = JsonRpcCodec.decode(
            """{"id":"42","method":"approval/request","params":{"approvalId":"ap1","sessionId":"s1"}}""",
        )
        assertTrue(strMsg is JsonRpcRequest)
        assertTrue(strMsg.id.isString)
        assertNotEquals(jsonRpcIdKey(JsonPrimitive(42)), jsonRpcIdKey(strMsg.id))

        val replyFrame = JsonRpcCodec.encode(
            JsonRpcResponse(
                id = strMsg.id,
                result = buildJsonObject { put("decision", "APPROVE_ONCE") },
            ),
        )
        val decodedReply = ProtocolJson.parseToJsonElement(replyFrame).jsonObject
        assertEquals("42", decodedReply["id"]?.jsonPrimitive?.content)
        assertTrue(decodedReply["id"]?.jsonPrimitive?.isString == true)
        assertFalse("jsonrpc" in decodedReply)
    }

    @Test
    fun handshakeNegotiatesV3BuffersEarlyNotificationsAndHandlesReverseApproval() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = buildHandshakeTransport(dispatcher)
        val receivedLive = mutableListOf<String>()
        val client = BothyClient(
            transport = transport,
            externalOnNotification = { receivedLive += it.method },
            dispatcher = dispatcher,
        )
        client.onApprovalRequest = { req ->
            assertEquals("ap-1", req.approvalId)
            ApprovalDecision.DENY
        }

        val handshake = client.startHandshake()
        assertEquals(3, handshake.initializeResult.protocolVersion)
        assertEquals(1, handshake.earlyNotifications.size)
        assertTrue(receivedLive.isEmpty())

        val state = applyInitialReadAndEarly(handshake)
        assertEquals("Hello world", (state.items.single() as MessageItem).content)

        client.finishHandshake(inFront = true)
        assertEquals(listOf("initialize", "initialized", "app/inFront"), transport.sentMethods)
        assertEquals("high", client.setConfigOption("reasoningEffort", "high").reasoningEffort)
        assertEquals("turn-1", client.startTurn("s1", "Hello", reasoningEffort = "high").turnId)
        verifyReverseApprovalDeny(transport)
        client.close()
    }

    private fun applyInitialReadAndEarly(handshake: cc.noharry.bothy.client.protocol.ConnectHandshake): BothyState {
        val initialRead = ProtocolJson.decodeFromJsonElement(
            SessionReadResult.serializer(),
            sampleSessionRead(
                summary = sampleSessionSummary(sessionId = "s1"),
                items = listOf(sampleSessionItem(itemId = "item-1", kind = "AGENT_MESSAGE", text = "Hello")),
            ),
        )
        var state = BothyState.fromInitialize(handshake.initializeResult, focusedRead = initialRead)
        handshake.earlyNotifications.forEach { state = state.applyNotification(it) }
        return state
    }

    private suspend fun verifyReverseApprovalDeny(transport: FixtureTransport) {
        val reply = transport.sendReverseRequest(
            id = JsonPrimitive("srv-1"),
            method = "approval/request",
            params = buildJsonObject {
                put("approvalId", "ap-1")
                put("sessionId", "s1")
                put("turnId", "turn-1")
                put("callId", "call-1")
                put("tool", "createOrder")
                put("argumentsJson", """{"sku":"a"}""")
                put("domain", "commerce")
                put("reason", "Purchase confirmation required")
            },
        ).await()
        assertEquals("srv-1", reply["id"]?.jsonPrimitive?.content)
        assertEquals("DENY", reply["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
    }

    @Test
    fun peerTimesOutAndCleansPendingEntry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FixtureTransport(onRequest = null, dispatcher = dispatcher)
        val peer = BothyRpcPeer(transport = transport, defaultTimeoutMs = 50L, dispatcher = dispatcher)
        val error = assertFailsWith<BothyRpcException> {
            peer.requestRaw("session/list", timeoutMs = 50L)
        }
        assertEquals(JsonRpcErrorOrigin.TIMEOUT, error.origin)
        assertTrue(error.isUncertainDelivery)
        assertEquals(0, peer.pendingRequestCount)
        peer.close()
    }

    @Test
    fun inProcessTransportRoundTripsOverMessageChannelWithZeroStringSerialization() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (rawClientEnd, serverEnd) = InProcessChannels.pair()
        val strictClientEnd = ZeroStringMessageChannel(rawClientEnd)
        val receivedNotes = mutableListOf<String>()
        val serverJob = launch(dispatcher) {
            val req = serverEnd.receiveMessage() as JsonRpcRequest
            assertEquals("config/get", req.method)
            serverEnd.send(JsonRpcNotification(method = "item/delta", params = buildJsonObject { put("text", "hi") }))
            serverEnd.send(JsonRpcResponse(id = req.id, result = sampleConfigSnapshot(model = "gpt-5")))
        }
        val transport = InProcessJsonRpcTransport.fromMessageChannel(strictClientEnd, dispatcher = dispatcher)
        transport.connect()
        val client = BothyClient(
            transport = transport,
            externalOnNotification = { receivedNotes += it.method },
            dispatcher = dispatcher,
        )
        val cfg = client.getConfig()
        assertEquals("gpt-5", cfg.model)
        client.resumeNotificationsAfterSnapshot { buffered -> receivedNotes += buffered.map { it.method } }
        assertEquals(listOf("item/delta"), receivedNotes)
        client.close()
        serverJob.join()
        serverEnd.close()
    }

    @Test
    fun callbackTransportDeliversRapidBurstInStrictFifoOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var emitFrame: ((String) -> Unit)? = null
        val transport = InProcessJsonRpcTransport.fromCallbacks(dispatcher = dispatcher) { onFrame, _ ->
            emitFrame = onFrame
            object : CallbackTransportSession {
                override fun sendFrame(frame: String): String? = null
                override fun close() {}
            }
        }
        transport.connect()
        val delivered = mutableListOf<String>()
        val peer = BothyRpcPeer(
            transport = transport,
            onNotification = { n ->
                delivered += (n.params as JsonObject)["text"]?.jsonPrimitive?.content.orEmpty()
            },
            dispatcher = dispatcher,
        )
        val expected = (0 until 50).map { "tok-$it" }
        expected.forEach { tok ->
            emitFrame?.invoke("""{"method":"item/delta","params":{"text":"$tok"}}""")
        }
        advanceUntilIdle()
        assertEquals(expected, delivered)
        peer.close()
    }

    @Test
    fun desktopInitPolicyNegotiatesShellAndSandboxOff() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                if (method == "initialize") {
                    val ceiling = params["ceiling"]?.jsonObject
                    val allowShell = ceiling?.get("allowShell")?.jsonPrimitive?.booleanOrNull == true
                    val minSandbox = ceiling?.get("minSandboxMode")?.jsonPrimitive?.content
                    if (!allowShell || minSandbox != "OFF") {
                        return@FixtureTransport FixtureRpcError(-32602, "Desktop ceiling required")
                    }
                    sampleInitializeResult(
                        serverName = "bothy-desktop-server",
                        sandboxMode = "OFF",
                        workspaceRoot = "/repo",
                        shellEnabled = true,
                        fileEditEnabled = true,
                        profileId = "desktop-local",
                    )
                } else {
                    JsonObject(emptyMap())
                }
            },
        )
        val client = BothyClient(transport = transport, initPolicy = ClientInitPolicy.DESKTOP, dispatcher = dispatcher)
        val handshake = client.startHandshake()
        val state = BothyState.fromInitialize(handshake.initializeResult)
        assertTrue(state.serverCapabilities.shellEnabled)
        assertTrue(state.serverCapabilities.fileEditEnabled)
        assertEquals(SandboxMode.OFF, state.serverCapabilities.sandboxMode)
        assertEquals("/repo", state.serverCapabilities.workspaceRoot)
        assertEquals("desktop-local", state.serverCapabilities.profileId)
        client.close()
    }

    @Test
    fun urlOriginNormalizesDefaultPortsAndIpv6() {
        assertEquals("https://api.openai.com:443", UrlOrigin.normalize("HTTPS://API.OPENAI.COM/v1"))
        assertTrue(UrlOrigin.sameOrigin("https://api.openai.com/v1", "HTTPS://API.OPENAI.COM:443/v2"))
        assertFalse(UrlOrigin.sameOrigin("https://api.openai.com/v1", "http://api.openai.com/v1"))
        assertEquals("http://[::1]:8080", UrlOrigin.normalize("http://[::1]:8080/mcp"))
        assertNull(UrlOrigin.normalize("not-a-url"))
    }

    @Test
    fun toolCallShownPageExtractsValidReferenceAndRejectsTraversal() {
        val valid = ToolCallItem(
            id = 1L,
            toolName = "mcp__pages__show_html",
            status = ToolCallStatus.DONE,
            resultJson = """{"page":"drawn-pages/s1/page_1.html","title":"Trip Plan"}""",
        )
        val page = valid.shownPage()
        assertNotNull(page)
        assertEquals("drawn-pages/s1/page_1.html", page.reference)
        assertEquals("Trip Plan", page.title)

        val traversal = valid.copy(resultJson = """{"page":"drawn-pages/../secret.html","title":"Bad"}""")
        assertNull(traversal.shownPage())
    }

    @Test
    fun reverseApprovalReturningNullRepliesRejectedNeverApproves() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FixtureTransport(dispatcher = dispatcher)
        val client = BothyClient(transport = transport, dispatcher = dispatcher)
        client.onApprovalRequest = { null }
        val reply = transport.sendReverseRequest(
            id = JsonPrimitive(9),
            method = "approval/request",
            params = buildJsonObject {
                put("approvalId", "ap-null")
                put("sessionId", "s1")
                put("tool", "deleteAll")
                put("argumentsJson", "{}")
            },
        ).await()
        assertNotNull(reply["error"])
        assertEquals(JsonRpcErrorCodes.REJECTED.toString(), reply["error"]?.jsonObject?.get("code")?.jsonPrimitive?.content)
        assertFalse("result" in reply)
        client.close()
    }

    @Test
    fun reverseSendTimeoutCompromisesResponderAndClosesPeer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FixtureTransport(dispatcher = dispatcher)
        transport.sendHook = { delay(500L) }
        val peer = BothyRpcPeer(transport = transport, defaultTimeoutMs = 40L, dispatcher = dispatcher)
        var capturedResponder: cc.noharry.bothy.client.protocol.ReverseRpcResponder? = null
        peer.registerManagedHandler("approval/request") { _, responder ->
            capturedResponder = responder
        }
        transport.sendReverseRequest(id = JsonPrimitive("r1"), method = "approval/request")
        testScheduler.advanceUntilIdle()
        val responder = assertNotNull(capturedResponder)
        val err = assertFailsWith<BothyRpcException> {
            responder.respondResult(buildJsonObject { put("decision", "APPROVE_ONCE") })
        }
        assertEquals(JsonRpcErrorOrigin.TIMEOUT, err.origin)
        assertTrue(responder.isCompromised)
        assertTrue(peer.isClosed)
        peer.close()
    }

    private fun buildHandshakeTransport(dispatcher: kotlinx.coroutines.CoroutineDispatcher): FixtureTransport {
        lateinit var transport: FixtureTransport
        transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> {
                        assertEquals("bothy-mobile", params["clientName"]?.jsonPrimitive?.content)
                        assertNotNull(params["ceiling"]?.jsonObject)
                        transport.emitNotification(
                            "item/delta",
                            buildJsonObject {
                                put("sessionId", "s1")
                                put("turnId", "turn-1")
                                put("itemId", "item-1")
                                put("text", " world")
                            },
                        )
                        sampleInitializeResult()
                    }
                    "turn/start" -> {
                        assertEquals("s1", params["sessionId"]?.jsonPrimitive?.content)
                        assertEquals("Hello", params["inputText"]?.jsonPrimitive?.content)
                        assertEquals("high", params["reasoningEffort"]?.jsonPrimitive?.content)
                        buildJsonObject { put("turnId", "turn-1") }
                    }
                    "config/setOption" -> {
                        assertEquals("reasoningEffort", params["key"]?.jsonPrimitive?.content)
                        assertEquals("high", params["value"]?.jsonPrimitive?.content)
                        sampleConfigSnapshot(reasoningEffort = "high")
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        return transport
    }

    private class ZeroStringMessageChannel(private val delegate: MessageChannel) : MessageChannel {
        override val incoming: ReceiveChannel<JsonRpcMessage> = delegate.incoming
        override suspend fun send(message: JsonRpcMessage) = delegate.send(message)
        override suspend fun send(message: String): Nothing =
            throw AssertionError("In-process transport must not serialize JsonRpcMessage to String")
        override suspend fun receive(): String =
            throw AssertionError("In-process transport must not decode JsonRpcMessage from String")
        override fun incomingFrames(): Flow<String> =
            throw AssertionError("In-process transport must not use String frame flow")
        override fun close() = delegate.close()
        override fun close(cause: Throwable?) = delegate.close(cause)
    }
}
