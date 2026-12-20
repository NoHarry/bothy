package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.bothy.client.protocol.DesktopProviderItemDto
import cc.noharry.bothy.client.protocol.USER_TURN_LABEL
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.protocol.stableItemId
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.applyNotificationToState
import cc.noharry.bothy.client.state.deriveUniqueProviderId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class MultiProviderStoreTest {
    @Test
    fun deriveUniqueProviderIdAvoidsCollisionsAndHandlesChineseOrBlankLabels() {
        val existing = setOf("openai", "deepseek")

        assertEquals(
            "openai-2",
            deriveUniqueProviderId("OpenAI", "https://api.openai.com/v1", ModelProvider.OPENAI, existing),
        )
        assertEquals(
            "noharry",
            deriveUniqueProviderId("我的中转", "https://api.noharry.cc/v1", ModelProvider.OPENAI, existing),
        )
        assertEquals(
            "noharry-2",
            deriveUniqueProviderId("", "https://api.noharry.cc/v1", ModelProvider.OPENAI, existing + "noharry"),
        )
        assertEquals(
            "openai-3",
            deriveUniqueProviderId("", "http://127.0.0.1:8080/v1", ModelProvider.OPENAI, existing + "openai-2"),
        )
    }

    @Test
    fun allEnabledComposerModelsAggregatesAcrossConfiguredProviders() {
        val state = BothyState(
            config = ConfigSnapshotDto(revision = 1L, providerId = "openai", model = "gpt-5", baseUrl = "https://api.openai.com/v1"),
            configuredProviders = listOf(
                DesktopProviderItemDto(id = "openai", label = "OpenAI", baseUrl = "https://api.openai.com/v1", model = "gpt-5", active = true),
                DesktopProviderItemDto(id = "deepseek", label = "DeepSeek", baseUrl = "https://api.deepseek.com/v1", model = "deepseek-chat", active = false),
            ),
        )
        val prefs = AppPreferencesSnapshot(
            providerModelCatalogs = mapOf(
                "openai" to listOf(ConfiguredModelMeta(id = "gpt-5", enabled = true), ConfiguredModelMeta(id = "gpt-4o", enabled = false)),
                "deepseek" to listOf(ConfiguredModelMeta(id = "deepseek-chat", enabled = true), ConfiguredModelMeta(id = "deepseek-reasoner", enabled = true)),
            ),
        )
        val all = state.allEnabledComposerModels(prefs)
        assertEquals(
            listOf("openai" to "gpt-5", "deepseek" to "deepseek-chat", "deepseek" to "deepseek-reasoner"),
            all.map { it.providerId to it.model.id },
        )
    }

    @Test
    fun optimisticUserMessageDeduplicatesWhenServerItemArrives() {
        val local = UserMessageItem(
            id = stableItemId("local-user:1"),
            rawItemId = "local-user:1",
            label = USER_TURN_LABEL,
            preview = "分析下这个项目",
            fullText = "分析下这个项目",
            turnId = "t-1",
        )
        val initial = BothyState(focusedSessionId = "s-1", items = listOf(local))
        val notif = JsonRpcNotification(
            method = ServerNotifications.ITEM_COMPLETED.name,
            params = buildJsonObject {
                put("sessionId", "s-1")
                putJsonObject("item") {
                    put("itemId", "user-2")
                    put("turnId", "t-1")
                    put("kind", "user_message")
                    put("status", "COMPLETED")
                    put("text", "分析下这个项目")
                }
            },
        )
        val after = applyNotificationToState(initial, notif)
        assertEquals(1, after.items.size)
        assertEquals("user-2", after.items.first().rawItemId)
    }
}
