package cc.noharry.agent.appserver.image

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class PictureWordsTest {
    private val original: Locale = Locale.getDefault()

    @After
    fun restore() {
        Locale.setDefault(original)
    }

    @Test
    fun imageTextFollowsLocale() {
        Locale.setDefault(Locale.US)
        assertEquals("Image", imageText("图片", "Image"))
        Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
        assertEquals("图片", imageText("图片", "Image"))
    }
}
