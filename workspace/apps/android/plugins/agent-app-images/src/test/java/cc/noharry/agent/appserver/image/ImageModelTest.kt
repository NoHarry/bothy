package cc.noharry.agent.appserver.image

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.ImageModelProblem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ImageModelTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun clean() {
        saveImageModelConfig(app, ImageModelConfig(), clearKey = true)
    }

    @Test
    fun configPersistsAndValidatesKeyAndEndpoint() {
        val bad = saveImageModelConfig(app, ImageModelConfig(enabled = true, baseUrl = "ftp://bad", model = "gpt-image-1"), replacementKey = "sk-test")
        assertEquals(ImageModelProblem.BASE_URL_SCHEME, bad)

        val ok = saveImageModelConfig(app, ImageModelConfig(enabled = true, baseUrl = "https://api.example.com/v1", model = "gpt-image-1"), replacementKey = "sk-test")
        assertNull(ok)
        val loaded = loadImageModelConfig(app)
        assertTrue(loaded.enabled)
        assertTrue(loaded.hasApiKey)
        assertTrue(loaded.ready)

        saveImageModelConfig(app, loaded.copy(enabled = false), clearKey = true)
        assertFalse(loadImageModelConfig(app).hasApiKey)
    }
}
