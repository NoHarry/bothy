package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.appserver.protocol.view.WidgetCard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OffersLogTest {
    @After
    fun tearDown() {
        OfferStore.clear()
    }

    @Test
    fun offerStoreReplacesTurnScopedOffersAndEvictsDeletedSessions() {
        OfferStore.update("s1", "t1", 10L) { it.copy(cards = listOf(WidgetCard("First", null, null, null, emptyList(), emptyList()))) }
        OfferStore.update("s1", "t2", 20L) { it.copy(cards = listOf(WidgetCard("Second", null, null, null, emptyList(), emptyList()))) }
        assertEquals("Second", OfferStore.latest("s1")?.cards?.single()?.title)
        OfferStore.removeSession("s1")
        assertNull(OfferStore.latest("s1"))
    }
}
