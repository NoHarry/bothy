@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.a2ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.view.BoundCall
import cc.noharry.agent.appserver.protocol.view.OfferOption
import cc.noharry.agent.appserver.protocol.view.WidgetCard
import cc.noharry.agent.appserver.runtime.PreviousExchange
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.spi.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class OffersLogTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var host: PluginHost? = null

    @After fun stop() { host?.setEnabled("cards", false); OfferStore.clear(); AppServerTesting.reset() }

    @Test fun enrichedOffersAndCheckedPicksComeBackAfterTheStoreReopens() = runBlocking {
        var log = open()
        val now = System.currentTimeMillis()
        val call = BoundCall("device", "set", "mcp__device__set", """{"value":2}""")
        val offer = log.update("owner", "offer-turn", now) { it.copy(options = listOf(OfferOption("Blue", call), OfferOption("Leave it", null)),
            cards = listOf(WidgetCard("enriched title", null, null, "host supplied words", emptyList(), emptyList()))) }
        host!!.setEnabled("cards", false); AppServerTesting.reset(); OfferStore.clear()
        log = open()
        assertEquals(offer, log.view.thread("owner").offered())
        val previous = PreviousExchange("owner", "offer-turn", "choose", "1. Blue\n2. Leave it", "COMPLETED", "SUCCESS", "conversation")
        val input = log.prepareInput("owner", "1", previous)
        assertNotNull(input)
        host!!.setEnabled("cards", false); AppServerTesting.reset(); OfferStore.clear()
        log = open()
        val restored = log.view.thread("owner")
        assertEquals("Blue", restored.pick!!.label)
        assertEquals(listOf(call), restored.pick!!.calls)
        assertEquals(input, restored.pick!!.input)
        assertEquals(offer, restored.offered())
        assertNull(log.view.thread("other").offer)
        assertNull(restored.offered(now + OFFER_TTL_MILLIS + 1))
        val changed = OffersProjection.apply(restored, SessionEvent(threadId = "owner", seq = 99, recordedAtEpochMillis = now,
            type = SessionEventType.RUN_STARTED, turnId = "later-turn", payload = SessionEventPayload.RunStarted("MODEL", 1, approvalPolicy = "ASK")))
        assertNull(changed.offered(now))
        assertEquals(changed, OffersProjection.decode(OffersProjection.encode(changed)))
    }

    private fun open(): OffersLog {
        lateinit var log: OffersLog
        val plugin = object : AppServerPlugin {
            override val id = "cards"
            override fun apply(ctx: PluginContext) { log = OffersLog(ctx.facts) }
        }
        host = PluginHost(app, listOf(plugin))
        host!!.setEnabled("cards", true); host!!.startAll()
        return log
    }
}
