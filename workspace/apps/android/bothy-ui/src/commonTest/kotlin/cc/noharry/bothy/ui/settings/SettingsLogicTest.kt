package cc.noharry.bothy.ui.settings

import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ModelPrice
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.PriceBook
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.client.transport.DeviceStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsLogicTest {

    @Test
    fun visibleCategoriesRespectsDeviceAndMemoryFlags() {
        val base = BothyState()
        assertEquals(
            listOf(
                SettingsRoute.Models,
                SettingsRoute.ToolsMcpSkills,
                SettingsRoute.UsageData,
                SettingsRoute.AppearanceLanguage,
            ),
            visibleSettingsCategories(base),
        )

        val full = BothyState(
            features = setOf(ServerFeatures.MEMORY, ServerFeatures.ANDROID_USE),
            deviceStatus = DeviceStatus(platform = "android", androidUseSupported = true),
        )
        assertEquals(
            listOf(
                SettingsRoute.Models,
                SettingsRoute.DeviceControl,
                SettingsRoute.ToolsMcpSkills,
                SettingsRoute.Memory,
                SettingsRoute.UsageData,
                SettingsRoute.AppearanceLanguage,
            ),
            visibleSettingsCategories(full),
        )
    }

    @Test
    fun compactStackPushPopAndExpandedResolution() {
        val initial = listOf(SettingsRoute.Home)
        val pushed = pushSettingsRoute(initial, SettingsRoute.Models)
        assertEquals(listOf(SettingsRoute.Home, SettingsRoute.Models), pushed)
        assertEquals(pushed, pushSettingsRoute(pushed, SettingsRoute.Models))
        assertEquals(initial, popSettingsRoute(pushed))
        assertNull(popSettingsRoute(initial))
        assertEquals(SettingsRoute.Models, resolveExpandedRoute(SettingsRoute.Home, BothyState()))
        assertEquals(SettingsRoute.UsageData, resolveExpandedRoute(SettingsRoute.UsageData, BothyState()))
    }

    @Test
    fun formatNumbersAndUsdWithoutJvmFormat() {
        assertEquals("0", formatIntWithCommas(0L))
        assertEquals("999", formatIntWithCommas(999L))
        assertEquals("1,234,567", formatIntWithCommas(1_234_567L))
        assertEquals("-42,000", formatIntWithCommas(-42_000L))
        assertEquals("$0.000", formatUsd(0.0))
        assertEquals("$0.126", formatUsd(0.1256))
        assertEquals("$12.340", formatUsd(12.34))
    }

    @Test
    fun aggregateUsageComputesTotalsCostsAndPartialFlag() {
        val data = UsageData(
            days = mapOf(
                "2026-12-17" to mapOf(
                    "gpt-5" to ModelUsage(requests = 2, inputTokens = 1_000_000, outputTokens = 500_000),
                ),
                "2026-12-18" to mapOf(
                    "gpt-5" to ModelUsage(requests = 1, inputTokens = 1_000_000, outputTokens = 0),
                    "local-free" to ModelUsage(requests = 3, inputTokens = 50_000, outputTokens = 50_000),
                ),
            ),
            prices = PriceBook(
                prices = mapOf("gpt-5" to ModelPrice(input = 2.0, output = 4.0, currency = "USD")),
            ),
        )
        val summary = aggregateUsage(data)
        assertEquals(6L, summary.total.requests)
        assertEquals(2_050_000L, summary.total.inputTokens)
        assertEquals(550_000L, summary.total.outputTokens)
        assertEquals(listOf("2026-12-18", "2026-12-17"), summary.sortedDays)
        assertEquals("gpt-5", summary.byModel.first().first)
        assertTrue(summary.hasCost)
        assertTrue(summary.hasUnpricedModels)
        assertEquals("$6.000", formatUsd(summary.totalCostUsd))
    }

    @Test
    fun credentialOriginGuardsMatchFlutterRules() {
        assertFalse(
            requiresFreshProviderApiKey(
                isCreate = false,
                openedHasApiKey = true,
                openedProvider = ModelProvider.OPENAI,
                openedBaseUrl = "https://api.openai.com/v1",
                currentProvider = ModelProvider.OPENAI,
                currentBaseUrl = "https://api.openai.com:443/v2",
            ),
        )
        assertTrue(
            requiresFreshProviderApiKey(
                isCreate = false,
                openedHasApiKey = true,
                openedProvider = ModelProvider.OPENAI,
                openedBaseUrl = "https://api.openai.com/v1",
                currentProvider = ModelProvider.OPENAI,
                currentBaseUrl = "https://evil.example.com/v1",
            ),
        )
        assertTrue(
            requiresFreshProviderApiKey(
                isCreate = false,
                openedHasApiKey = true,
                openedProvider = ModelProvider.OPENAI,
                openedBaseUrl = "https://api.openai.com/v1",
                currentProvider = ModelProvider.ANTHROPIC,
                currentBaseUrl = "https://api.openai.com/v1",
            ),
        )
        assertFalse(isMcpOriginChanged("https://mcp.example.com/rpc", "https://mcp.example.com/v2"))
        assertTrue(isMcpOriginChanged("https://mcp.example.com/rpc", "https://other.example.com/rpc"))
    }

    @Test
    fun activeModelCandidatesDeduplicatesEditorAndServiceModels() {
        val editor = ProviderEditState(
            model = "gpt-5",
            profileId = "openai",
            service = "openai",
            modelOptions = listOf("gpt-5", "gpt-5-mini"),
        )
        val services = listOf(
            ServiceView(id = "openai", label = "OpenAI", models = listOf("gpt-5-mini", "o4-mini")),
        )
        assertEquals(listOf("gpt-5", "gpt-5-mini", "o4-mini"), activeModelCandidates(editor, services))
    }

    @Test
    fun sandboxStatusVisibilityTracksDesktopAndShellCapabilities() {
        val disconnected = BothyState(deviceStatus = DeviceStatus(platform = "android"))
        assertFalse(shouldShowSandboxStatus(disconnected))

        val connectedMobile = BothyState(
            connectionPhase = ConnectionPhase.CONNECTED,
            config = ConfigSnapshotDto(revision = 1L, shellEnabled = false),
            deviceStatus = DeviceStatus(platform = "android"),
        )
        assertFalse(shouldShowSandboxStatus(connectedMobile))

        val desktopHost = BothyState(
            connectionPhase = ConnectionPhase.CONNECTED,
            workspacePath = "/Users/dev/repo",
            deviceStatus = DeviceStatus(platform = "desktop"),
        )
        assertTrue(shouldShowSandboxStatus(desktopHost))
    }

    @Test
    fun transportChangeDetectionAvoidsDuplicateReconnectOnUnchangedConfig() {
        val embedded = AppPreferencesSnapshot(
            transportKind = TransportKind.EMBEDDED,
            tcpHost = "127.0.0.1",
            tcpPort = 8765,
        )
        assertFalse(hasTransportConfigChanged(embedded, TransportKind.EMBEDDED, "127.0.0.1", 8765))
        assertTrue(hasTransportConfigChanged(embedded, TransportKind.TCP, "127.0.0.1", 8765))

        val tcp = embedded.copy(transportKind = TransportKind.TCP)
        assertFalse(hasTransportConfigChanged(tcp, TransportKind.TCP, "127.0.0.1", 8765))
        assertTrue(hasTransportConfigChanged(tcp, TransportKind.TCP, "192.168.1.5", 8765))
        assertTrue(hasTransportConfigChanged(tcp, TransportKind.TCP, "127.0.0.1", 9000))
        assertTrue(hasTransportConfigChanged(tcp, TransportKind.EMBEDDED, "127.0.0.1", 8765))
    }

    @Test
    fun modelSettingsUnsupportedDetectionMatchesCapabilityAndSentinel() {
        assertFalse(isModelSettingsUnsupported(null, null))
        assertFalse(isModelSettingsUnsupported(true, "Network timeout"))
        assertTrue(isModelSettingsUnsupported(false, null))
        assertTrue(isModelSettingsUnsupported(null, BothyStore.MODEL_SETTINGS_UNSUPPORTED_ERROR))
    }
}
