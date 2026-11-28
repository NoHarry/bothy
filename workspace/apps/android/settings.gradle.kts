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
        // -PagentRuntimeRepo=<dir>: the runtime's artifacts (cc.noharry) from that local Maven repository only, such as
        // what the runtime's publishToMavenLocal -Dmaven.repo.local=<dir> wrote. Set -PagentRuntimeVersion=<version>
        // to test a different version.
        providers.gradleProperty("agentRuntimeRepo").orNull?.takeIf { it.isNotEmpty() }?.let { repo ->
            exclusiveContent {
                forRepository { maven { url = file(repo).toURI() } }
                filter { includeGroup("cc.noharry") }
            }
        }
    }
}

rootProject.name = "bothy"

// Bothy uses the Android Agent Runtime artifacts on Maven Central at agentRuntimeVersion in gradle.properties.
// Pass -PagentRuntimeDir=<path> to use a source checkout as a composite build.
val agentRuntimeDir = providers.gradleProperty("agentRuntimeDir").getOrElse("")
if (agentRuntimeDir.isNotEmpty() && file(agentRuntimeDir).resolve("settings.gradle.kts").isFile) {
    includeBuild(agentRuntimeDir)
}

include(":bothy-protocol")
include(":bothy-server")
include(":bothy-app")
include(":bothy-voice")
include(":bothy-llm")
include(":bothy-playground")

// The app server's first-party plugins are source modules compiled into Bothy. They depend on the runtime's
// artifacts and on each other only, and name nothing of Bothy (harness.yaml's isolation rules,
// checkPluginsStandAlone), so plugins/ can be a repository of its own as it is.
listOf(
    "agent-app-cards", "agent-app-pages", "agent-app-memory", "agent-app-images", "agent-app-plans", "agent-app-a2a",
    "agent-device-capabilities",
).forEach { plugin ->
    include(":$plugin")
    project(":$plugin").projectDir = file("plugins/$plugin")
}
