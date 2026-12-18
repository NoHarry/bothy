package cc.noharry.agent.appserver.image

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LoggedImagesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        deleteSessionPictures(app, null)
    }

    @Test
    fun readsAndDeletesSessionPicturesSafely() {
        val dir = sessionPicturesDir(app, "s-img").apply { mkdirs() }
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val file = File(dir, "img-1.png").apply { writeBytes(pngHeader) }
        val ref = "$GENERATED_IMAGES_DIR/${dir.name}/${file.name}"
        val read = readStoredPicture(app, ref)
        assertNotNull(read.base64)
        assertEquals("image/png", read.mediaType)
        assertNull(readStoredPicture(app, "../etc/passwd").base64)
        assertTrue(deleteSessionPictures(app, "s-img"))
        assertNull(readStoredPicture(app, ref).base64)
    }
}
