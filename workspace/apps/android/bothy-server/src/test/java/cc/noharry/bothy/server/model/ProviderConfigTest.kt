package cc.noharry.bothy.server.model

import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.image.IMAGE_MODEL_EMBEDDED_KEYS
import cc.noharry.bothy.protocol.ON_DEVICE_PROFILE_ID
import cc.noharry.bothy.server.BuildConfig
import cc.noharry.bothy.server.mcp.AGENT_RELAY_URL_KEY
import cc.noharry.bothy.server.voice.JEV_EMBEDDED_KEYS
import cc.noharry.bothy.server.voice.VOICE_EMBEDDED_KEYS
import cc.noharry.bothy.server.voice.tts.TTS_CONFIG_KEYS
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ProviderConfigTest {
    @Test
    fun buildConfigProviderConfigDeclaresMultipleProfiles() {
        val file = Json.parseToJsonElement(BuildConfig.ENV_MODEL_PROVIDER_CONFIG).jsonObject
        val listed = file.getValue("profiles").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        val config = ProviderConfig.load(ApplicationProvider.getApplicationContext(), includeLocalOverrides = false)
        val cloudProfiles = config.profiles.filterNot { it.id == ON_DEVICE_PROFILE_ID }
        val byId = cloudProfiles.associateBy { it.id }

        assertEquals(listed.toSet(), byId.keys)
        assertEquals(file.getValue("defaultProfile").jsonPrimitive.content, config.activeProfileId)
        assertTrue(cloudProfiles.all { it.model.isNotBlank() && it.baseUrl.isNotBlank() })
        assertTrue(cloudProfiles.all { it.apiKey.isBlank() })
        assertEquals("openai-chat-options", byId.getValue("deepseek-api").searchCapability)
        assertEquals("anthropic-server-tool", byId.getValue("deepseek-anthropic").searchCapability)
        assertEquals("none", byId.getValue("no-hosted-search").searchCapability)
        assertEquals("https://ollama.com/v1", byId.getValue("ollama-api").baseUrl)
        assertEquals("https://ollama.com/v1", byId.getValue("ollama-anthropic").baseUrl)
        assertEquals("none", byId.getValue("ollama-api").searchCapability)
        assertEquals("none", byId.getValue("ollama-anthropic").searchCapability)
    }

    @Test
    fun buildConfigLocalOverridesOnlyDeclareProviderApiKeys() {
        val values = BuildConfig.ENV_MODEL_PROVIDER_LOCAL_OVERRIDES.lines().filter { it.isNotBlank() }
            .associate { it.substringBefore("=").trim() to it.substringAfter("=") }
        val allowedLegacyKeys = setOf("OPENAI_API_KEY", "ANTHROPIC_API_KEY")

        assertTrue(values.keys.all { key ->
            key in allowedLegacyKeys ||
                key in TTS_CONFIG_KEYS ||
                key in IMAGE_MODEL_EMBEDDED_KEYS ||
                key in VOICE_EMBEDDED_KEYS ||
                key in JEV_EMBEDDED_KEYS ||
                key == AGENT_RELAY_URL_KEY ||
                key == "AGENT_RUNTIME_DEFAULT_PROFILE" ||
                (key.startsWith("AGENT_RUNTIME_PROVIDER_PROFILE_") &&
                    listOf("LABEL", "PROVIDER", "ENDPOINT", "BASE_URL", "MODEL", "API_KEY", "STREAM", "SEARCH_CAPABILITY").any { key.endsWith("_$it") })
        })
    }
}
