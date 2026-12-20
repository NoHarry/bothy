@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelSettingsView
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.OfferOption
import cc.noharry.bothy.client.protocol.DeviceToolServerIds
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.clearData
import cc.noharry.bothy.client.state.decideApproval
import cc.noharry.bothy.client.state.dismissApprovalModal
import cc.noharry.bothy.client.state.fetchModelSettings
import cc.noharry.bothy.client.state.readModelSettings
import cc.noharry.bothy.client.state.reopenApprovalModal
import cc.noharry.bothy.client.state.saveModelSettings
import cc.noharry.bothy.client.state.saveProvider
import cc.noharry.bothy.client.state.setAndroidUse
import cc.noharry.bothy.client.state.setMcpEnabled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class StoreRound2RegressionTest {
    @Test
    fun providerCanonicalEndpointChangeReconnectsRehandshakesAndRestoresActiveThread() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val server = EndpointSwitchServer(dispatcher)
        val store = BothyStore(
            transportFactory = { server.openConnection() },
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()
        assertTrue(store.selectThread("s2"))
        advanceUntilIdle()
        assertEquals(1, server.connectionCount)

        assertTrue(
            store.saveProvider(
                provider = ModelProvider.OPENAI,
                endpoint = ProviderEndpoint.CHAT_COMPLETIONS,
                model = "gpt-5",
                baseUrl = "https://api.openai.com/v1",
                apiKey = "sk-live-key",
            ),
        )
        advanceUntilIdle()

        assertEquals(2, server.connectionCount)
        assertEquals("https://api.openai.com/v1", server.lastPinnedEndpoint)
        assertEquals("s2", store.state.value.focusedSessionId)
        assertTrue(store.sendMessage("Hello after switch"))
        assertEquals(1, server.turnStartsAccepted)
        store.close()
    }

    @Test
    fun clearDataPropagatesFailuresAndClearsAllStaleStateOnSuccess() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = ClearDataHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()
        val approvalReply = harness.seedLiveState()
        advanceUntilIdle()

        harness.mode = ClearMode.RETURN_FALSE
        assertFalse(harness.store.clearData(includeMemory = true))
        assertEquals(BothyStore.CLEAR_DATA_FAILED_ERROR, harness.store.lastActionError)
        assertEquals(1, harness.store.currentState.items.size)

        harness.mode = ClearMode.THROW_ERROR
        val scopedErr = harness.store.runScopedAction { harness.store.clearData(includeMemory = true) }
        assertFalse(scopedErr.value)
        assertTrue(scopedErr.error?.contains("disk busy") == true)
        assertEquals(1, harness.store.currentState.items.size)

        harness.mode = ClearMode.SUCCEED
        assertTrue(harness.store.clearData(includeMemory = true))
        advanceUntilIdle()
        assertClearStateWiped(harness.store, approvalReply.await())
        harness.store.close()
    }

    @Test
    fun cardsOfferUpdatedEventAndCardsReadRestoreActiveOffers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cardsReadSessions = mutableListOf<String?>()
        val s1 = sampleSessionSummary("s1")
        val s2 = sampleSessionSummary("s2")
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult(features = listOf("cards"))
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1, s2))) }
                    "session/read" -> sampleSessionRead(if (params["sessionId"]?.jsonPrimitive?.content == "s2") s2 else s1)
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 1) }
                    "cards/read" -> {
                        val sid = params["sessionId"]?.jsonPrimitive?.content ?: "s1"
                        cardsReadSessions += sid
                        val label = if (sid == "s2") "Pick S2" else "Pick S1"
                        buildJsonObject { put("offer", sampleOfferJson(sid, label)) }
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()
        assertEquals("Pick S1", store.state.value.activeOffer?.options?.single()?.label)

        val updatedPayload = sampleOfferJson("s1", "Live Updated").toString()
        transport.emitNotification(
            "session/extensionEvent",
            buildJsonObject {
                put("sessionId", "s1")
                put("cursorSeq", 2L)
                put("recordedAtEpochMillis", 1_700_000_000_500L)
                put("namespace", "cards")
                put("eventType", "offer_updated")
                put("payloadJson", updatedPayload)
            },
        )
        advanceUntilIdle()
        assertEquals("Live Updated", store.state.value.activeOffer?.options?.single()?.label)

        assertTrue(store.selectThread("s2"))
        advanceUntilIdle()
        assertEquals("Pick S2", store.state.value.activeOffer?.options?.single()?.label)
        assertTrue("s1" in cardsReadSessions && "s2" in cardsReadSessions)
        store.close()
    }

    @Test
    fun loadOlderPaginatesBeforeSeqAndPrependsWithoutDroppingLiveItems() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val requestedBeforeSeqs = mutableListOf<Long?>()
        val s1 = sampleSessionSummary("s1")
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1))) }
                    "session/read" -> handlePagedRead(s1, params, requestedBeforeSeqs)
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 4) }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()
        transport.emitNotification(
            "item/started",
            buildJsonObject {
                put("sessionId", "s1")
                put("item", sampleSessionItem("m5", kind = "AGENT_MESSAGE", text = "Five"))
            },
        )
        advanceUntilIdle()

        assertTrue(store.loadOlder(limit = 2))
        assertEquals(listOf(null, 3L), requestedBeforeSeqs)
        assertEquals(listOf("One", "Two", "Three", "Four", "Five"), extractTexts(store.state.value.items))
        assertFalse(store.state.value.canLoadOlder)
        store.close()
    }

    @Test
    fun resyncRequiredResubscribesAndSelectThreadBuffersLiveNotificationsFifo() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val subscribed = mutableListOf<Pair<String, Long?>>()
        val s1 = sampleSessionSummary("s1")
        val s2 = sampleSessionSummary("s2")
        lateinit var transport: FixtureTransport
        transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1, s2))) }
                    "session/read" -> sampleSessionRead(
                        summary = if (params["sessionId"]?.jsonPrimitive?.content == "s2") s2 else s1,
                        items = listOf(sampleSessionItem("u-init", kind = "USER_MESSAGE", text = "Base")),
                        cursorSeq = 10L,
                    )
                    "session/subscribe" -> {
                        val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
                        subscribed += sid to params["afterSeq"]?.jsonPrimitive?.longOrNull
                        if (sid == "s2") emitSelectThreadBurst(transport)
                        buildJsonObject { put("cursorSeq", 10) }
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        assertTrue(store.selectThread("s2"))
        advanceUntilIdle()
        assertEquals("Hello world", (store.state.value.items.last() as MessageItem).content)

        transport.emitNotification(
            "session/resyncRequired",
            buildJsonObject { put("sessionId", "s2"); put("lastCursorSeq", 10); put("reason", "DURABLE_QUEUE_OVERFLOW") },
        )
        advanceUntilIdle()
        assertEquals(2, subscribed.count { it.first == "s2" })
        store.close()
    }

    @Test
    fun atomicApprovalSettlementPreventsDoubleSettleAndDuplicateClobberAndPreservesReopenSessionId() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val transport = buildMinimalTransport(dispatcher)
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        val firstReply = sendReverseApproval(transport, "rpc-1", "s1", "ap-1")
        advanceUntilIdle()
        transport.sendHook = { msg -> if (msg is JsonRpcResponse && msg.id.content == "rpc-1") gate.await() }

        val firstJob = async { store.decideApproval("ap-1", ApprovalDecision.APPROVE_ONCE, sessionId = "s1") }
        runCurrent()
        assertFalse(store.decideApproval("ap-1", ApprovalDecision.DENY, sessionId = "s1"))
        val dupReply = sendReverseApproval(transport, "rpc-dup", "s1", "ap-1")
        runCurrent()
        assertNotNull(dupReply.await()["error"])

        gate.complete(Unit)
        runCurrent()
        assertTrue(firstJob.await())
        assertEquals("APPROVE_ONCE", firstReply.await()["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)

        verifyExplicitSessionReopen(transport, store) { runCurrent() }
        store.close()
    }

    @Test
    fun deviceToolsListHydrationMcpRoutingAndRealModelSettingsRpcs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = DeviceAndModelSettingsHarness(dispatcher, supportModelSettings = false)
        harness.store.connect()
        advanceUntilIdle()

        assertEquals(3, harness.store.state.value.mcpProviders.size)
        assertTrue(harness.store.state.value.mcpStatus.mediaAccess)
        assertTrue(harness.store.setMcpEnabled(DeviceToolServerIds.CALENDAR, true))
        assertTrue(harness.store.setMcpEnabled("ext-github", true))
        assertEquals(listOf(DeviceToolServerIds.CALENDAR), harness.deviceToolToggleCalls)
        assertEquals(listOf("ext-github"), harness.externalMcpToggleCalls)

        assertTrue(harness.store.setAndroidUse(true))
        assertTrue(harness.store.state.value.preferences.androidUse.enabled)
        assertEquals(AndroidUseState.FAILED, harness.store.state.value.preferences.androidUse.state)

        assertNull(harness.store.fetchModelSettings(listOf("deepseek-chat")))
        assertFalse(harness.store.saveModelSettings(listOf(ModelSettingsView(model = "deepseek-chat", windowOverride = 64_000L))))
        assertEquals(false, harness.store.state.value.serverCapabilities.modelSettingsSupported)
        harness.store.close()

        verifySupportedModelSettingsRoundTrip(dispatcher)
    }

    private suspend fun verifySupportedModelSettingsRoundTrip(dispatcher: CoroutineDispatcher) {
        val supported = DeviceAndModelSettingsHarness(dispatcher, supportModelSettings = true)
        supported.store.connect()
        val fetched = supported.store.fetchModelSettings(listOf("deepseek-chat"))
        assertEquals(128_000L, fetched?.single()?.windowOverride)
        assertEquals(128_000L, supported.store.readModelSettings(listOf("deepseek-chat")).single().windowOverride)
        assertTrue(supported.store.saveModelSettings(listOf(ModelSettingsView("deepseek-chat", windowOverride = 256_000L))))
        assertEquals(256_000L, supported.store.readModelSettings(listOf("deepseek-chat")).single().windowOverride)
        assertEquals(true, supported.store.state.value.serverCapabilities.modelSettingsSupported)
        supported.store.close()
    }

    private fun verifyExplicitSessionReopen(
        transport: FixtureTransport,
        store: BothyStore,
        pump: () -> Unit,
    ) {
        sendReverseApproval(transport, "rpc-r1", "s1", "ap-shared")
        sendReverseApproval(transport, "rpc-r2", "s2", "ap-shared")
        pump()
        store.dismissApprovalModal("ap-shared", sessionId = "s1")
        store.dismissApprovalModal("ap-shared", sessionId = "s2")
        assertNull(store.currentState.nextApprovalModal)

        store.reopenApprovalModal("ap-shared", sessionId = "s2")
        assertEquals("s2", store.currentState.nextApprovalModal?.threadId)
    }

    private fun emitSelectThreadBurst(transport: FixtureTransport) {
        transport.emitNotification(
            "item/started",
            buildJsonObject {
                put("sessionId", "s2")
                put("item", sampleSessionItem("a-live", kind = "AGENT_MESSAGE", status = "IN_PROGRESS", text = "Hello"))
            },
        )
        transport.emitNotification(
            "item/delta",
            buildJsonObject { put("sessionId", "s2"); put("itemId", "a-live"); put("text", " world") },
        )
    }

    private fun handlePagedRead(
        s1: JsonObject,
        params: JsonObject,
        requestedBeforeSeqs: MutableList<Long?>,
    ): JsonObject {
        val before = params["beforeSeq"]?.jsonPrimitive?.longOrNull
        requestedBeforeSeqs += before
        return if (before == null) {
            sampleSessionRead(
                summary = s1,
                items = listOf(
                    sampleSessionItem("m3", kind = "USER_MESSAGE", text = "Three", metadata = mapOf("seq" to "3")),
                    sampleSessionItem("m4", kind = "AGENT_MESSAGE", text = "Four", metadata = mapOf("seq" to "4")),
                ),
                cursorSeq = 4L,
                hasMore = true,
            )
        } else {
            sampleSessionRead(
                summary = s1,
                items = listOf(
                    sampleSessionItem("m1", kind = "USER_MESSAGE", text = "One", metadata = mapOf("seq" to "1")),
                    sampleSessionItem("m2", kind = "AGENT_MESSAGE", text = "Two", metadata = mapOf("seq" to "2")),
                ),
                cursorSeq = 2L,
                hasMore = false,
            )
        }
    }

    private fun assertClearStateWiped(store: BothyStore, approvalReply: JsonObject) {
        assertNotNull(approvalReply["error"])
        assertFalse("result" in approvalReply)
        val s = store.currentState
        assertEquals("", s.focusedSessionId)
        assertTrue(s.items.isEmpty())
        assertTrue(s.sessions.isEmpty())
        assertTrue(s.offers.isEmpty())
        assertTrue(s.questionCards.isEmpty())
        assertTrue(s.pendingApprovals.isEmpty())
        assertTrue(s.memory.memories.isEmpty())
    }

    private fun sendReverseApproval(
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
            put("argumentsJson", """{"sku":"a"}""")
            put("domain", "commerce")
        },
    )

    private fun buildMinimalTransport(dispatcher: CoroutineDispatcher): FixtureTransport = FixtureTransport(
        dispatcher = dispatcher,
        onRequest = { method, _ ->
            when (method) {
                "initialize" -> sampleInitializeResult()
                "config/get" -> sampleConfigSnapshot()
                "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                else -> JsonObject(emptyMap())
            }
        },
    )

    private fun sampleOfferJson(sessionId: String, label: String): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("turnId", "t1")
        put("createdAtMillis", 1_700_000_000_000L)
        put(
            "options",
            buildJsonArray {
                add(buildJsonObject { put("label", label); put("call", kotlinx.serialization.json.JsonNull) })
            },
        )
    }

    private fun extractTexts(items: List<cc.noharry.bothy.client.protocol.ConversationItem>): List<String> =
        items.map { item ->
            when (item) {
                is UserMessageItem -> item.fullText
                is MessageItem -> item.content
                else -> ""
            }
        }

    private class EndpointSwitchServer(private val dispatcher: CoroutineDispatcher) {
        private var currentEndpoint = "http://127.0.0.1:8080"
        var connectionCount = 0
        var lastPinnedEndpoint: String? = null
        var turnStartsAccepted = 0
        private val s1 = sampleSessionSummary("s1", title = "First")
        private val s2 = sampleSessionSummary("s2", title = "Second")

        fun openConnection(): FixtureTransport {
            connectionCount++
            var connPinned: String? = null
            return FixtureTransport(
                dispatcher = dispatcher,
                onRequest = { method, params ->
                    when (method) {
                        "initialize" -> {
                            connPinned = params["ceiling"]?.jsonObject?.get("pinnedEndpoint")?.jsonPrimitive?.content ?: currentEndpoint
                            lastPinnedEndpoint = connPinned
                            sampleInitializeResult(canonicalEndpoint = currentEndpoint)
                        }
                        "config/get" -> sampleConfigSnapshot(baseUrl = currentEndpoint, canonicalEndpoint = currentEndpoint)
                        "config/connect" -> {
                            currentEndpoint = params["baseUrl"]?.jsonPrimitive?.content ?: currentEndpoint
                            sampleConfigSnapshot(
                                providerId = "openai",
                                baseUrl = currentEndpoint,
                                canonicalEndpoint = currentEndpoint,
                                model = params["model"]?.jsonPrimitive?.content ?: "gpt-5",
                            )
                        }
                        "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1, s2))) }
                        "session/read" -> sampleSessionRead(if (params["sessionId"]?.jsonPrimitive?.content == "s2") s2 else s1)
                        "session/subscribe" -> buildJsonObject { put("cursorSeq", 1) }
                        "turn/start" -> {
                            if (connPinned != currentEndpoint) {
                                FixtureRpcError(JsonRpcErrorCodes.REJECTED, "ENDPOINT_CHANGED")
                            } else {
                                turnStartsAccepted++
                                buildJsonObject { put("turnId", "turn-$turnStartsAccepted") }
                            }
                        }
                        else -> JsonObject(emptyMap())
                    }
                },
            )
        }
    }

    private enum class ClearMode { RETURN_FALSE, THROW_ERROR, SUCCEED }

    private class ClearDataHarness(dispatcher: CoroutineDispatcher) {
        var mode: ClearMode = ClearMode.SUCCEED
        private var cleared = false
        private val s1 = sampleSessionSummary("s1")
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, _ ->
                when (method) {
                    "initialize" -> sampleInitializeResult(features = listOf("memory", "cards"))
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(if (cleared) emptyList() else listOf(s1))) }
                    "session/read" -> sampleSessionRead(s1, listOf(sampleSessionItem("u1", kind = "USER_MESSAGE", text = "Hello")))
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 1) }
                    "memory/read" -> buildJsonObject {
                        put("enabled", true)
                        put(
                            "memories",
                            if (cleared) JsonArray(emptyList()) else buildJsonArray {
                                add(buildJsonObject { put("id", "m1"); put("category", "PLACES"); put("content", "Kyoto") })
                            },
                        )
                    }
                    "data/clear" -> when (mode) {
                        ClearMode.RETURN_FALSE -> buildJsonObject { put("cleared", false) }
                        ClearMode.THROW_ERROR -> FixtureRpcError(-32603, "disk busy")
                        ClearMode.SUCCEED -> {
                            cleared = true
                            buildJsonObject { put("cleared", true) }
                        }
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)

        fun seedLiveState(): CompletableDeferred<JsonObject> {
            store.updateStateImmediate { s ->
                s.copy(
                    offers = mapOf(
                        "s1" to Offer(
                            sessionId = "s1",
                            turnId = "t1",
                            options = listOf(OfferOption(label = "Opt", call = null)),
                            createdAtMillis = 1_700_000_000_000L,
                        ),
                    ),
                )
            }
            transport.emitNotification(
                "question/asked",
                buildJsonObject { put("sessionId", "s1"); put("turnId", "t1"); put("questionId", "q1"); put("text", "Color?") },
            )
            return transport.sendReverseRequest(
                id = JsonPrimitive("ap-clear"),
                method = "approval/request",
                params = buildJsonObject {
                    put("approvalId", "ap-1")
                    put("sessionId", "s1")
                    put("tool", "createOrder")
                    put("argumentsJson", """{"sku":"1"}""")
                },
            )
        }
    }

    private class DeviceAndModelSettingsHarness(
        dispatcher: CoroutineDispatcher,
        private val supportModelSettings: Boolean,
    ) {
        val deviceToolToggleCalls = mutableListOf<String>()
        val externalMcpToggleCalls = mutableListOf<String>()
        private var savedWindow: Long? = 128_000L
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult(features = listOf("android_use", "device_media"))
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                    "deviceTools/list" -> buildJsonObject {
                        put(
                            "servers",
                            buildJsonArray {
                                add(buildJsonObject { put("id", DeviceToolServerIds.CALENDAR); put("title", "Calendar"); put("enabled", false) })
                                add(buildJsonObject { put("id", DeviceToolServerIds.NOTIFICATIONS); put("title", "Notifications"); put("enabled", false) })
                                add(buildJsonObject { put("id", DeviceToolServerIds.MEDIA); put("title", "Media"); put("enabled", true); put("notificationAccessGranted", true) })
                            },
                        )
                    }
                    "deviceTools/setEnabled" -> {
                        deviceToolToggleCalls += params["id"]?.jsonPrimitive?.content.orEmpty()
                        JsonObject(emptyMap())
                    }
                    "mcp/setEnabled" -> {
                        externalMcpToggleCalls += params["id"]?.jsonPrimitive?.content.orEmpty()
                        JsonObject(emptyMap())
                    }
                    "modelSettings/read" -> if (!supportModelSettings) {
                        FixtureRpcError(JsonRpcErrorCodes.METHOD_NOT_FOUND, "Not supported")
                    } else {
                        buildJsonObject {
                            put(
                                "models",
                                buildJsonArray {
                                    add(buildJsonObject { put("model", "deepseek-chat"); savedWindow?.let { put("windowOverride", it) } })
                                },
                            )
                        }
                    }
                    "modelSettings/save" -> if (!supportModelSettings) {
                        FixtureRpcError(JsonRpcErrorCodes.METHOD_NOT_FOUND, "Not supported")
                    } else {
                        savedWindow = params["models"]?.let { it as? JsonArray }?.firstOrNull()?.jsonObject
                            ?.get("windowOverride")?.jsonPrimitive?.longOrNull
                        JsonObject(emptyMap())
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(
            transportFactory = { transport },
            deviceBridge = FakeDeviceCapabilitiesBridge(),
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
    }
}
