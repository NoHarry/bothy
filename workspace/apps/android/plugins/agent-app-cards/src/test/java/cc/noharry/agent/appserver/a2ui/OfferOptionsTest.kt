package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferOptionsTest {
    @After
    fun clear() {
        OfferStore.clear()
    }

    @Test
    fun offerOptionsBindsToolsAndResolvesOrdinalPick() = runBlocking {
        val backend = object : ToolProvider {
            override val providerId: String = "cabin"
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun listTools() = listOf(
                ToolDescriptor("set_temp", "Set cabin temperature", """{"type":"object","required":["celsius"],"properties":{"celsius":{"type":"integer"}}}"""),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext) = ToolCallResult(true, "{}")
        }
        val provider = OfferToolProvider(BindableTools(listOf(backend)))
        val res = provider.callTool(
            OFFER_OPTIONS_TOOL,
            """{"options":[{"label":"22度","tool":"set_temp","arguments":{"celsius":22}},{"label":"24度","tool":"set_temp","arguments":{"celsius":24}}]}""",
            ToolCallContext("s1", "r1", "t1"),
        )
        assertTrue(res.success)
        val offer = OfferStore.latest("s1")
        assertNotNull(offer)
        assertEquals(2, offer!!.options.size)
        val pick = resolveOfferPick("第二个", PriorTurnSummary("t1", "1. 22度\n2. 24度"), offer)
        assertNotNull(pick)
        assertEquals("24度", pick!!.label)
        assertEquals("set_temp", pick.calls.single().toolName)
    }
}
