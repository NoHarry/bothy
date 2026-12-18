package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.UserMemory
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryWordsTest {
    private val originalLocale: Locale = Locale.getDefault()

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    @Test
    fun profileTextFollowsLocaleAndCuesMatchBothLanguages() {
        val sample = listOf(UserMemory("m1", MemoryCategory.IDENTITY, "Call me Sam", MemorySource.SAID, null, 1L, 1L))
        Locale.setDefault(Locale.US)
        assertTrue(memoryProfileText(sample).contains("About the user"))
        assertTrue(matchesMemoryCue("Please remember my home address"))
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
        assertTrue(memoryProfileText(sample).contains("关于用户"))
        assertTrue(matchesMemoryCue("记住我喜欢听爵士"))
    }
}
