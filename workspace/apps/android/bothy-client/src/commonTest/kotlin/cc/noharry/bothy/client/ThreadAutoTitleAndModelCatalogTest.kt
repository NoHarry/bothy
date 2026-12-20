@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.InMemoryPreferencesStorage
import cc.noharry.bothy.client.state.deriveAutoThreadTitle
import cc.noharry.bothy.client.state.isDefaultUntitledThreadTitle
import cc.noharry.bothy.client.state.persistProviderModelMeta
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class ThreadAutoTitleAndModelCatalogTest {
    @Test
    fun defaultUntitledTitleMatcherRecognizesPlaceholdersCaseInsensitively() {
        assertTrue(isDefaultUntitledThreadTitle(null))
        assertTrue(isDefaultUntitledThreadTitle(""))
        assertTrue(isDefaultUntitledThreadTitle("   "))
        assertTrue(isDefaultUntitledThreadTitle("New Chat"))
        assertTrue(isDefaultUntitledThreadTitle("new chat"))
        assertTrue(isDefaultUntitledThreadTitle("UNTITLED"))
        assertTrue(isDefaultUntitledThreadTitle("新对话"))
        assertTrue(isDefaultUntitledThreadTitle("未命名"))
        assertTrue(isDefaultUntitledThreadTitle("New Conversation"))
        assertFalse(isDefaultUntitledThreadTitle("Fix sidebar layout"))
        assertFalse(isDefaultUntitledThreadTitle("性能优化分析"))
    }

    @Test
    fun deriveAutoThreadTitleHandlesChineseEnglishMentionsAndMarkdown() {
        assertEquals("修复侧边栏层级问题", deriveAutoThreadTitle("@src/Sidebar.kt 修复侧边栏层级问题"))
        assertEquals(
            "Fix sidebar spacing",
            deriveAutoThreadTitle("@src/a.kt @docs/b.md\n## Fix sidebar spacing"),
        )
        assertEquals(
            "Investigate memory leak",
            deriveAutoThreadTitle("- [ ] Investigate memory leak\n"),
        )
        assertEquals(
            "fun hello() = 42",
            deriveAutoThreadTitle("```kotlin\nfun hello() = 42\n```"),
        )
        assertEquals("", deriveAutoThreadTitle("@only/file.kt   \n```kotlin\n```"))
        assertEquals("Explain @src/App.kt flow", deriveAutoThreadTitle("Explain @src/App.kt flow"))

        val longZh = deriveAutoThreadTitle("请帮我把桌面端侧边栏的工作区树和模型设置弹窗全部重构成前沿风格")
        assertTrue(longZh.endsWith("…"))
        assertTrue(longZh.length <= 24)

        val longEn = deriveAutoThreadTitle("Refactor desktop sidebar workspace hierarchy layout and scrollbars")
        assertTrue(longEn.endsWith("…"))
        assertTrue(longEn.length <= 38)
        assertEquals("Refactor desktop sidebar workspace…", longEn)

        val exactEn = "12345678901234567890123456789012345678"
        assertEquals(exactEn, deriveAutoThreadTitle(exactEn))
    }

    @Test
    fun sendMessageAutoTitlesUntitledSessionImmediatelyAndSyncsMetadata() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = AutoTitleHarness(dispatcher, initialTitle = "新对话", initialItems = emptyList())
        harness.store.connect()
        advanceUntilIdle()

        assertTrue(harness.store.sendMessage("@src/App.kt 请帮我重构侧边栏"))
        assertEquals(
            "请帮我重构侧边栏",
            harness.store.currentState.sessions.first { it.sessionId == "s-1" }.title,
        )
        advanceUntilIdle()
        assertEquals(listOf("s-1" to "请帮我重构侧边栏"), harness.metadataUpdates)
        assertEquals(listOf(false), harness.metadataUserSetFlags)
        harness.store.close()
    }

    @Test
    fun sendMessageAutoTitlesNewSessionCreatedOnDemand() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = AutoTitleHarness(dispatcher, initialTitle = "", initialItems = emptyList(), startEmpty = true)
        harness.store.connect()
        advanceUntilIdle()

        assertTrue(harness.store.sendMessage("# Implement model catalog editor"))
        assertEquals(
            "Implement model catalog editor",
            harness.store.currentState.sessions.first { it.sessionId == "s-created" }.title,
        )
        advanceUntilIdle()
        assertEquals(listOf("s-created" to "Implement model catalog editor"), harness.metadataUpdates)
        assertEquals(listOf(false), harness.metadataUserSetFlags)
        harness.store.close()
    }

    @Test
    fun focusAndRefreshSelfHealExistingUntitledThreadWithUserMessage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val legacyItems = listOf(
            sampleSessionItem("u-1", kind = "USER_MESSAGE", text = "@README.md 帮我排查表格错位原因"),
        )
        val harness = AutoTitleHarness(dispatcher, initialTitle = "新对话", initialItems = legacyItems)
        harness.store.connect()
        advanceUntilIdle()

        assertEquals(
            "帮我排查表格错位原因",
            harness.store.currentState.sessions.first { it.sessionId == "s-1" }.title,
        )
        assertEquals(listOf("s-1" to "帮我排查表格错位原因"), harness.metadataUpdates)

        harness.addSession(
            id = "s-2",
            title = "Untitled",
            items = listOf(sampleSessionItem("u-2", kind = "USER_MESSAGE", text = "Add unit tests for catalog")),
        )
        assertTrue(harness.store.selectThread("s-2"))
        advanceUntilIdle()
        assertEquals(
            "Add unit tests for catalog",
            harness.store.currentState.sessions.first { it.sessionId == "s-2" }.title,
        )
        assertEquals("s-2" to "Add unit tests for catalog", harness.metadataUpdates.last())

        harness.addSession("s-3", title = "New chat", items = emptyList())
        assertTrue(harness.store.selectThread("s-3"))
        advanceUntilIdle()
        harness.setSessionItems(
            "s-3",
            listOf(sampleSessionItem("u-3", kind = "USER_MESSAGE", text = "Refresh heals untitled chat")),
        )
        assertTrue(harness.store.refreshActiveThread())
        advanceUntilIdle()
        assertEquals(
            "Refresh heals untitled chat",
            harness.store.currentState.sessions.first { it.sessionId == "s-3" }.title,
        )
        assertEquals("s-3" to "Refresh heals untitled chat", harness.metadataUpdates.last())
        harness.store.close()
    }

    @Test
    fun sendMessageDoesNotOverwriteExistingCustomTitle() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = AutoTitleHarness(dispatcher, initialTitle = "Custom Thread", initialItems = emptyList())
        harness.store.connect()
        advanceUntilIdle()

        assertTrue(harness.store.sendMessage("Follow-up prompt"))
        advanceUntilIdle()
        assertEquals("Custom Thread", harness.store.currentState.sessions.first { it.sessionId == "s-1" }.title)
        assertTrue(harness.metadataUpdates.isEmpty())
        harness.store.close()
    }

    @Test
    fun appPreferencesPersistsProviderModelCatalogsAcrossReload() = runTest {
        val storage = InMemoryPreferencesStorage()
        val prefs = AppPreferences(storage)

        prefs.setProviderModelCatalog(
            "openai",
            listOf(
                ConfiguredModelMeta("gpt-4o", enabled = true, contextWindow = 128_000, supportsImages = true),
                ConfiguredModelMeta("o3", enabled = false, contextWindow = 200_000, supportsReasoning = true),
            ),
        )
        prefs.upsertProviderModel(
            "openai",
            ConfiguredModelMeta("gpt-4o", enabled = true, contextWindow = 256_000, supportsImages = true),
        )
        prefs.setProviderModelEnabled("openai", "o3", enabled = true)
        prefs.upsertProviderModel("deepseek", ConfiguredModelMeta("deepseek-reasoner", supportsReasoning = true))

        val reloaded = AppPreferences(storage).apply { load() }
        val openai = reloaded.providerModelCatalogs["openai"].orEmpty()
        assertEquals(listOf("gpt-4o", "o3"), openai.map { it.id })
        assertEquals(256_000, openai[0].contextWindow)
        assertEquals(true, openai[0].supportsImages)
        assertTrue(openai[1].enabled)
        assertEquals(true, openai[1].supportsReasoning)
        assertEquals(listOf("deepseek-reasoner"), reloaded.providerModelCatalogs["deepseek"]?.map { it.id })

        reloaded.removeProviderModel("deepseek", "deepseek-reasoner")
        val afterRemove = AppPreferences(storage).apply { load() }
        assertNull(afterRemove.providerModelCatalogs["deepseek"])
    }

    @Test
    fun enabledComposerModelsFiltersEnabledCatalogAndFallsBackWhenUnconfigured() {
        val state = BothyState(
            config = ConfigSnapshotDto(revision = 1L, providerId = "openai", model = "o3"),
            fetchedModelsByProvider = mapOf("openai" to listOf("gpt-4o", "gpt-4o-mini", "o3")),
        )
        val fallback = state.enabledComposerModels(AppPreferencesSnapshot())
        assertEquals(listOf("o3", "gpt-4o", "gpt-4o-mini"), fallback.map { it.id })
        assertTrue(fallback.all { it.enabled })

        val prefs = AppPreferencesSnapshot(
            providerModelCatalogs = mapOf(
                "openai" to listOf(
                    ConfiguredModelMeta("gpt-4o", enabled = true, contextWindow = 128_000, supportsImages = true),
                    ConfiguredModelMeta("gpt-4o-mini", enabled = false),
                    ConfiguredModelMeta("o3", enabled = false, supportsReasoning = true),
                ),
            ),
        )
        val filtered = state.enabledComposerModels(prefs)
        assertEquals(listOf("o3", "gpt-4o"), filtered.map { it.id })
        assertEquals(true, filtered.first { it.id == "o3" }.supportsReasoning)
        assertEquals(128_000, filtered.first { it.id == "gpt-4o" }.contextWindow)
        assertFalse(filtered.any { it.id == "gpt-4o-mini" })
    }

    @Test
    fun persistProviderModelMetaSucceedsLocallyEvenWhenServerRejectsModelSettingsSave() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var saveCalls = 0
        val prefs = AppPreferences(InMemoryPreferencesStorage())
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, _ ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot(providerId = "openai", model = "gpt-4o")
                    "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                    "modelSettings/save" -> {
                        saveCalls++
                        FixtureRpcError(JsonRpcErrorCodes.METHOD_NOT_FOUND, "Method not found")
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(
            transportFactory = { transport },
            preferences = prefs,
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()

        val meta = ConfiguredModelMeta("gpt-4o", enabled = true, contextWindow = 128_000, supportsImages = true)
        assertTrue(store.persistProviderModelMeta("openai", meta))
        assertEquals(1, saveCalls)
        assertEquals(false, store.currentState.modelSettingsSupported)
        assertNull(store.lastActionError)
        assertEquals(listOf(meta), prefs.providerModelCatalogs["openai"])

        val meta2 = meta.copy(contextWindow = 200_000, supportsReasoning = true)
        assertTrue(store.persistProviderModelMeta("openai", meta2))
        assertEquals(1, saveCalls)
        assertEquals(listOf(meta2), prefs.providerModelCatalogs["openai"])
        store.close()
    }

    @Test
    fun persistProviderModelMetaSyncsRemotelyWhenSupported() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var saveCalls = 0
        val prefs = AppPreferences(InMemoryPreferencesStorage())
        val transport = FixtureTransport(
            dispatcher = dispatcher,
            onRequest = { method, _ ->
                when (method) {
                    "initialize" -> sampleInitializeResult()
                    "config/get" -> sampleConfigSnapshot(providerId = "openai", model = "gpt-4o")
                    "session/list" -> buildJsonObject { put("items", JsonArray(emptyList())) }
                    "modelSettings/save" -> {
                        saveCalls++
                        JsonObject(emptyMap())
                    }
                    else -> JsonObject(emptyMap())
                }
            },
        )
        val store = BothyStore(
            transportFactory = { transport },
            preferences = prefs,
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )
        store.connect()
        advanceUntilIdle()

        val meta = ConfiguredModelMeta("gpt-4o", enabled = true, contextWindow = 128_000, supportsImages = false)
        assertTrue(store.persistProviderModelMeta("openai", meta))
        assertEquals(1, saveCalls)
        assertEquals(true, store.currentState.modelSettingsSupported)
        assertEquals(128_000L, store.currentState.modelSettingsCache["openai:gpt-4o"]?.windowOverride)
        assertEquals(false, store.currentState.modelSettingsCache["openai:gpt-4o"]?.imageInput)
        assertEquals(listOf(meta), prefs.providerModelCatalogs["openai"])
        store.close()
    }

    private class AutoTitleHarness(
        dispatcher: CoroutineDispatcher,
        initialTitle: String,
        initialItems: List<JsonObject>,
        startEmpty: Boolean = false,
    ) {
        private val sessions = linkedMapOf<String, JsonObject>()
        private val itemsBySession = linkedMapOf<String, List<JsonObject>>()

        val metadataUpdates = mutableListOf<Pair<String, String>>()
        val metadataUserSetFlags = mutableListOf<Boolean>()

        init {
            if (!startEmpty) {
                sessions["s-1"] = sampleSessionSummary("s-1", title = initialTitle)
                itemsBySession["s-1"] = initialItems
            }
        }

        val transport = FixtureTransport(dispatcher = dispatcher, onRequest = ::handleRequest)
        val store = BothyStore(
            transportFactory = { transport },
            deltaFlushIntervalMs = 0L,
            dispatcher = dispatcher,
        )

        fun addSession(id: String, title: String, items: List<JsonObject>) {
            sessions[id] = sampleSessionSummary(id, title = title)
            itemsBySession[id] = items
        }

        fun setSessionItems(id: String, items: List<JsonObject>) {
            itemsBySession[id] = items
        }

        private fun handleRequest(method: String, params: JsonObject): JsonObject = when (method) {
            "initialize" -> sampleInitializeResult()
            "config/get" -> sampleConfigSnapshot()
            "session/list" -> buildJsonObject { put("items", JsonArray(sessions.values.toList())) }
            "session/create" -> handleCreate()
            "session/read" -> handleRead(params["sessionId"]?.jsonPrimitive?.content.orEmpty())
            "session/subscribe" -> buildJsonObject { put("cursorSeq", 1L) }
            "session/updateMetadata" -> handleUpdateMetadata(params)
            "turn/start" -> buildJsonObject { put("turnId", "turn-1"); put("sessionId", params["sessionId"]?.jsonPrimitive?.content.orEmpty()) }
            else -> JsonObject(emptyMap())
        }

        private fun handleCreate(): JsonObject {
            val created = sampleSessionSummary("s-created", title = "")
            sessions["s-created"] = created
            itemsBySession["s-created"] = emptyList()
            return created
        }

        private fun handleRead(sid: String): JsonObject = sampleSessionRead(
            summary = sessions[sid] ?: sampleSessionSummary(sid, title = ""),
            items = itemsBySession[sid].orEmpty(),
        )

        private fun handleUpdateMetadata(params: JsonObject): JsonObject {
            val sid = params["sessionId"]?.jsonPrimitive?.content.orEmpty()
            val title = params["title"]?.jsonPrimitive?.content.orEmpty()
            val userSet = params["titleIsUserSet"]?.jsonPrimitive?.booleanOrNull == true
            metadataUpdates += sid to title
            metadataUserSetFlags += userSet
            val updated = sampleSessionSummary(sid, title = title)
            sessions[sid] = updated
            return updated
        }
    }
}
