pluginManagement {
    val flutterSdkPath =
        run {
            val properties = java.util.Properties()
            val localPropertiesFile = file("local.properties")
            if (localPropertiesFile.isFile) {
                localPropertiesFile.inputStream().use { properties.load(it) }
            }
            val flutterSdkPath = properties.getProperty("flutter.sdk")
                ?: System.getenv("FLUTTER_ROOT")?.takeIf { it.isNotBlank() }
            require(flutterSdkPath != null) {
                "flutter.sdk not set in local.properties and FLUTTER_ROOT environment variable is unset"
            }
            flutterSdkPath
        }

    includeBuild("$flutterSdkPath/packages/flutter_tools/gradle")

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("dev.flutter.flutter-plugin-loader") version "1.0.0"
    id("com.android.application") version "9.4.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
}

// Mirrors workspace/apps/android/settings.gradle.kts repository resolution policy for cc.noharry.
// Keeps PREFER_PROJECT so Flutter's Gradle plugin can add its engine repository per project.
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    val androidWorkspaceProperties = java.util.Properties().apply {
        val propsFile = file("../../android/gradle.properties")
        if (propsFile.isFile) {
            propsFile.inputStream().use(::load)
        }
    }
    val agentRuntimeRepo = providers.gradleProperty("agentRuntimeRepo").orNull?.takeIf { it.isNotEmpty() }
    val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").orNull
        ?.takeIf { it.isNotEmpty() }
        ?: androidWorkspaceProperties.getProperty("agentRuntimeVersion").orEmpty()
    repositories {
        google()
        mavenCentral()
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

include(":app")

includeBuild("../../android") {
    dependencySubstitution {
        substitute(module("cc.noharry.bothy:bothy-mobile-server")).using(project(":bothy-mobile-server"))
    }
}
