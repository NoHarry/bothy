package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UiWidgetsTest {
    @After
    fun clear() {
        OfferStore.clear()
    }

    @Test
    fun showCardAndSliderControlsRecordValidatedWidgets() = runBlocking {
        val backend = object : ToolProvider {
            override val providerId: String = "cabin"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("set_volume", "Volume", """{"type":"object","required":["level"],"properties":{"level":{"type":"integer","minimum":0,"maximum":100}}}"""),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = ToolCallResult(true, "{}")
        }
        val provider = OfferToolProvider(BindableTools(listOf(backend)))
        val cardRes = provider.callTool(
            SHOW_CARD_TOOL,
            """{"title":"Cabin","subtitle":"Ready","fields":[{"label":"Temp","value":"22C"}]}""",
            ToolCallContext("s1", "r1", "t1"),
        )
        assertTrue(cardRes.success)
        val sliderRes = provider.callTool(
            OFFER_SLIDER_TOOL,
            """{"label":"Volume","tool":"set_volume","param":"level","min":0,"max":100,"value":40}""",
            ToolCallContext("s1", "r1", "t1"),
        )
        assertTrue(sliderRes.success)
        val offer = OfferStore.latest("s1")!!
        assertEquals(1, offer.cards.size)
        assertEquals(1, offer.controls.size)
    }
}
