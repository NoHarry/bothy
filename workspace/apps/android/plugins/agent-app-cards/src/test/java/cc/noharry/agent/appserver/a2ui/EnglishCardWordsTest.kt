package cc.noharry.agent.appserver.a2ui

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishCardWordsTest {
    private val original: Locale = Locale.getDefault()

    @After
    fun restore() {
        Locale.setDefault(original)
    }

    @Test
    fun cardTextFollowsActiveLocale() {
        Locale.setDefault(Locale.US)
        assertTrue(cardText("中文", "English") == "English")
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
        assertTrue(cardText("中文", "English") == "中文")
    }
}
