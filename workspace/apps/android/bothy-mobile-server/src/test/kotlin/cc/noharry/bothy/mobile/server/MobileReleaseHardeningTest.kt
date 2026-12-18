package cc.noharry.bothy.mobile.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.bothy.hardening.hasMinSdk26
import cc.noharry.bothy.hardening.isProductionSourceSet
import cc.noharry.bothy.hardening.stripKotlinComments
import cc.noharry.bothy.mobile.core.MOBILE_INITIAL_APPROVAL_MODE
import cc.noharry.bothy.mobile.core.mobileProfilePolicy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies Bothy Mobile server and Flutter Android host dependency, manifest, and backup hygiene. */
class MobileReleaseHardeningTest {
    @Test
    fun buildFileExcludesCarVoiceLlmSqliteAndEmbeddedKeys() {
        val buildText = stripKotlinComments(File("build.gradle.kts").readText())
        FORBIDDEN_DEPS.forEach { dep ->
            assertFalse("bothy-mobile-server must not depend on $dep", buildText.contains(dep))
        }
        FORBIDDEN_BUILD_KEY_TOKENS.forEach { token ->
            assertFalse("bothy-mobile-server must not embed keys via $token", buildText.contains(token))
        }
        assertTrue(buildText.contains("""project(":bothy-mobile-core")"""))
        assertTrue(buildText.contains("cc.noharry:agent-kit"))
        assertTrue(buildText.contains("cc.noharry:agent-models"))
        assertTrue(buildText.contains("cc.noharry:agent-store"))
        assertTrue(buildText.contains("""project(":agent-device-capabilities")"""))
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
    fun mobileConfigUsesSafeApprovalDefaultAndCleanPersona() {
        val policy = mobileProfilePolicy(allowUnsignedPackages = false)
        assertEquals(ApprovalMode.ASK, MOBILE_INITIAL_APPROVAL_MODE)
        assertFalse(policy.shellEnabled)
        assertTrue(policy.fileEditEnabled)
        assertFalse(policy.allowUnsignedPackages)
        assertEquals("mobile", mobileServerScene())
        assertFalse(mobileSystemInstructions().contains("debug console", ignoreCase = true))
        assertFalse(mobileSystemInstructions().contains("车机"))
    }

    @Test
    fun flutterAndroidHostNeverImportsRuntimeOrCarServerPackages() {
        assertTrue("Expected Flutter Android src dir at ${FLUTTER_ANDROID_SRC.path}", FLUTTER_ANDROID_SRC.isDirectory)
        val prodFiles = FLUTTER_ANDROID_SRC.listFiles().orEmpty()
            .filter { it.isDirectory && isProductionSourceSet(it.name) }
            .flatMap { variantDir ->
                variantDir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
            }
        assertTrue("Expected at least one Flutter Android production source file", prodFiles.isNotEmpty())

        for (file in prodFiles) {
            val code = stripKotlinComments(file.readText())
            FORBIDDEN_FLUTTER_IMPORTS.forEach { prefix ->
                assertFalse(
                    "${file.path} must not import or reference $prefix",
                    code.contains(prefix),
                )
            }
        }
    }

    @Test
    fun flutterAndAndroidBuildsAlignVersionsAndSdk() {
        val androidRootBuild = stripKotlinComments(File("../build.gradle.kts").readText())
        val mobileServerBuild = stripKotlinComments(File("build.gradle.kts").readText())
        val flutterSettings = stripKotlinComments(File("../../flutter/android/settings.gradle.kts").readText())
        val flutterAppBuild = stripKotlinComments(File("../../flutter/android/app/build.gradle.kts").readText())

        assertEquals(
            "AGP version must match between android and flutter/android",
            extractVersion(androidRootBuild, """id\("com\.android\.application"\)\s+version\s+"([^"]+)""""),
            extractVersion(flutterSettings, """id\("com\.android\.application"\)\s+version\s+"([^"]+)""""),
        )
        assertEquals(
            "Kotlin version must match between android and flutter/android",
            extractVersion(androidRootBuild, """id\("org\.jetbrains\.kotlin\.jvm"\)\s+version\s+"([^"]+)""""),
            extractVersion(flutterSettings, """id\("org\.jetbrains\.kotlin\.android"\)\s+version\s+"([^"]+)""""),
        )
        assertTrue("bothy-mobile-server must declare minSdk = 26", hasMinSdk26(mobileServerBuild))
        assertTrue("flutter/android/app must declare minSdk = 26", hasMinSdk26(flutterAppBuild))
        assertEquals(
            "compileSdk release must match",
            extractVersion(mobileServerBuild, """version\s*=\s*release\((\d+)\)"""),
            extractVersion(flutterAppBuild, """version\s*=\s*release\((\d+)\)"""),
        )
        assertEquals(
            "compileSdk minorApiLevel must match",
            extractVersion(mobileServerBuild, """minorApiLevel\s*=\s*(\d+)"""),
            extractVersion(flutterAppBuild, """minorApiLevel\s*=\s*(\d+)"""),
        )
        assertFalse(mobileServerBuild.contains("coreLibraryDesugaring"))
        assertFalse(flutterAppBuild.contains("coreLibraryDesugaring"))
    }

    @Test
    fun flutterAndroidManifestEnforcesBackupExclusionsAndPermissionHygiene() {
        val manifestFile = File(FLUTTER_ANDROID_MAIN, "AndroidManifest.xml")
        assertTrue("Expected Flutter AndroidManifest at ${manifestFile.path}", manifestFile.isFile)
        val manifest = manifestFile.readText()

        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertTrue(manifest.contains("""android:fullBackupContent="@xml/backup_rules""""))
        FORBIDDEN_PERMISSIONS.forEach { perm ->
            assertFalse("Flutter AndroidManifest must not declare $perm", manifest.contains(perm))
        }

        val dataExtraction = File(FLUTTER_ANDROID_MAIN, "res/xml/data_extraction_rules.xml")
        val backupRules = File(FLUTTER_ANDROID_MAIN, "res/xml/backup_rules.xml")
        assertTrue("Missing ${dataExtraction.path}", dataExtraction.isFile)
        assertTrue("Missing ${backupRules.path}", backupRules.isFile)
        assertBackupDomainsExcluded(dataExtraction.readText(), requireCloudAndTransfer = true)
        assertBackupDomainsExcluded(backupRules.readText(), requireCloudAndTransfer = false)
    }

    @Test
    fun flutterGradleMirrorsAndroidRuntimeRepositoryPolicy() {
        val flutterBuild = File("../../flutter/android/build.gradle.kts")
        assertTrue("Expected Flutter Gradle build at ${flutterBuild.path}", flutterBuild.isFile)
        val text = stripKotlinComments(flutterBuild.readText())
        assertTrue(text.contains("agentRuntimeRepo"))
        assertTrue(text.contains("agentRuntimeVersion"))
        assertTrue(text.contains("""endsWith("-SNAPSHOT")"""))
        assertTrue(text.contains("mavenLocal()"))
    }

    private fun extractVersion(text: String, pattern: String): String =
        Regex(pattern).find(text)?.groupValues?.get(1)
            ?: error("Could not match /$pattern/ in Gradle build file")

    private fun assertBackupDomainsExcluded(xml: String, requireCloudAndTransfer: Boolean) {
        val sections = if (requireCloudAndTransfer) {
            listOf(
                xml.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>"),
                xml.substringAfter("<device-transfer>").substringBefore("</device-transfer>"),
            )
        } else {
            listOf(xml)
        }
        sections.forEach { section ->
            listOf("sharedpref", "file", "database").forEach { domain ->
                assertTrue(
                    "Expected backup exclusion for domain=$domain in section",
                    section.contains("""<exclude domain="$domain" path="." />"""),
                )
            }
        }
    }

    private companion object {
        val FLUTTER_ANDROID_SRC = File("../../flutter/android/app/src")
        val FLUTTER_ANDROID_MAIN = File(FLUTTER_ANDROID_SRC, "main")
        val FORBIDDEN_FLUTTER_IMPORTS = listOf(
            "cc.noharry.agent.",
            "cc.noharry.bothy.server.",
            "cc.noharry.bothy.protocol.",
            "cc.noharry.bothy.app.",
        )
        val FORBIDDEN_DEPS = listOf(
            "bothy-voice",
            "bothy-llm",
            "bothy-playground",
            "bothy-protocol",
            "bothy-server",
            "agent-exec-js",
            "agent-a2a",
            "agent-app-models",
            "agent-android-use",
            "agent-app-plans",
            "agent-app-images",
            "sqlite-jdbc",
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
