import java.io.File
import java.util.Properties

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        val agentRuntimeRepo = providers.gradleProperty("agentRuntimeRepo").orNull?.takeIf { it.isNotEmpty() }
        val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").orNull.orEmpty()
        when {
            agentRuntimeRepo != null -> exclusiveContent {
                forRepository { maven { url = file(agentRuntimeRepo).toURI() } }
                filter { includeGroup("cc.noharry") }
            }
            agentRuntimeVersion.endsWith("-SNAPSHOT") -> exclusiveContent {
                forRepository { mavenLocal() }
                filter { includeGroup("cc.noharry") }
            }
        }
    }
}

rootProject.name = "bothy-desktop"

// Pass -PagentRuntimeDir=<path> to build against a source checkout of kmp-agent-runtime as a composite build.
val agentRuntimeDir = providers.gradleProperty("agentRuntimeDir").orNull?.trim().orEmpty()
if (agentRuntimeDir.isNotEmpty()) {
    val checkout = file(agentRuntimeDir)
    require(checkout.resolve("settings.gradle.kts").isFile) {
        "Invalid -PagentRuntimeDir='$agentRuntimeDir': settings.gradle.kts not found."
    }
    includeBuild(checkout)
}

include(":bothy-desktop-tools")
include(":bothy-desktop-protocol")
include(":bothy-desktop-server")
include(":bothy-tui")
include(":bothy-desktop-process")

fun hasAndroidSdk(androidDir: File): Boolean {
    val envSdk = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
        ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }
    if (envSdk != null && File(envSdk).isDirectory) return true
    val localProps = androidDir.resolve("local.properties")
    if (localProps.isFile) {
        val props = Properties().apply { localProps.inputStream().use(::load) }
        val sdkDir = props.getProperty("sdk.dir")?.trim().orEmpty()
        if (sdkDir.isNotEmpty() && File(sdkDir).isDirectory) return true
    }
    return false
}

// Keep JVM-only TUI/server CI builds working without an Android SDK by gating the composite
// Android KMP build behind SDK presence (or explicit -PbothyDesktopGui=true|false).
val androidWorkspaceDir = file("../android")
val requestedDesktopGui = providers.gradleProperty("bothyDesktopGui").orNull?.trim()?.lowercase()
val enableDesktopGui = when (requestedDesktopGui) {
    "true", "1", "yes" -> true
    "false", "0", "no" -> false
    else -> androidWorkspaceDir.resolve("settings.gradle.kts").isFile && hasAndroidSdk(androidWorkspaceDir)
}

if (enableDesktopGui) {
    include(":bothy-desktop-gui")
    includeBuild(androidWorkspaceDir) {
        dependencySubstitution {
            substitute(module("cc.noharry.bothy:bothy-ui")).using(project(":bothy-ui"))
            substitute(module("cc.noharry.bothy:bothy-client")).using(project(":bothy-client"))
        }
    }
}
