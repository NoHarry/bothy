import org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.kotlin.multiplatform.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

description = "The app server's image generation plugin: image_generate, settings, and picture reads. Experimental."

val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").get()

kotlin {
    jvmToolchain(17)
    applyDefaultHierarchyTemplate()
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
    }

    android {
        namespace = "cc.noharry.agent.appserver.image"
        compileSdk = 34
        minSdk = 26
        withHostTest {
            isIncludeAndroidResources = true
        }
    }

    jvm()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        val jvmAndAndroidMain = create("jvmAndAndroidMain") {
            dependsOn(commonMain.get())
        }
        jvmMain {
            dependsOn(jvmAndAndroidMain)
        }
        androidMain {
            dependsOn(jvmAndAndroidMain)
            kotlin.srcDir("src/main/java")
        }
        getByName("androidHostTest") {
            kotlin.srcDir("src/test/java")
        }

        commonMain.dependencies {
            api("cc.noharry:agent-app-server:$agentRuntimeVersion")
            api("cc.noharry:agent-app-protocol:$agentRuntimeVersion")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
        }
        androidMain.dependencies {
            implementation("com.squareup.okhttp3:okhttp:4.12.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
        jvmTest.dependencies {
            implementation("junit:junit:4.13.2")
        }
        getByName("androidHostTest").dependencies {
            implementation("junit:junit:4.13.2")
            implementation("com.squareup.okhttp3:mockwebserver:4.12.0")
            implementation("org.robolectric:robolectric:4.12.2")
            implementation("androidx.test:core:1.5.0")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
        }
    }
}

tasks.withType<KotlinCompilationTask<*>>().matching { "Test" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
    compilerOptions.optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
}

tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "Compatibility alias running Android host tests and JVM tests."
    dependsOn("testAndroidHostTest", "jvmTest")
}
