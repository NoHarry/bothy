package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ToolCallContext
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MemoryToolFactsTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test
    fun toolProviderWritesUpdatesForgetsAndContextContributesProfile() = runBlocking {
        val book = UserMemoryBook(File(temp.root, "memories.json"), memoryPage = "Settings -> Memory")
        val tool = UserMemoryToolProvider(enabled = { true }, memoryPage = "Settings -> Memory", write = { change -> change(book) })
        val ctx = ToolCallContext("s1", "r1", "t1")

        val add = tool.callTool(USER_MEMORY_TOOL, """{"action":"remember","category":"home","content":"AC at 23C"}""", ctx)
        assertTrue(add.success)
        val id = book.all().single().id

        val contributor = UserMemoryContextContributor { book.all() }
        val contrib = contributor.contribute(ContextContributionRequest(SessionId("s1"), TurnId("t1"), maxChars = 4096))
        assertNotNull(contrib)
        assertTrue(contrib!!.systemBlocks.single().contains("AC at 23C"))

        val upd = tool.callTool(USER_MEMORY_TOOL, """{"action":"update","id":"$id","content":"AC at 22C"}""", ctx)
        assertTrue(upd.success)
        assertEquals("AC at 22C", book.all().single().content)

        val del = tool.callTool(USER_MEMORY_TOOL, """{"action":"forget","id":"$id"}""", ctx)
        assertTrue(del.success)
        assertNull(contributor.contribute(ContextContributionRequest(SessionId("s1"), TurnId("t1"), maxChars = 4096)))

        val secret = tool.callTool(USER_MEMORY_TOOL, """{"action":"remember","category":"other","content":"password is abcd"}""", ctx)
        assertFalse(secret.success)
        assertEquals(0, book.all().size)
        assertTrue(book.remember(MemoryCategory.PEOPLE, "Wife is Lin", MemorySource.SAID) is MemoryWrite.Saved)
    }
}
