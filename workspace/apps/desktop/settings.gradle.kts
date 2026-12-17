pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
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

// Pass -PagentRuntimeDir=<path> to build against a source checkout of android-agent-runtime as a composite build.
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
