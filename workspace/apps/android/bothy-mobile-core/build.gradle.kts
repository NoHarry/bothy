import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

group = "cc.noharry.bothy"

val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").get()

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
    }

    android {
        namespace = "cc.noharry.bothy.mobile.core"
        compileSdk = 37
        minSdk = 26
        withHostTest {
            isIncludeAndroidResources = false
        }
    }

    jvm()

    val xcf = XCFramework("BothyMobileCore")
    listOf(iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "BothyMobileCore"
            isStatic = true
            xcf.add(this)
        }
    }

    sourceSets {
        commonMain.dependencies {
            api("cc.noharry:agent-app-protocol:$agentRuntimeVersion")
            api("cc.noharry:agent-runtime:$agentRuntimeVersion")
            api("cc.noharry:agent-models:$agentRuntimeVersion")
            api("cc.noharry:agent-store:$agentRuntimeVersion")
            api("cc.noharry:agent-kit:$agentRuntimeVersion")
            api("cc.noharry:agent-app-server:$agentRuntimeVersion")
            api(project(":agent-app-cards"))
            api(project(":agent-app-pages"))
            api(project(":agent-app-memory"))
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        getByName("androidHostTest").dependencies {
            implementation("junit:junit:4.13.2")
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions.jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.ENABLE)
}
