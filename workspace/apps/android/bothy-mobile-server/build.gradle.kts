plugins {
    id("com.android.library")
}

group = "cc.noharry.bothy"

/*
 * Standalone server library for Bothy Mobile (Flutter Phone Edition).
 * Wraps cc.noharry:agent-app-server with mobile-first defaults, model services,
 * screen automation (agent-android-use), device tools, cards, drawn pages, and memory.
 * Never embeds developer API keys from local.properties into BuildConfig.
 */
android {
    sourceSets { getByName("test").kotlin.directories.add("../tools/hardening") }
    namespace = "cc.noharry.bothy.mobile.server"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        targetSdk = 34
        unitTests.isIncludeAndroidResources = true
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
    compilerOptions.optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { "UnitTest" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
}

// Track external Flutter Android host files inspected by MobileReleaseHardeningTest so
// Gradle never serves stale UP-TO-DATE results when those files change.
tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
    inputs.files(
        fileTree(file("../../flutter/android/app/src")) {
            include("**/*.kt", "**/*.java")
        },
    ).withPropertyName("flutterAndroidHostSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/app/src/main/AndroidManifest.xml"))
        .withPropertyName("flutterAndroidManifest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/app/src/main/res/xml/data_extraction_rules.xml"))
        .withPropertyName("flutterDataExtractionRules")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/app/src/main/res/xml/backup_rules.xml"))
        .withPropertyName("flutterBackupRules")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/settings.gradle.kts"))
        .withPropertyName("flutterAndroidSettingsGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/build.gradle.kts"))
        .withPropertyName("flutterAndroidBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/app/build.gradle.kts"))
        .withPropertyName("flutterAndroidAppBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../flutter/android/gradle/wrapper/gradle-wrapper.properties"))
        .withPropertyName("flutterGradleWrapper")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../build.gradle.kts"))
        .withPropertyName("androidRootBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    api(platform("cc.noharry:agent-bom:${providers.gradleProperty("agentRuntimeVersion").get()}"))
    api("cc.noharry:agent-app-protocol")
    implementation("cc.noharry:agent-runtime")
    implementation("cc.noharry:agent-app-server")
    implementation("cc.noharry:agent-app-models")
    implementation("cc.noharry:agent-android-use")
    implementation(project(":agent-device-capabilities"))
    implementation(project(":agent-app-cards"))
    implementation(project(":agent-app-pages"))
    implementation(project(":agent-app-memory"))
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.core:core:1.18.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testRuntimeOnly("org.xerial:sqlite-jdbc:3.50.3.0")
}
