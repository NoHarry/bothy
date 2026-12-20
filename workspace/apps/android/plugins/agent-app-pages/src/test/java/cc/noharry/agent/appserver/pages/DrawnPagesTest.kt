package cc.noharry.agent.appserver.pages

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.spi.ToolCallContext
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DrawnPagesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        deleteDrawnPages(app, null)
    }

    @Test
    fun savesReadsDeletesAndRejectsExternalNetworkLoads() = runBlocking {
        val html = "<html><body><h1>Plan</h1></body></html>"
        val ref = saveDrawnPage(app, "session-1", html)
        assertEquals(html, readDrawnPage(app, ref))
        assertNull(readDrawnPage(app, "../secret.html"))
        assertTrue(deleteDrawnPages(app, "session-1"))
        assertNull(readDrawnPage(app, ref))

        assertNotNull(pageProblem("Bad", "<script src=\"https://evil.test/x.js\"></script>"))
        assertNull(pageProblem("Good", "<div>Inline OK</div>"))

        val provider = PageToolProvider(context = app, onScreen = { false }, cards = { false })
        val blocked = provider.callTool("show_html", """{"title":"T","html":"<p>x</p>"}""", ToolCallContext("s1", "r1", "t1"))
        assertFalse(blocked.success)
    }

    @Test
    fun rollsBackCachedDiskPageWhenLogCommitFails() = runBlocking {
        var savedRef: String? = null
        val provider = PageToolProvider(
            context = app,
            onScreen = { true },
            cards = { false },
            onSaved = { _, ref, _, _ ->
                savedRef = ref
                throw PageCommitException("simulated commit failure")
            },
        )
        val res = provider.callTool("show_html", """{"title":"T","html":"<p>rollback</p>"}""", ToolCallContext("s-rb", "r1", "t1"))
        assertFalse(res.success)
        assertEquals("PAGE_NOT_SAVED", res.trace?.validationCode)
        assertNotNull(savedRef)
        assertNull(readDrawnPage(app, savedRef!!))
    }
}
