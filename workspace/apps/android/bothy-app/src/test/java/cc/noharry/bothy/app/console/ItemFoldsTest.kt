package cc.noharry.bothy.app.console

import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.TranscriptRole
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemFoldsTest {
    @After
    fun clear() = ItemFolds.clearForTest()

    @Test
    fun whatThePersonOpenedComesBackWithItsThread() {
        val thinking = ConversationItem.MessageItem(id = 3, role = TranscriptRole.THINKING, content = "plan")
        ItemFolds.set("a", 3, folded = false)
        // A recreated activity's connection starts with nothing the person opened or folded.
        assertEquals(mapOf(3L to false), ItemFolds.forSession("a"))
        assertFalse(ItemFolds.isFolded("a", thinking))
        // Another thread's items keep their own.
        assertEquals(emptyMap<Long, Boolean>(), ItemFolds.forSession("b"))
        assertTrue(ItemFolds.isFolded("b", thinking))
        // What the connection holds now wins.
        assertEquals(mapOf(3L to true), ItemFolds.forSession("a", current = mapOf(3L to true)))
        assertTrue(ItemFolds.isFolded("a", thinking, current = mapOf(3L to true)))
    }
}
