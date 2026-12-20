@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.decideApproval
import cc.noharry.bothy.client.state.fetchProviderModels
import cc.noharry.bothy.client.state.submitApprovalDecision
import cc.noharry.bothy.client.transport.DeviceStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

class StoreRound3RegressionTest {
    @Test
    fun enforcedSandboxModeFromInitializeIsNotOverwrittenByConfigGetOrConfigChanged() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, _ ->
                when (method) {
                    "initialize" -> sampleInitializeResult(sandboxMode = "OFF")
                    "config/get" -> sampleConfigSnapshot(sandboxMode = "STRICT")
                    "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        assertEquals(SandboxMode.OFF, store.state.value.serverCapabilities.sandboxMode)
        assertEquals(SandboxMode.OFF, store.state.value.sandboxMode)

        transport.emitNotification(
            "config/changed",
            buildJsonObject { put("snapshot", sampleConfigSnapshot(sandboxMode = "STRICT")) },
        )
        advanceUntilIdle()

        assertEquals(SandboxMode.OFF, store.state.value.serverCapabilities.sandboxMode)
        assertEquals(SandboxMode.OFF, store.state.value.sandboxMode)
        store.close()
    }

    @Test
    fun loadOlderExtractsNumericSnapshotIdsAndDeduplicatesPrefixedBeforeSeqIds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seenBeforeSeqs = mutableListOf<Long?>()
        val seenLimits = mutableListOf<Long?>()
        val s1 = sampleSessionSummary("s1")
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot()
                    "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1))) }
                    "session/read" -> handleNumericAndPrefixedRead(s1, params, seenBeforeSeqs, seenLimits)
                    "session/subscribe" -> buildJsonObject { put("cursorSeq", 102) }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        assertEquals(101L, store.state.value.sessionOldestSeqs["s1"])
        assertTrue(store.loadOlder(limit = 2))
        assertEquals(listOf(null, 101L), seenBeforeSeqs)
        assertEquals(listOf<Long?>(100L, 2L), seenLimits)
        assertEquals(listOf("Old 100", "Snap 101", "Snap 102"), itemTexts(store))
        assertEquals(100L, store.state.value.sessionOldestSeqs["s1"])
        store.close()
    }

    @Test
    fun approvalWireSendSurvivesCallerCoroutineCancellationAndModalExit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val transport = buildMinimalApprovalTransport(dispatcher)
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()

        val reply1 = emitReverseApproval(transport, rpcId = "r-cancel", approvalId = "ap-cancel")
        runCurrent()
        transport.sendHook = { msg -> if (msg is JsonRpcResponse && msg.id.content == "r-cancel") gate.await() }

        val uiCallerJob = launch(dispatcher) {
            store.decideApproval("ap-cancel", ApprovalDecision.APPROVE_ONCE, sessionId = "s1")
        }
        runCurrent()
        assertEquals(null, store.currentState.nextApprovalModal)
        uiCallerJob.cancel()
        runCurrent()

        gate.complete(Unit)
        runCurrent()
        assertEquals("APPROVE_ONCE", reply1.await()["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)

        val reply2 = emitReverseApproval(transport, rpcId = "r-submit", approvalId = "ap-submit")
        runCurrent()
        val submitJob = store.submitApprovalDecision("ap-submit", ApprovalDecision.DENY, sessionId = "s1")
        runCurrent()
        submitJob.join()
        assertEquals("DENY", reply2.await()["result"]?.jsonObject?.get("decision")?.jsonPrimitive?.content)
        store.close()
    }

    @Test
    fun deviceStatusAndroidUseEnabledDrivesPreferencesInsteadOfAccessibilityInference() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val parsed = DeviceStatus.fromMap(
            mapOf(
                "platform" to "android",
                "androidUseSupported" to true,
                "androidUseEnabled" to true,
                "accessibilityEnabled" to false,
                "accessibilityConnected" to false,
            ),
        )
        assertEquals(true, parsed.androidUseEnabled)

        val bridge = FakeDeviceCapabilitiesBridge(status = parsed)
        val store = BothyStore(
            transportFactory = { buildMinimalApprovalTransport(dispatcher, features = listOf("android_use")) },
            deviceBridge = bridge,
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()
        assertTrue(store.state.value.preferences.androidUse.enabled)
        assertEquals(AndroidUseState.FAILED, store.state.value.preferences.androidUse.state)

        bridge.status = parsed.copy(androidUseEnabled = false, accessibilityConnected = true)
        store.setAppInFront(true)
        advanceUntilIdle()
        assertFalse(store.state.value.preferences.androidUse.enabled)
        assertEquals(AndroidUseState.OFF, store.state.value.preferences.androidUse.state)
        store.close()
    }

    private fun handleNumericAndPrefixedRead(
        s1: JsonObject,
        params: JsonObject,
        seenBeforeSeqs: MutableList<Long?>,
        seenLimits: MutableList<Long?>,
    ): JsonObject {
        val before = params["beforeSeq"]?.jsonPrimitive?.longOrNull
        seenBeforeSeqs += before
        seenLimits += params["limit"]?.jsonPrimitive?.longOrNull
        return if (before == null) {
            sampleSessionRead(
                summary = s1,
                items = listOf(
                    sampleSessionItem("101", kind = "AGENT_MESSAGE", text = "Snap 101"),
                    sampleSessionItem("102", kind = "AGENT_MESSAGE", text = "Snap 102"),
                ),
                cursorSeq = 102L,
                hasMore = true,
            )
        } else {
            sampleSessionRead(
                summary = s1,
                items = listOf(
                    sampleSessionItem("user-100", kind = "USER_MESSAGE", text = "Old 100"),
                    sampleSessionItem("msg-101", kind = "AGENT_MESSAGE", text = "Dup 101"),
                ),
                cursorSeq = 101L,
                hasMore = false,
            )
        }
    }

    private fun buildMinimalApprovalTransport(
        dispatcher: CoroutineDispatcher,
        features: List<String> = listOf("memory", "cards"),
    ): FixtureTransport = FixtureTransport(
        dispatcher = dispatcher,
        onRequest = { method, _ ->
            when (method) {
                "initialize" -> sampleInitializeResult(features = features)
                "config/get" -> sampleConfigSnapshot()
                "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                else -> JsonObject(emptyMap())
            }
        },
    )

    private fun emitReverseApproval(transport: FixtureTransport, rpcId: String, approvalId: String) =
        transport.sendReverseRequest(
            id = JsonPrimitive(rpcId),
            method = "approval/request",
            params = buildJsonObject {
                put("approvalId", approvalId)
                put("sessionId", "s1")
                put("turnId", "t1")
                put("callId", "c1")
                put("tool", "createOrder")
                put("argumentsJson", """{"sku":"a"}""")
                put("domain", "commerce")
            },
        )

    @Test
    fun fetchProviderModelsOmitsBaseUrlOverrideWhenMatchingSavedProviderAndCachesResults() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seenBaseUrls = mutableListOf<String?>()
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, params ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot(providerId = "openai", baseUrl = "https://api.noharry.cc/v1")
                    "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                    "config/fetchModels" -> {
                        val base = (params as? JsonObject)?.get("baseUrl")?.let { (it as? JsonPrimitive)?.content }
                        seenBaseUrls.add(base)
                        buildJsonObject {
                            put("canonicalEndpoint", "https://api.noharry.cc/v1")
                            put("models", JsonArray(listOf(JsonPrimitive("gpt-6-sol"), JsonPrimitive("grok-4.6"))))
                        }
                    }
                    else -> buildJsonObject {}
                }
            },
        )
        val store = BothyStore(transportFactory = { transport }, deltaFlushIntervalMs = 0L, dispatcher = dispatcher)
        store.connect()
        advanceUntilIdle()
        val savedModels = store.fetchProviderModels("openai", ModelProvider.OPENAI, "https://api.noharry.cc/v1/")
        assertEquals(listOf("gpt-6-sol", "grok-4.6"), savedModels)
        assertEquals(listOf<String?>(null), seenBaseUrls)
        assertTrue(store.state.value.configEditor.modelOptions.containsAll(listOf("gpt-6-sol", "grok-4.6")))
        store.fetchProviderModels("openai", ModelProvider.OPENAI, "https://other.example/v1")
        assertEquals(listOf<String?>(null, "https://other.example/v1"), seenBaseUrls)
        store.close()
    }

    private fun itemTexts(store: BothyStore): List<String> = store.state.value.items.map { item ->
        when (item) {
            is UserMessageItem -> item.fullText
            is MessageItem -> item.content
            else -> ""
        }
    }
}
