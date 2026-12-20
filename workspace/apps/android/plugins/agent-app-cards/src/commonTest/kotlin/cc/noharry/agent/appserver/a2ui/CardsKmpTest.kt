package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class CardsKmpTest {
    @AfterTest
    fun tearDown() {
        OfferStore.clear()
    }

    @Test
    fun pictureUrlValidatorAllowsPublicHttpsAndRejectsLocalAndPrivateHosts() {
        assertTrue(isPublicHttpsPictureUrl("https://cdn.example.com/photo.jpg"))
        assertTrue(isPublicHttpsPictureUrl("https://8.8.8.8/img.png"))
        assertFalse(isPublicHttpsPictureUrl("http://example.com/photo.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://user:pass@example.com/photo.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://localhost/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://host.local/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://127.0.0.1/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://10.0.0.1/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://100.64.0.1/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://192.168.1.1/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://[::1]/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://[fc00::1]/a.jpg"))
        assertFalse(isPublicHttpsPictureUrl("https://[fe80::1]/a.jpg"))
    }

    @Test
    fun showCardAndOfferOptionsRunPureKmpAcrossAllTargets() = runTest {
        val backend = object : ToolProvider {
            override val providerId: String = "cabin"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("set_temp", "Set temp", """{"type":"object","required":["celsius"],"properties":{"celsius":{"type":"integer"}}}"""),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = ToolCallResult(true, "{}")
        }
        val provider = OfferToolProvider(BindableTools(listOf(backend)))
        val cardRes = provider.callTool(
            SHOW_CARD_TOOL,
            """{"title":"Weather","subtitle":"Clear","value":"24°","image":"https://cdn.example.com/sky.jpg"}""",
            ToolCallContext("s-kmp", "r1", "t1"),
        )
        assertTrue(cardRes.success)

        val optRes = provider.callTool(
            OFFER_OPTIONS_TOOL,
            """{"options":[{"label":"Cool","tool":"set_temp","arguments":{"celsius":20}},{"label":"Warm","tool":"set_temp","arguments":{"celsius":25}}]}""",
            ToolCallContext("s-kmp", "r1", "t1"),
        )
        assertTrue(optRes.success)

        val offer = assertNotNull(OfferStore.latest("s-kmp"))
        assertEquals(1, offer.cards.size)
        assertEquals(2, offer.options.size)
        val pick = assertNotNull(resolveOfferPick("first", PriorTurnSummary("t1", "1. Cool\n2. Warm"), offer))
        assertEquals("Cool", pick.label)
        assertEquals("set_temp", pick.calls.single().toolName)
    }
}
