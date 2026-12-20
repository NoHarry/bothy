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

/** Verifies Bothy Mobile server, KMP/CMP Android shell, and iOS framework dependency, manifest, R8, and backup hygiene. */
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
        assertTrue(buildText.contains("cc.noharry:agent-runtime"))
        assertTrue(buildText.contains("cc.noharry:agent-kit"))
        assertTrue(buildText.contains("cc.noharry:agent-app-protocol"))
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
    fun mobileAndroidHostNeverImportsRuntimeOrCarServerPackages() {
        assertTrue("Expected mobile Android src dir at ${MOBILE_ANDROID_SRC.path}", MOBILE_ANDROID_SRC.isDirectory)
        val prodFiles = MOBILE_ANDROID_SRC.listFiles().orEmpty()
            .filter { it.isDirectory && isProductionSourceSet(it.name) }
            .flatMap { variantDir ->
                variantDir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
            }
        assertTrue("Expected at least one mobile Android production source file", prodFiles.isNotEmpty())

        for (file in prodFiles) {
            val code = stripKotlinComments(file.readText())
            FORBIDDEN_MOBILE_HOST_IMPORTS.forEach { prefix ->
                assertFalse(
                    "${file.path} must not import or reference $prefix",
                    code.contains(prefix),
                )
            }
        }
    }

    @Test
    fun mobileKmpAndAndroidBuildsAlignSdkAndReleaseHardening() {
        val mobileServerBuild = stripKotlinComments(File("build.gradle.kts").readText())
        val mobileAndroidBuild = stripKotlinComments(File("../bothy-mobile-android/build.gradle.kts").readText())
        val kmpBuilds = listOf(
            "bothy-mobile-core" to File("../bothy-mobile-core/build.gradle.kts"),
            "bothy-client" to File("../bothy-client/build.gradle.kts"),
            "bothy-ui" to File("../bothy-ui/build.gradle.kts"),
        )
        assertTrue("bothy-mobile-server must declare minSdk = 26", hasMinSdk26(mobileServerBuild))
        assertTrue("bothy-mobile-android must declare minSdk = 26", hasMinSdk26(mobileAndroidBuild))
        assertFalse(mobileServerBuild.contains("coreLibraryDesugaring"))
        assertFalse(mobileAndroidBuild.contains("coreLibraryDesugaring"))
        kmpBuilds.forEach { (name, file) ->
            val text = stripKotlinComments(file.readText())
            assertTrue("$name must declare minSdk = 26", hasMinSdk26(text))
            assertFalse("$name must not use coreLibraryDesugaring", text.contains("coreLibraryDesugaring"))
        }
        assertEquals(
            "compileSdk release must match between bothy-mobile-server and bothy-mobile-android",
            extractVersion(mobileServerBuild, """version\s*=\s*release\((\d+)\)"""),
            extractVersion(mobileAndroidBuild, """version\s*=\s*release\((\d+)\)"""),
        )
        assertEquals(
            "compileSdk minorApiLevel must match between bothy-mobile-server and bothy-mobile-android",
            extractVersion(mobileServerBuild, """minorApiLevel\s*=\s*(\d+)"""),
            extractVersion(mobileAndroidBuild, """minorApiLevel\s*=\s*(\d+)"""),
        )
        assertTrue(mobileAndroidBuild.contains("""applicationId = "cc.noharry.bothy.mobile""""))
        assertTrue(mobileAndroidBuild.contains("isMinifyEnabled = true"))
        assertTrue(mobileAndroidBuild.contains("isShrinkResources = true"))
        assertTrue("Missing bothy-mobile-android proguard-rules.pro", File("../bothy-mobile-android/proguard-rules.pro").isFile)
    }

    @Test
    fun mobileAndroidManifestEnforcesBackupExclusionsAndPermissionHygiene() {
        val manifestFile = File(MOBILE_ANDROID_MAIN, "AndroidManifest.xml")
        assertTrue("Expected mobile AndroidManifest at ${manifestFile.path}", manifestFile.isFile)
        val manifest = manifestFile.readText()

        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertTrue(manifest.contains("""android:fullBackupContent="@xml/backup_rules""""))
        FORBIDDEN_PERMISSIONS.forEach { perm ->
            assertFalse("Mobile AndroidManifest must not declare $perm", manifest.contains(perm))
        }

        val dataExtraction = File(MOBILE_ANDROID_MAIN, "res/xml/data_extraction_rules.xml")
        val backupRules = File(MOBILE_ANDROID_MAIN, "res/xml/backup_rules.xml")
        assertTrue("Missing ${dataExtraction.path}", dataExtraction.isFile)
        assertTrue("Missing ${backupRules.path}", backupRules.isFile)
        assertBackupDomainsExcluded(dataExtraction.readText(), requireCloudAndTransfer = true)
        assertBackupDomainsExcluded(backupRules.readText(), requireCloudAndTransfer = false)
    }

    @Test
    fun iosFrameworkAndXcodeShellEnforceNarrowFacade() {
        val iosFrameworkBuild = stripKotlinComments(File("../bothy-ios-framework/build.gradle.kts").readText())
        assertTrue(iosFrameworkBuild.contains("""XCFramework("BothyMobileUi")"""))
        assertTrue(iosFrameworkBuild.contains("iosArm64()"))
        assertTrue(iosFrameworkBuild.contains("iosSimulatorArm64()"))
        assertTrue(iosFrameworkBuild.contains("""project(":bothy-ui")"""))
        assertTrue(iosFrameworkBuild.contains("""project(":bothy-client")"""))
        assertTrue(iosFrameworkBuild.contains("""project(":bothy-mobile-core")"""))

        val iosSwift = File("../../ios/BothyKmp/BothyKmpApp.swift")
        val iosPlist = File("../../ios/BothyKmp/Info.plist")
        assertTrue("Missing ${iosSwift.path}", iosSwift.isFile)
        assertTrue("Missing ${iosPlist.path}", iosPlist.isFile)
        val swiftText = iosSwift.readText()
        assertTrue(swiftText.contains("import BothyMobileUi"))
        assertFalse("Swift shell must consume BothyMobileUi facade, not BothyMobileCore", swiftText.contains("import BothyMobileCore"))
        assertTrue(swiftText.contains("isExcludedFromBackup = true"))
    }

    @Test
    fun androidAndDesktopSettingsEnforceRuntimeRepositoryPolicy() {
        listOf(
            File("../settings.gradle.kts"),
            File("../../desktop/settings.gradle.kts"),
        ).forEach { settingsFile ->
            assertTrue("Expected Gradle settings at ${settingsFile.path}", settingsFile.isFile)
            val text = stripKotlinComments(settingsFile.readText())
            assertTrue("${settingsFile.path} must honor agentRuntimeRepo", text.contains("agentRuntimeRepo"))
            assertTrue("${settingsFile.path} must honor agentRuntimeVersion", text.contains("agentRuntimeVersion"))
            assertTrue("${settingsFile.path} must gate mavenLocal on -SNAPSHOT", text.contains("""endsWith("-SNAPSHOT")"""))
            assertTrue("${settingsFile.path} must declare mavenLocal()", text.contains("mavenLocal()"))
        }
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
        val MOBILE_ANDROID_SRC = File("../bothy-mobile-android/src")
        val MOBILE_ANDROID_MAIN = File(MOBILE_ANDROID_SRC, "main")
        val FORBIDDEN_MOBILE_HOST_IMPORTS = listOf(
            "cc.noharry.agent.",
            "cc.noharry.bothy.server.",
            "cc.noharry.bothy.protocol.",
            "cc.noharry.bothy.app.",
            "cc.noharry.bothy.mobile.core.",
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
