package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MAX_MEMORY_CHARS
import cc.noharry.agent.appserver.protocol.MAX_PER_CATEGORY
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolCallContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MemoryKmpTest {
    @Test
    fun memoryBookCoreEnforcesValidationDeduplicationCapsAndCodecRoundTrip() {
        val book = MemoryBookCore(memoryPage = "Settings -> Memory")
        assertTrue(book.remember(MemoryCategory.HOME, "   ", MemorySource.TYPED) is MemoryWrite.Refused)
        assertTrue(book.remember(MemoryCategory.HOME, "x".repeat(MAX_MEMORY_CHARS + 1), MemorySource.TYPED) is MemoryWrite.Refused)
        assertNotNull(sensitiveIn("My password is hello"))
        assertNotNull(sensitiveIn("Card 6222021234567890123"))
        assertNull(sensitiveIn("Prefer concise replies"))

        val first = book.remember(MemoryCategory.HOME, "Prefer 22C", MemorySource.SAID, "Keep 22C") as MemoryWrite.Saved
        assertTrue(first.created)
        val dup = book.remember(MemoryCategory.HOME, "Prefer 22C!", MemorySource.SAID) as MemoryWrite.Saved
        assertFalse(dup.created)
        assertEquals(first.memory.id, dup.memory.id)

        val decoded = decodeMemories(encodeMemories(book.all()))
        assertEquals(book.all(), decoded)

        for (i in 2..MAX_PER_CATEGORY) {
            assertTrue(book.remember(MemoryCategory.HOME, "Rule $i", MemorySource.TYPED) is MemoryWrite.Saved)
        }
        val cap = book.remember(MemoryCategory.HOME, "Overflow", MemorySource.TYPED) as MemoryWrite.Refused
        assertTrue(cap.why is MemoryRefusal.CategoryFull)
        assertTrue(book.clear())
        assertTrue(book.all().isEmpty())
    }

    @Test
    fun toolProviderAndContextContributorWorkPureKmp() = runTest {
        val book = MemoryBookCore(memoryPage = "Settings -> Memory")
        val tool = UserMemoryToolProvider(
            enabled = { true },
            memoryPage = "Settings -> Memory",
            write = { change -> change(book) },
        )
        val ctx = ToolCallContext("s-kmp", "r1", "t1")
        val add = tool.callTool(USER_MEMORY_TOOL, """{"action":"remember","category":"identity","content":"Call me Alex"}""", ctx)
        assertTrue(add.success)
        assertTrue(matchesMemoryCue("Please remember my name"))
        assertTrue(matchesMemoryCue("记住我喜欢咖啡"))

        val contributor = UserMemoryContextContributor { book.all() }
        val contribution = assertNotNull(contributor.contribute(ContextContributionRequest(SessionId("s-kmp"), TurnId("t1"), maxChars = 4096)))
        assertTrue(contribution.systemBlocks.single().contains("Call me Alex"))

        val refused = tool.callTool(USER_MEMORY_TOOL, """{"action":"remember","category":"other","content":"my api_key is sk-123456789012"}""", ctx)
        assertFalse(refused.success)
        assertEquals(1, book.all().size)
    }
}
