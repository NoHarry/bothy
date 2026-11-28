package cc.noharry.agent.appserver.image

import android.app.Application
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.runtime.generatedImageBytes
import cc.noharry.agent.appserver.server.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LoggedImagesTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var host: PluginHost? = null

    @After fun stop() { host?.setEnabled("images", false); AppServerTesting.reset() }

    @Test fun generatedBytesSurviveReopenWithoutAConversationFile() = runBlocking {
        var facts = open()
        val saved = saveLoggedImage(facts, "owner", "a small square", PNG)
        assertEquals(1, saved.width); assertEquals(1, saved.height)
        val hash = saved.reference.substringAfterLast('/').substringBefore('.')
        assertTrue(hash.matches(Regex("[a-f0-9]{64}")))
        assertFalse(File(app.filesDir, saved.reference).exists())
        assertArrayEquals(PNG, generatedImageBytes(app, saved.reference))
        host!!.setEnabled("images", false); AppServerTesting.reset()
        facts = open()
        assertArrayEquals(PNG, facts.readBlob("owner", hash))
        assertArrayEquals(PNG, generatedImageBytes(app, saved.reference))
        assertNull(facts.readBlob("other", hash))
        val legacy = File(app.filesDir, "generated-images/old/img-a-bcde.png").also { it.parentFile!!.mkdirs(); it.writeBytes(PNG) }
        assertArrayEquals(PNG, generatedImageBytes(app, "generated-images/old/${legacy.name}"))
    }

    private fun open(): PluginFacts {
        lateinit var facts: PluginFacts
        val plugin = object : AppServerPlugin {
            override val id = "images"
            override fun apply(ctx: PluginContext) { facts = ctx.facts }
        }
        host = PluginHost(app, listOf(plugin)); host!!.setEnabled("images", true); host!!.startAll()
        return facts
    }

    private companion object {
        val PNG = Base64.decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", Base64.DEFAULT)
    }
}
