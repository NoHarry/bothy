package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MAX_MEMORIES
import cc.noharry.agent.appserver.protocol.MAX_MEMORY_CHARS
import cc.noharry.agent.appserver.protocol.MAX_PER_CATEGORY
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UserMemoryTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test
    fun bookEnforcesValidationDeduplicationCapsAndPersistence() {
        val file = File(temp.root, "user-memory/memories.json")
        val book = UserMemoryBook(file, memoryPage = "Settings -> Memory")

        assertTrue(book.remember(MemoryCategory.HOME, "   ", MemorySource.TYPED) is MemoryWrite.Refused)
        assertTrue(book.remember(MemoryCategory.HOME, "x".repeat(MAX_MEMORY_CHARS + 1), MemorySource.TYPED) is MemoryWrite.Refused)
        assertNotNull(sensitiveIn("My password is hello"))
        assertNotNull(sensitiveIn("Card 6222021234567890123"))
        assertNull(sensitiveIn("Prefer 22 degrees"))

        val first = book.remember(MemoryCategory.HOME, "Prefer 22 degrees", MemorySource.SAID, "Set 22 degrees") as MemoryWrite.Saved
        assertTrue(first.created)
        val dup = book.remember(MemoryCategory.HOME, "Prefer 22 degrees!", MemorySource.SAID) as MemoryWrite.Saved
        assertFalse(dup.created)
        assertEquals(first.memory.id, dup.memory.id)

        val reloaded = UserMemoryBook(file)
        assertEquals(1, reloaded.all().size)
        assertEquals("Prefer 22 degrees", reloaded.all().single().content)

        for (i in 2..MAX_PER_CATEGORY) {
            assertTrue(reloaded.remember(MemoryCategory.HOME, "Home rule $i", MemorySource.TYPED) is MemoryWrite.Saved)
        }
        val cap = reloaded.remember(MemoryCategory.HOME, "Overflow rule", MemorySource.TYPED) as MemoryWrite.Refused
        assertTrue(cap.why is MemoryRefusal.CategoryFull)
        assertTrue(reloaded.all().size <= MAX_MEMORIES)
        assertTrue(reloaded.clear())
        assertTrue(reloaded.all().isEmpty())
    }
}
