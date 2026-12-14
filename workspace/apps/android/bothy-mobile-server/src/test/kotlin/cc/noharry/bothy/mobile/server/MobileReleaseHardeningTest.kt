package cc.noharry.bothy.mobile.server

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies Bothy Mobile server dependency hygiene, manifest hygiene, and safe defaults. */
class MobileReleaseHardeningTest {
    @Test
    fun buildFileExcludesCarVoiceLlmAndEmbeddedKeys() {
        val buildText = File("build.gradle.kts").readText()
        FORBIDDEN_DEPS.forEach { dep ->
            assertFalse("bothy-mobile-server must not depend on $dep", buildText.contains(dep))
        }
        FORBIDDEN_BUILD_KEY_TOKENS.forEach { token ->
            assertFalse("bothy-mobile-server must not embed keys via $token", buildText.contains(token))
        }
        assertTrue(buildText.contains("cc.noharry:agent-android-use"))
        assertTrue(buildText.contains("project(\":agent-device-capabilities\")"))
        assertTrue(buildText.contains("cc.noharry:agent-app-models"))
    }

    @Test
    fun manifestDeclaresMediaListenerWithoutForbiddenPermissions() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("cc.noharry.agent.device.DeviceMediaListenerService"))
        assertTrue(manifest.contains("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"))
        assertTrue(manifest.contains("android.permission.INTERNET"))
        FORBIDDEN_PERMISSIONS.forEach { perm ->
            assertFalse("bothy-mobile-server manifest must not declare $perm", manifest.contains(perm))
        }
    }

    @Test
    fun mobileConfigUsesSafeConfirmationDefaultAndCleanPersona() {
        val config = mobileConfig()
        assertEquals(ConfirmationMode.ASK_EVERY_TIME, config.approvals)
        assertFalse(config.simulatedBackend)
        assertFalse(config.builtIns.scripts)
        assertFalse(config.builtIns.subagents)
        assertTrue(config.builtIns.fileWriting)
        assertTrue(config.builtIns.web)
        assertEquals("mobile", config.scene)
        assertFalse(config.persona.identity.contains("debug console", ignoreCase = true))
        assertFalse(config.persona.identity.contains("车机"))
    }

    private companion object {
        val FORBIDDEN_DEPS = listOf(
            "bothy-voice",
            "bothy-llm",
            "bothy-playground",
            "bothy-protocol",
            "bothy-server",
            "agent-exec-js",
            "agent-a2a",
            "agent-app-plans",
            "agent-app-images",
        )
        val FORBIDDEN_BUILD_KEY_TOKENS = listOf(
            "ENV_OPENAI_API_KEY",
            "ENV_ANTHROPIC_API_KEY",
            "ENV_MODEL_PROVIDER_LOCAL_OVERRIDES",
            "bothyEmbedLocalKeys",
        )
        val FORBIDDEN_PERMISSIONS = listOf(
            "RECORD_AUDIO",
            "RECEIVE_BOOT_COMPLETED",
            "SYSTEM_ALERT_WINDOW",
        )
    }
}
