package cc.noharry.agent.appserver.plans

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanWordsTest {
    @After
    fun restoreLanguage() {
        planModelLanguageOverride = null
    }

    @Test
    fun englishLocaleReadsNoChineseInPlanToolDescriptor() = runBlocking {
        planModelLanguageOverride = "en"
        val provider = PlanToolProvider(PlanHost(null))
        provider.listTools().forEach { tool ->
            assertNoChinese(tool.title.orEmpty())
            assertNoChinese(tool.description)
            assertNoChinese(tool.inputSchemaJson)
        }
    }

    @Test
    fun hostDescribeHookReachesPlanTool() = runBlocking {
        val host = PlanHost(null, describe = { it.copy(description = it.description + " (host)") })
        assertTrue(PlanToolProvider(host).listTools().single().description.endsWith(" (host)"))
    }

    private fun assertNoChinese(text: String) =
        assertFalse(text, text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN })
}
