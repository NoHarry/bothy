@file:OptIn(
    kotlin.io.encoding.ExperimentalEncodingApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.settingsModelsTitle
import cc.noharry.bothy.client.protocol.DesktopSwarmLaunchMemberSpecDto
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.AppLanguage
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppThemeMode
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.InMemoryPreferencesStorage
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.client.state.clearData
import cc.noharry.bothy.client.state.decideApproval
import cc.noharry.bothy.client.state.launchSwarmTask
import cc.noharry.bothy.client.state.loadPageHtml
import cc.noharry.bothy.client.state.loadPictureBytes
import cc.noharry.bothy.client.state.openAccessibilitySettings
import cc.noharry.bothy.client.state.refreshMemory
import cc.noharry.bothy.client.state.saveProvider
import cc.noharry.bothy.client.state.writeMemory
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class BothyStoreTest {
    @Test
    fun providerSaveBlocksBlankKeyAcrossOriginProviderOrProfileMismatch() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val store = BothyStore(
            transportFactory = { buildProviderSaveTransport(dispatcher, calls) },
            deviceBridge = FakeDeviceCapabilitiesBridge(),
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()

        assertFalse(store.saveProvider(ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "gpt-4o", "https://evil.example.com/v1", "", "openai"))
        assertFalse(store.saveProvider(ModelProvider.ANTHROPIC, ProviderEndpoint.MESSAGES, "claude-3-7", "https://api.openai.com/v1", "", "openai"))
        assertFalse(store.saveProvider(ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "gpt-4o-mini", "https://api.openai.com/v1", "", "other-profile"))
        assertTrue(calls.none { it.first == "config/connect" })

        assertTrue(store.saveProvider(ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "gpt-4o-mini", "HTTPS://API.OPENAI.COM:443/v2", "", "openai"))
        assertEquals(1, calls.count { it.first == "config/connect" })
        store.close()
    }

    @Test
    fun disconnectFailsClosedOnPendingReverseApprovalsWithoutApproving() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = FixtureTransport(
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
        val store = BothyStore(
            transportFactory = { transport },
            deviceBridge = FakeDeviceCapabilitiesBridge(),
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()

        val replyDeferred = transport.sendReverseRequest(
            id = JsonPrimitive("ap-req-1"),
            method = "approval/request",
            params = buildJsonObject {
                put("approvalId", "ap-1")
                put("sessionId", "s1")
                put("toolName", "createOrder")
                put("argumentsJson", """{"amount":99}""")
            },
        )
        advanceUntilIdle()
        assertEquals(1, store.currentState.pendingApprovals.size)

        store.disconnect()
        val reply = replyDeferred.await()
        assertNotNull(reply["error"])
        assertFalse("result" in reply)
        store.close()
    }

    @Test
    fun connectSwitchesFocusedSessionAndCoalescesStreamingDeltas() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = StoreFlowHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()

        assertEquals("deepseek-chat", harness.store.state.value.config.model)
        assertEquals("Plan Kyoto", (harness.store.state.value.items.single() as UserMessageItem).fullText)
        assertTrue("initialize" in harness.called && "session/list" in harness.called && "session/subscribe" in harness.called)

        assertTrue(harness.store.selectThread("session-2"))
        advanceUntilIdle()
        assertEquals("session-2", harness.store.state.value.focusedSessionId)
        assertEquals("Buy milk", (harness.store.state.value.items.single() as UserMessageItem).fullText)
        assertEquals("session-2", harness.prefs.lastThreadId)

        harness.transport.emitNotification("item/delta", buildJsonObject { put("sessionId", "session-2"); put("itemId", "a-1"); put("text", "Sure, ") })
        harness.transport.emitNotification("item/delta", buildJsonObject { put("sessionId", "session-2"); put("itemId", "a-1"); put("text", "added milk.") })
        advanceTimeBy(10L)
        assertEquals("Sure, added milk.", (harness.store.currentState.items.last() as MessageItem).content)
        advanceTimeBy(40L)
        assertEquals("Sure, added milk.", (harness.store.state.value.items.last() as MessageItem).content)
        harness.store.close()
    }

    @Test
    fun cachesMediaClearsDataIsolatesScopedErrorsAndRefusesIncompleteApproval() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = StoreFlowHarness(dispatcher)
        harness.store.connect()
        advanceUntilIdle()

        assertEquals("<h1>Kyoto</h1>", harness.store.loadPageHtml("drawn-pages/s1/p1.html"))
        assertEquals("<h1>Kyoto</h1>", harness.store.loadPageHtml("drawn-pages/s1/p1.html"))
        assertEquals(1, harness.pageReads)
        assertContentEquals(harness.samplePng, harness.store.loadPictureBytes("generated-images/s1/pic.png"))
        assertTrue(harness.store.clearData(includeMemory = true))
        assertEquals("<h1>Kyoto</h1>", harness.store.loadPageHtml("drawn-pages/s1/p1.html"))
        assertEquals(2, harness.pageReads)

        assertTrue(harness.store.writeMemory(MemoryCategory.PLACES, "Kyoto").saved)
        harness.store.refreshMemory()
        assertTrue(harness.store.openAccessibilitySettings())
        assertEquals(1, harness.deviceBridge.accessibilityOpenCount)

        harness.transport.sendReverseRequest(
            id = JsonPrimitive("ap-incomplete"),
            method = "approval/request",
            params = buildJsonObject { put("approvalId", "ap-no-args"); put("sessionId", "session-1"); put("tool", "dangerousAction") },
        )
        advanceUntilIdle()
        val scopedIncomplete = harness.store.runScopedAction {
            harness.store.decideApproval("ap-no-args", ApprovalDecision.APPROVE_ONCE)
        }
        assertFalse(scopedIncomplete.value)
        assertNotNull(scopedIncomplete.error)
        assertNull(harness.store.lastActionError)
        harness.store.close()
    }

    @Test
    fun preferencesAndBilingualStringsParity() {
        val storage = InMemoryPreferencesStorage()
        val prefs = AppPreferences(storage)
        prefs.setThemeMode(AppThemeMode.DARK)
        prefs.setLanguage(AppLanguage.ZH)
        prefs.setTransportConfig(TransportKind.TCP, host = "192.168.1.5", port = 9001)
        prefs.setLastThreadId("thread-42")
        prefs.setLastModel("claude-sonnet")

        val reloaded = AppPreferences(storage).apply { load() }
        assertEquals(AppThemeMode.DARK, reloaded.themeMode)
        assertEquals(AppLanguage.ZH, reloaded.language)
        assertEquals(TransportKind.TCP, reloaded.transportKind)
        assertEquals("192.168.1.5", reloaded.tcpHost)
        assertEquals(9001, reloaded.tcpPort)
        assertEquals("thread-42", reloaded.lastThreadId)
        assertEquals("claude-sonnet", reloaded.lastModel)

        assertEquals("模型与服务", AppStrings.forLanguage(AppLanguage.ZH).settingsModelsTitle)
        assertEquals("Models & Services", AppStrings.forLanguage(AppLanguage.EN).settingsModelsTitle)
        assertEquals("Bothy", AppStrings.forLanguageTag("zh-CN").appTitle)
        assertTrue(AppStrings.forLanguageTag("zh-Hans-CN").isZh)
        assertFalse(AppStrings.forLanguageTag("en-US").isZh)
    }

    @Test
    fun launchSwarmTaskUsesStructuredRpcWhenSupported() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val structuredCalls = mutableListOf<Pair<String, JsonObject>>()
        val structuredStore = BothyStore(
            transportFactory = {
                FixtureTransport(dispatcher = dispatcher, onRequest = { method, params ->
                    structuredCalls += method to params
                    when (method) {
                        "initialize" -> sampleInitializeResult(features = listOf("swarm", "swarm.launch.v1"))
                        "config/get" -> sampleConfigSnapshot(model = "gpt-test")
                        "session/list" -> buildJsonObject { put("items", JsonArray(listOf(sampleSessionSummary("s-swarm")))) }
                        "session/read" -> sampleSessionRead(sampleSessionSummary("s-swarm"), emptyList())
                        "session/subscribe" -> buildJsonObject { put("cursorSeq", 1) }
                        "swarm/launch" -> buildJsonObject {
                            put("sessionId", "s-swarm"); put("treeId", "s-swarm"); put("turnId", "t-swarm-1")
                            put("launchedMemberIds", JsonArray(emptyList()))
                        }
                        else -> JsonObject(emptyMap())
                    }
                })
            },
            deviceBridge = FakeDeviceCapabilitiesBridge(),
            dispatcher = dispatcher,
        )
        structuredStore.connect(); advanceUntilIdle()
        assertTrue(structuredStore.launchSwarmTask(task = "Audit auth", fallbackPrompt = "[Swarm] Audit auth"))
        advanceUntilIdle()
        val launchCall = structuredCalls.firstOrNull { it.first == "swarm/launch" }
        assertNotNull(launchCall)
        assertEquals("[Swarm] Audit auth", launchCall.second["task"]?.jsonPrimitive?.content)
        assertTrue(structuredCalls.none { it.first == "turn/start" })
        assertEquals("t-swarm-1", (structuredStore.currentState.items.last() as UserMessageItem).turnId)

        // When explicit members are supplied, raw clean task is passed directly without wrapper.
        assertTrue(
            structuredStore.launchSwarmTask(
                task = "Audit auth",
                fallbackPrompt = "[Swarm] Audit auth",
                members = listOf(DesktopSwarmLaunchMemberSpecDto(name = "auth", preset = "EXPLORER", brief = "Inspect auth.kt")),
            ),
        )
        advanceUntilIdle()
        val explicitLaunch = structuredCalls.last { it.first == "swarm/launch" }
        assertEquals("Audit auth", explicitLaunch.second["task"]?.jsonPrimitive?.content)
        assertTrue(structuredStore.launchSwarmTask("Audit auth"))
        advanceUntilIdle()
        val modern = structuredCalls.last { it.first == "swarm/launch" }.second.getValue("task").jsonPrimitive.content
        assertTrue("wait_for_updates" in modern && "await_results" in modern && "swarm_wait" !in modern)
        structuredStore.close()
    }

    @Test
    fun launchSwarmTaskFallsBackOnLegacyServers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val legacyCalls = mutableListOf<Pair<String, JsonObject>>()
        val legacyStore = BothyStore(
            transportFactory = {
                FixtureTransport(dispatcher = dispatcher, onRequest = { method, params ->
                    legacyCalls += method to params
                    when (method) {
                        "initialize" -> sampleInitializeResult(features = listOf("swarm"))
                        "config/get" -> sampleConfigSnapshot(model = "gpt-test")
                        "session/list" -> buildJsonObject { put("items", JsonArray(listOf(sampleSessionSummary("s-old")))) }
                        "session/read" -> sampleSessionRead(sampleSessionSummary("s-old"), emptyList())
                        "session/subscribe" -> buildJsonObject { put("cursorSeq", 1) }
                        "turn/start" -> buildJsonObject { put("sessionId", "s-old"); put("turnId", "t-legacy-1") }
                        else -> JsonObject(emptyMap())
                    }
                })
            },
            deviceBridge = FakeDeviceCapabilitiesBridge(),
            dispatcher = dispatcher,
        )
        legacyStore.connect(); advanceUntilIdle()
        assertTrue(legacyStore.launchSwarmTask(task = "Audit auth", fallbackPrompt = "[Swarm] Audit auth"))
        advanceUntilIdle()
        assertTrue(legacyCalls.none { it.first == "swarm/launch" })
        val fallbackCall = legacyCalls.firstOrNull { it.first == "turn/start" }
        assertNotNull(fallbackCall)
        assertEquals("[Swarm] Audit auth", fallbackCall.second["inputText"]?.jsonPrimitive?.content)
        assertTrue(legacyStore.launchSwarmTask("Audit auth"))
        advanceUntilIdle()
        val prompt = legacyCalls.last { it.first == "turn/start" }.second.getValue("inputText").jsonPrimitive.content
        assertTrue("swarm_wait" in prompt && "Audit auth" in prompt)
        assertFalse("wait_for_updates" in prompt || "await_results" in prompt)
        assertTrue(legacyCalls.none { it.first == "swarm/launch" })
        legacyStore.close()
    }

    private fun buildProviderSaveTransport(
        dispatcher: CoroutineDispatcher,
        calls: MutableList<Pair<String, JsonObject>>,
    ): FixtureTransport = FixtureTransport(
        dispatcher = dispatcher,
        onRequest = { method, params ->
            calls += method to params
            when (method) {
                "initialize" -> sampleInitializeResult()
                "config/get" -> sampleConfigSnapshot(
                    providerId = "openai",
                    baseUrl = "https://api.openai.com/v1",
                    model = "gpt-4o",
                    hasApiKey = true,
                )
                "config/connect" -> sampleConfigSnapshot(
                    providerId = params["providerId"]?.jsonPrimitive?.content ?: "openai",
                    baseUrl = params["baseUrl"]?.jsonPrimitive?.content ?: "https://api.openai.com/v1",
                    model = params["model"]?.jsonPrimitive?.content ?: "gpt-4o",
                    hasApiKey = true,
                )
                "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                else -> JsonObject(emptyMap())
            }
        },
    )

    private class StoreFlowHarness(dispatcher: CoroutineDispatcher) {
        val s1 = sampleSessionSummary("session-1", title = "Trip to Kyoto")
        val s2 = sampleSessionSummary("session-2", title = "Weekly Groceries")
        val called = mutableListOf<String>()
        val samplePng = byteArrayOf(1, 2, 3, 4)
        var pageReads: Int = 0

        val transport = FixtureTransport(dispatcher = dispatcher, onRequest = ::handleRequest)
        val prefs = AppPreferences(InMemoryPreferencesStorage())
        val deviceBridge = FakeDeviceCapabilitiesBridge()
        val store = BothyStore(
            transportFactory = { transport },
            deviceBridge = deviceBridge,
            preferences = prefs,
            deltaFlushIntervalMs = 32L,
            dispatcher = dispatcher,
        )

        private fun handleRequest(method: String, params: JsonObject): JsonObject {
            called += method
            return when (method) {
                "initialize" -> sampleInitializeResult()
                "config/get" -> sampleConfigSnapshot(model = "deepseek-chat")
                "session/list" -> buildJsonObject { put("items", JsonArray(listOf(s1, s2))) }
                "session/read" -> readSessionFixture(params["sessionId"]?.jsonPrimitive?.content ?: "session-1")
                "session/subscribe" -> buildJsonObject { put("cursorSeq", 1) }
                "services/list" -> buildJsonObject { put("services", JsonArray(emptyList())) }
                "memory/read" -> buildJsonObject { put("enabled", true); put("memories", JsonArray(emptyList())) }
                "memory/write" -> buildJsonObject { put("saved", true); put("created", true) }
                "pages/read" -> {
                    pageReads++
                    buildJsonObject { put("html", "<h1>Kyoto</h1>") }
                }
                "pictures/read" -> buildJsonObject { put("base64", Base64.encode(samplePng)); put("mediaType", "image/png") }
                "data/clear" -> buildJsonObject { put("cleared", true) }
                else -> JsonObject(emptyMap())
            }
        }

        private fun readSessionFixture(sid: String): JsonObject = sampleSessionRead(
            summary = if (sid == "session-2") s2 else s1,
            items = listOf(
                sampleSessionItem(
                    itemId = "$sid-u1",
                    kind = "USER_MESSAGE",
                    text = if (sid == "session-2") "Buy milk" else "Plan Kyoto",
                ),
            ),
        )
    }
}
