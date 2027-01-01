import java.util.Properties

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

// When included as a composite build by bothy-desktop without an explicit CLI -PagentRuntimeVersion,
// inherit Desktop's agentRuntimeVersion so :bothy-client compiles against the exact same cc.noharry ABI.
val inheritedDesktopRuntimeVersion = if (
    gradle.parent != null &&
    !gradle.startParameter.projectProperties.containsKey("agentRuntimeVersion")
) {
    val desktopPropsFile = file("../desktop/gradle.properties")
    if (desktopPropsFile.isFile) {
        Properties().apply { desktopPropsFile.inputStream().use(::load) }
            .getProperty("agentRuntimeVersion")?.trim()?.takeIf { it.isNotEmpty() }
    } else null
} else null

if (inheritedDesktopRuntimeVersion != null) {
    gradle.beforeProject {
        extensions.extraProperties["bothyCompositeAgentRuntimeVersion"] = inheritedDesktopRuntimeVersion
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // -PagentRuntimeRepo=<dir>: the runtime's artifacts (cc.noharry) from that local Maven repository only, such as
        // what the runtime's publishToMavenLocal -Dmaven.repo.local=<dir> wrote. Set -PagentRuntimeVersion=<version>
        // to test a different version. When agentRuntimeVersion is a -SNAPSHOT without an explicit repo, resolve
        // cc.noharry from mavenLocal() (~/.m2/repository).
        val agentRuntimeRepo = providers.gradleProperty("agentRuntimeRepo").orNull?.takeIf { it.isNotEmpty() }
        val agentRuntimeVersion = inheritedDesktopRuntimeVersion
            ?: providers.gradleProperty("agentRuntimeVersion").orNull.orEmpty()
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

rootProject.name = "bothy"

// Bothy uses the KMP Agent Runtime artifacts on Maven Central at agentRuntimeVersion in gradle.properties.
// Pass -PagentRuntimeDir=<path> to use a source checkout as a composite build.
val agentRuntimeDir = providers.gradleProperty("agentRuntimeDir").orNull?.trim().orEmpty()
if (agentRuntimeDir.isNotEmpty()) {
    val checkout = file(agentRuntimeDir)
    require(checkout.resolve("settings.gradle.kts").isFile) {
        "Invalid -PagentRuntimeDir='$agentRuntimeDir': settings.gradle.kts not found."
    }
    includeBuild(checkout)
}

include(":bothy-protocol")
include(":bothy-server")
include(":bothy-mobile-core")
include(":bothy-mobile-server")
include(":bothy-client")
include(":bothy-ui")
include(":bothy-ios-framework")
include(":bothy-mobile-android")
include(":bothy-app")
include(":bothy-voice")
include(":bothy-llm")
include(":bothy-playground")

// The app server's first-party plugins are source modules compiled into Bothy. They depend on the runtime's
// artifacts and on each other only, and name nothing of Bothy (checkPluginsStandAlone + ReleaseHardeningTest),
// so plugins/ can be a repository of its own as it is.
listOf(
    "agent-app-cards", "agent-app-pages", "agent-app-memory", "agent-app-images", "agent-app-plans", "agent-app-a2a",
    "agent-device-capabilities",
).forEach { plugin ->
    include(":$plugin")
    project(":$plugin").projectDir = file("plugins/$plugin")
}
