package cc.noharry.bothy.server.voice.tts

import androidx.test.core.app.ApplicationProvider
import cc.noharry.bothy.server.model.ProviderConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TtsConfigSectionTest {
    @Test
    fun parsesTtsJsonConfig() {
        val file = """
                {
                  "tts": {
                    "enabled": true,
                    "apiKey": "key",
                    "base_url": "https://tts.example.com/v1",
                    "model": "mimo-v2.5-tts",
                    "voice": "Chloe",
                    "format": "wav",
                    "style": "calm",
                    "optimize_text_preview": true,
                    "stream": false
                  }
                }
            """.trimIndent()

        val config = TtsConfig.from(
            ProviderConfig.load(
                ApplicationProvider.getApplicationContext(),
                overrideConfigText = file,
                includeLocalOverrides = false,
            ).values,
        )

        assertTrue(config.ready)
        assertEquals("key", config.apiKey)
        assertEquals("https://tts.example.com/v1", config.baseUrl)
        assertEquals("calm", config.style)
        assertTrue(config.optimizeTextPreview)
        assertFalse(config.stream)
    }
}
