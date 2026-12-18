package cc.noharry.agent.appserver.pages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PageLogRestoreTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        deleteDrawnPages(app, null)
    }

    @Test
    fun restoresMissingCacheFromPageLogAndRespectsDeleteTokens() = runBlocking {
        val log = PageLog(app, bridge = null)
        val html = "<html><body>Restored</body></html>"
        val ref = saveDrawnPage(app, "s-restore", html)
        log.record("s-restore", ref, "Title", html)
        assertTrue(File(app.filesDir, ref).delete())
        assertNull(readDrawnPage(app, ref))

        assertEquals(html, log.read(ref))
        assertEquals(html, readDrawnPage(app, ref))

        val staleToken = pageCacheToken(app, "s-restore")
        assertTrue(deleteDrawnPages(app, "s-restore"))
        assertEquals(false, restoreDrawnPage(File(app.filesDir, ref), html, staleToken))
    }
}
