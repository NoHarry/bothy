package cc.noharry.bothy.desktop.gui.settings

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceEndpointView
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.settings.SettingsRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopModelCatalogLogicTest {

    @Test
    fun parseContextWindowInputHandlesSuffixesIntegersAndInvalidInputs() {
        assertEquals(128_000, parseContextWindowInput("128k"))
        assertEquals(128_000, parseContextWindowInput(" 128K "))
        assertEquals(200_000, parseContextWindowInput("200k"))
        assertEquals(1_000_000, parseContextWindowInput("1m"))
        assertEquals(1_000_000, parseContextWindowInput("1M"))
        assertEquals(1_500_000, parseContextWindowInput("1.5m"))
        assertEquals(200_000, parseContextWindowInput("200000"))
        assertEquals(200_000, parseContextWindowInput("200,000"))
        assertEquals(131_072, parseContextWindowInput("131072"))

        assertNull(parseContextWindowInput(""))
        assertNull(parseContextWindowInput("   "))
        assertNull(parseContextWindowInput("0"))
        assertNull(parseContextWindowInput("-128k"))
        assertNull(parseContextWindowInput("abc"))
        assertNull(parseContextWindowInput("128g"))
        assertNull(parseContextWindowInput("12.5"))
        assertNull(parseContextWindowInput("9999999999999"))
    }

    @Test
    fun formatContextWindowShortRoundTripsCleanly() {
        assertEquals("", formatContextWindowShort(null))
        assertEquals("", formatContextWindowShort(0))
        assertEquals("", formatContextWindowShort(-100))
        assertEquals("128k", formatContextWindowShort(128_000))
        assertEquals("200k", formatContextWindowShort(200_000))
        assertEquals("1m", formatContextWindowShort(1_000_000))
        assertEquals("1.5m", formatContextWindowShort(1_500_000))
        assertEquals("131072", formatContextWindowShort(131_072))

        val samples = listOf(32_000, 128_000, 131_072, 200_000, 1_000_000, 1_500_000, 2_000_000)
        samples.forEach { tokens ->
            assertEquals(tokens, parseContextWindowInput(formatContextWindowShort(tokens)))
        }
    }

    @Test
    fun mergeFetchedProviderModelsPreservesExistingFlagsAndCustomCapabilities() {
        val existing = listOf(
            ConfiguredModelMeta(
                id = "deepseek-chat",
                enabled = false,
                contextWindow = 128_000,
                supportsImages = true,
                supportsReasoning = false,
            ),
            ConfiguredModelMeta(
                id = "deepseek-reasoner",
                enabled = true,
                contextWindow = 200_000,
                supportsImages = false,
                supportsReasoning = true,
            ),
        )
        val merged = mergeFetchedProviderModels(
            existing = existing,
            fetchedIds = listOf(" deepseek-chat ", "deepseek-v4", "", "deepseek-reasoner", "deepseek-v4"),
            defaultEnabledForNew = true,
        )
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner", "deepseek-v4"), merged.map { it.id })
        assertFalse(merged[0].enabled)
        assertEquals(128_000, merged[0].contextWindow)
        assertEquals(true, merged[0].supportsImages)
        assertEquals(false, merged[0].supportsReasoning)
        assertTrue(merged[1].enabled)
        assertEquals(200_000, merged[1].contextWindow)
        assertEquals(true, merged[1].supportsReasoning)
        assertTrue(merged[2].enabled)
        assertNull(merged[2].contextWindow)
    }

    @Test
    fun catalogMutationsAndFilteringPreserveOrderAndScope() {
        val seeded = resolveProviderModelCatalog(emptyList(), listOf("gpt-5", "gpt-5-mini", "gpt-5"))
        assertEquals(listOf("gpt-5", "gpt-5-mini"), seeded.map { it.id })
        assertTrue(seeded.all { it.enabled })

        val toggled = toggleModelInCatalog(seeded, "gpt-5-mini", false)
        assertTrue(toggled.first { it.id == "gpt-5" }.enabled)
        assertFalse(toggled.first { it.id == "gpt-5-mini" }.enabled)

        val visibleOnly = filterCatalogModels(toggled, "mini")
        assertEquals(listOf("gpt-5-mini"), visibleOnly.map { it.id })

        val batchEnabled = setVisibleModelsEnabled(toggled, setOf("gpt-5-mini"), true)
        assertTrue(batchEnabled.all { it.enabled })

        val upserted = upsertModelInCatalog(
            batchEnabled,
            ConfiguredModelMeta(id = "gpt-5", enabled = true, contextWindow = 1_000_000, supportsImages = true),
        )
        assertEquals(1_000_000, upserted.first { it.id == "gpt-5" }.contextWindow)
        assertEquals(listOf("gpt-5", "gpt-5-mini"), upserted.map { it.id })

        val removed = removeModelFromCatalog(upserted, "gpt-5-mini")
        assertEquals(listOf("gpt-5"), removed.map { it.id })
    }

    @Test
    fun settingsRouteMapsCleanlyToDesktopSettingsSectionsAndSearchFilters() {
        assertEquals(DesktopSettingsSection.GENERAL, SettingsRoute.Home.toDesktopSettingsSection())
        assertEquals(DesktopSettingsSection.GENERAL, SettingsRoute.AppearanceLanguage.toDesktopSettingsSection())
        assertEquals(DesktopSettingsSection.GENERAL, SettingsRoute.DeviceControl.toDesktopSettingsSection())
        assertEquals(DesktopSettingsSection.MODELS, SettingsRoute.Models.toDesktopSettingsSection())
        assertEquals(DesktopSettingsSection.TOOLS_MCP, SettingsRoute.ToolsMcpSkills.toDesktopSettingsSection())
        assertEquals(DesktopSettingsSection.MEMORY, SettingsRoute.Memory.toDesktopSettingsSection())
        assertEquals(DesktopSettingsSection.USAGE_DATA, SettingsRoute.UsageData.toDesktopSettingsSection())

        assertEquals(DesktopSettingsSection.entries, filterDesktopSettingsSections(""))
        assertEquals(listOf(DesktopSettingsSection.MODELS), filterDesktopSettingsSections("vision"))
        assertEquals(listOf(DesktopSettingsSection.MODELS), filterDesktopSettingsSections("上下文"))
        assertEquals(listOf(DesktopSettingsSection.SHORTCUTS), filterDesktopSettingsSections("快捷键"))
        assertTrue(DesktopSettingsSection.GENERAL in filterDesktopSettingsSections("tcp"))
    }

    @Test
    fun providerSummariesAndValidationEnforceProtocolAndSecurityBoundaries() {
        val state = BothyState(
            config = ConfigSnapshotDto(
                revision = 1L,
                providerId = "deepseek",
                baseUrl = "https://api.deepseek.com/v1",
                wire = "chat_completions",
                model = "deepseek-chat",
                hasApiKey = true,
            ),
            services = listOf(
                ServiceView(
                    id = "deepseek",
                    label = "DeepSeek",
                    endpoints = listOf(ServiceEndpointView(ProviderEndpoint.CHAT_COMPLETIONS, "https://api.deepseek.com/v1")),
                    models = listOf("deepseek-chat", "deepseek-reasoner"),
                ),
            ),
        )
        val summaries = buildDesktopProviderSummaries(state, emptyMap())
        assertEquals(1, summaries.size)
        assertEquals("DeepSeek", summaries[0].displayName)
        assertEquals(2, summaries[0].enabledCount)
        assertEquals("Chat Completions", protocolDisplayName(ProviderEndpoint.CHAT_COMPLETIONS))
        assertEquals("OpenAI Responses", protocolDisplayName(ProviderEndpoint.RESPONSES))
        assertEquals("Anthropic Messages", protocolDisplayName(ProviderEndpoint.MESSAGES))

        assertTrue(
            requiresFreshDesktopApiKey(
                isCreate = false,
                openedHasApiKey = true,
                openedProvider = ModelProvider.OPENAI,
                openedBaseUrl = "https://api.deepseek.com/v1",
                currentProvider = ModelProvider.OPENAI,
                currentBaseUrl = "https://other.example.com/v1",
            ),
        )
        assertNotNull(validateDesktopTcpTarget("", "8080", isZh = false).second)
        assertNotNull(validateDesktopTcpTarget("127.0.0.1", "99999", isZh = false).second)
        assertEquals("127.0.0.1" to 9090, validateDesktopTcpTarget(" 127.0.0.1 ", "9090", isZh = false).first)
        assertFalse(hasDesktopTransportChanged(AppPreferencesSnapshot(), TransportKind.EMBEDDED, "127.0.0.1", 8080))
        assertTrue(hasDesktopTransportChanged(AppPreferencesSnapshot(), TransportKind.TCP, "127.0.0.1", 8080))
    }

    @Test
    fun customRelayUnderGenericOpenAiKeyDisplaysEndpointHostInsteadOfOpenAi() {
        val services = listOf(
            ServiceView(
                id = "openai",
                label = "OpenAI",
                endpoints = listOf(ServiceEndpointView(ProviderEndpoint.RESPONSES, "https://api.openai.com/v1")),
                models = listOf("gpt-5"),
            ),
        )
        assertTrue(isShadowedGenericProvider("openai", "https://api.noharry.cc/v1"))
        assertFalse(isShadowedGenericProvider("openai", "https://api.openai.com/v1"))
        assertEquals(
            "api.noharry.cc",
            resolveProviderDisplayName("openai", "openai", services, "https://api.noharry.cc/v1"),
        )
        assertEquals(
            "OpenAI",
            resolveProviderDisplayName("openai", "openai", services, "https://api.openai.com/v1"),
        )
    }
}
