@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.bothy.client.protocol.ClientInitPolicy
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.ApprovalSessionKey
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.decideApproval
import cc.noharry.bothy.client.transport.TransportException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class StoreHardeningTest {
    @Test
    fun connectBuffersLiveNotificationsUntilSnapshotInstalledAndReplaysFifo() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = buildBufferedConnectTransport(dispatcher)
        val store = BothyStore(
            transportFactory = { transport },
            deviceBridge = FakeDeviceCapabilitiesBridge(),
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()

        val state = store.state.value
        assertEquals("live-updated-model", state.config.model)
        assertEquals("high", state.config.reasoningEffort)
        assertEquals(2, state.items.size)
        assertEquals("Initial prompt", (state.items[0] as UserMessageItem).fullText)
        assertEquals("ABC", (state.items[1] as MessageItem).content)
        store.close()
    }

    @Test
    fun sessionScopedApprovalsIsolateCollidingApprovalIdsAcrossSessions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = buildMinimalStoreTransport(dispatcher)
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        val s1Reply = sendApproval(transport, rpcId = "r-s1", sessionId = "s1", approvalId = "ap-shared")
        val s2Reply = sendApproval(transport, rpcId = "r-s2", sessionId = "s2", approvalId = "ap-shared")
        advanceUntilIdle()
        assertEquals(2, store.currentState.pendingApprovals.size)

        assertTrue(store.decideApproval("ap-shared", ApprovalDecision.APPROVE_ONCE, sessionId = "s1"))
        assertEquals("APPROVE_ONCE", s1Reply.await()["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
        assertFalse(s2Reply.isCompleted)

        transport.emitNotification(
            "approval/resolved",
            buildJsonObject {
                put("sessionId", "s1")
                put("turnId", "t1")
                put("approvalId", "ap-shared")
                put("decision", "APPROVE_ONCE")
                put("decidedBy", "client")
            },
        )
        advanceUntilIdle()
        assertTrue(store.currentState.isApprovalTerminal("ap-shared", "s1"))
        assertFalse(store.currentState.isApprovalTerminal("ap-shared", "s2"))
        assertEquals("s2", store.currentState.pendingApprovals.single().threadId)

        assertTrue(store.decideApproval("ap-shared", ApprovalDecision.DENY, sessionId = "s2"))
        assertEquals("DENY", s2Reply.await()["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
        store.close()
    }

    @Test
    fun decideApprovalRejectsGenerationMismatchRetainsHandleOnTransientErrorAndChecksAccepted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = buildMinimalStoreTransport(dispatcher, fallbackAccepted = false)
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        val reply = sendApproval(transport, rpcId = "r-1", sessionId = "s1", approvalId = "ap-1")
        advanceUntilIdle()
        assertFalse(
            store.decideApproval(
                "ap-1",
                ApprovalDecision.APPROVE_ONCE,
                expectedGeneration = store.connectionGeneration + 1,
            ),
        )
        assertFalse(reply.isCompleted)

        var failOnce = true
        transport.sendHook = {
            if (failOnce) {
                failOnce = false
                throw TransportException("transient write failure")
            }
        }
        assertFalse(store.decideApproval("ap-1", ApprovalDecision.APPROVE_ONCE, sessionId = "s1"))
        assertFalse(reply.isCompleted)
        assertTrue(store.currentState.respondingApprovalIds.isEmpty())
        assertTrue(store.decideApproval("ap-1", ApprovalDecision.APPROVE_ONCE, sessionId = "s1"))
        assertEquals("APPROVE_ONCE", reply.await()["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)

        verifyFallbackAcceptedFalse(store)
        store.close()
    }

    @Test
    fun desktopStoreConnectNegotiatesDesktopPolicyAndExposesServerCapabilities() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = buildStrictDesktopTransport(dispatcher)
        val store = BothyStore(
            transportFactory = { transport },
            initPolicy = ClientInitPolicy.DESKTOP,
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()

        val caps = store.state.value.serverCapabilities
        assertTrue(caps.shellEnabled)
        assertTrue(caps.fileEditEnabled)
        assertEquals(SandboxMode.OFF, caps.sandboxMode)
        assertEquals("/Users/dev/project", caps.workspaceRoot)
        assertEquals("desktop-local", caps.profileId)
        assertTrue("workspace" in caps.features)
        store.close()
    }

    private suspend fun verifyFallbackAcceptedFalse(store: BothyStore) {
        val fallbackReq = ApprovalRequestParams(
            sessionId = "s1",
            turnId = "t2",
            approvalId = "ap-fallback",
            callId = "c2",
            tool = "writeFile",
            argumentsJson = """{"path":"a.txt"}""",
            domain = "files",
            reason = "File write requires approval",
        )
        store.updateStateImmediate { s ->
            val key = ApprovalSessionKey("s1", "ap-fallback")
            s.copy(
                scopedReverseApprovals = s.scopedReverseApprovals + (key to fallbackReq),
                reverseApprovals = s.reverseApprovals + ("ap-fallback" to fallbackReq),
            )
        }
        val scoped = store.runScopedAction {
            store.decideApproval("ap-fallback", ApprovalDecision.APPROVE_ONCE, sessionId = "s1")
        }
        assertFalse(scoped.value)
        assertNotNull(scoped.error)
        assertFalse(ApprovalSessionKey("s1", "ap-fallback") in store.currentState.scopedRespondingApprovals)
        assertFalse("ap-fallback" in store.currentState.respondingApprovalIds)
    }

    private fun sendApproval(
        transport: FixtureTransport,
        rpcId: String,
        sessionId: String,
        approvalId: String,
    ) = transport.sendReverseRequest(
        id = JsonPrimitive(rpcId),
        method = "approval/request",
        params = buildJsonObject {
            put("approvalId", approvalId)
            put("sessionId", sessionId)
            put("turnId", "t1")
            put("callId", "c1")
            put("tool", "createOrder")
            put("argumentsJson", """{"sku":"book"}""")
            put("domain", "commerce")
        },
    )

    private fun buildBufferedConnectTransport(dispatcher: CoroutineDispatcher): FixtureTransport {
        val s1 = sampleSessionSummary("s1", title = "Buffered")
        lateinit var transport: FixtureTransport
        transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, _ ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> {
                        transport.emitNotification(
                            "config/changed",
                            buildJsonObject {
                                put("snapshot", sampleConfigSnapshot(model = "live-updated-model", reasoningEffort = "high"))
                            },
                        )
                        sampleConfigSnapshot(model = "stale-initial-model")
                    }
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1))) }
                    "session/read" -> sampleSessionRead(
                        summary = s1,
                        items = listOf(sampleSessionItem(itemId = "u1", kind = "USER_MESSAGE", text = "Initial prompt")),
                        cursorSeq = 1L,
                    )
                    "session/subscribe" -> {
                        transport.emitNotification(
                            "item/started",
                            buildJsonObject {
                                put("sessionId", "s1")
                                put("item", sampleSessionItem(itemId = "a-live", kind = "AGENT_MESSAGE", status = "IN_PROGRESS", text = "A"))
                            },
                        )
                        transport.emitNotification("item/delta", buildJsonObject { put("sessionId", "s1"); put("itemId", "a-live"); put("text", "B") })
                        transport.emitNotification("item/delta", buildJsonObject { put("sessionId", "s1"); put("itemId", "a-live"); put("text", "C") })
                        buildJsonObject { put("cursorSeq", 1) }
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        return transport
    }

    private fun buildMinimalStoreTransport(
        dispatcher: CoroutineDispatcher,
        fallbackAccepted: Boolean = true,
    ): FixtureTransport = FixtureTransport(
        dispatcher = dispatcher,
        onRequest = { method, _ ->
            when (method) {
                "initialize" -> sampleInitializeResult()
                "config/get" -> sampleConfigSnapshot()
                "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                "approval/respond" -> buildJsonObject { put("accepted", fallbackAccepted) }
                else -> JsonObject(emptyMap())
            }
        },
    )

    private fun buildStrictDesktopTransport(dispatcher: CoroutineDispatcher): FixtureTransport = FixtureTransport(
        dispatcher = dispatcher,
        onRequest = { method, params ->
            when (method) {
                "initialize" -> {
                    val ceiling = params["ceiling"]?.jsonObject
                    val ok = ceiling?.get("allowShell")?.jsonPrimitive?.booleanOrNull == true &&
                        ceiling["minSandboxMode"]?.jsonPrimitive?.content == "OFF"
                    if (!ok) return@FixtureTransport FixtureRpcError(-32602, "Desktop ceiling rejected")
                    sampleInitializeResult(
                        serverName = "bothy-desktop-server",
                        sandboxMode = "OFF",
                        workspaceRoot = "/Users/dev/project",
                        shellEnabled = true,
                        fileEditEnabled = true,
                        profileId = "desktop-local",
                        features = listOf("memory", "workspace", "swarm"),
                    )
                }
                "config/get" -> sampleConfigSnapshot(
                    sandboxMode = "OFF",
                    shellEnabled = true,
                    fileEditEnabled = true,
                )
                "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                else -> JsonObject(emptyMap())
            }
        },
    )
}
