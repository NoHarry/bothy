package cc.noharry.bothy.mobile.server

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies Bothy Mobile server and Flutter Android host dependency, manifest, and backup hygiene. */
class MobileReleaseHardeningTest {
    @Test
    fun buildFileExcludesCarVoiceLlmAndEmbeddedKeys() {
        val buildText = stripGradleComments(File("build.gradle.kts").readText())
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
            val code = stripGradleComments(file.readText())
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
        val androidRootBuild = stripGradleComments(File("../build.gradle.kts").readText())
        val mobileServerBuild = stripGradleComments(File("build.gradle.kts").readText())
        val flutterSettings = stripGradleComments(File("../../flutter/android/settings.gradle.kts").readText())
        val flutterAppBuild = stripGradleComments(File("../../flutter/android/app/build.gradle.kts").readText())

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
        val serverMins = extractAll(mobileServerBuild, """\bminSdk\s*=\s*(\d+)""")
        val flutterMins = extractAll(flutterAppBuild, """\bminSdk\s*=\s*(\d+)""")
        assertTrue("bothy-mobile-server must declare active minSdk >= 26", serverMins.isNotEmpty() && serverMins.all { it.toInt() >= 26 })
        assertEquals("minSdk assignments must align between bothy-mobile-server and flutter/android/app", serverMins.toSet(), flutterMins.toSet())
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
        val text = stripGradleComments(flutterBuild.readText())
        assertTrue(text.contains("agentRuntimeRepo"))
        assertTrue(text.contains("agentRuntimeVersion"))
        assertTrue(text.contains("""endsWith("-SNAPSHOT")"""))
        assertTrue(text.contains("mavenLocal()"))
    }

    private fun isProductionSourceSet(name: String): Boolean =
        name != "test" && !name.endsWith("Test") && !(name.startsWith("test") && name.length > 4 && name[4].isUpperCase())

    private fun extractVersion(text: String, pattern: String): String =
        Regex(pattern).find(text)?.groupValues?.get(1)
            ?: error("Could not match /$pattern/ in Gradle build file")

    private fun extractAll(text: String, pattern: String): List<String> =
        Regex(pattern).findAll(text).map { it.groupValues[1] }.toList()

    private fun stripGradleComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            if (source.startsWith("//", i)) {
                val nl = source.indexOf('\n', i)
                if (nl < 0) break
                out.append('\n')
                i = nl + 1
            } else if (source.startsWith("/*", i)) {
                var depth = 1
                i += 2
                while (i < source.length && depth > 0) {
                    if (source.startsWith("/*", i)) { depth++; i += 2 }
                    else if (source.startsWith("*/", i)) { depth--; i += 2 }
                    else { if (source[i] == '\n') out.append('\n'); i++ }
                }
                out.append(' ')
            } else if (source[i] == '"') {
                out.append(source[i++])
                while (i < source.length) {
                    val ch = source[i++]
                    out.append(ch)
                    if (ch == '\\' && i < source.length) out.append(source[i++])
                    else if (ch == '"') break
                }
            } else {
                out.append(source[i++])
            }
        }
        return out.toString()
    }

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
