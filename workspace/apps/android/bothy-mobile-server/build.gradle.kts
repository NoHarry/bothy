plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

group = "cc.noharry.bothy"

/*
 * Standalone Android server library for Bothy Mobile (Compose Multiplatform).
 * Wraps shared KMP :bothy-mobile-core and cc.noharry:agent-app-server (AndroidAppServerHost + .flog)
 * with mobile-first defaults, CoreModelsPlugin, AndroidUsePlugin, DeviceToolsPlugin, CardsPlugin,
 * PagesPlugin, and MemoryPlugin. Never embeds developer API keys from local.properties into BuildConfig.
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
    compilerOptions.jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.ENABLE)
    compilerOptions.optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
    compilerOptions.optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { "UnitTest" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
    compilerOptions.optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
}

// Track sibling KMP/CMP mobile host & framework files inspected by MobileReleaseHardeningTest so
// Gradle never serves stale UP-TO-DATE results when those files change.
tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
    inputs.files(
        fileTree(file("../bothy-mobile-android/src")) {
            include("**/*.kt", "**/*.java")
        },
    ).withPropertyName("mobileAndroidHostSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-mobile-android/src/main/AndroidManifest.xml"))
        .withPropertyName("mobileAndroidManifest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-mobile-android/src/main/res/xml/data_extraction_rules.xml"))
        .withPropertyName("mobileDataExtractionRules")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-mobile-android/src/main/res/xml/backup_rules.xml"))
        .withPropertyName("mobileBackupRules")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-mobile-android/build.gradle.kts"))
        .withPropertyName("mobileAndroidBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-mobile-android/proguard-rules.pro"))
        .withPropertyName("mobileAndroidProguardRules")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-mobile-core/build.gradle.kts"))
        .withPropertyName("mobileCoreBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-client/build.gradle.kts"))
        .withPropertyName("bothyClientBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-ui/build.gradle.kts"))
        .withPropertyName("bothyUiBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../bothy-ios-framework/build.gradle.kts"))
        .withPropertyName("bothyIosFrameworkBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(
        fileTree(file("../bothy-ios-framework/src")) {
            include("**/*.kt")
        },
    ).withPropertyName("bothyIosFrameworkSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../ios/BothyKmp/Info.plist"))
        .withPropertyName("iosAppInfoPlist")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../ios/BothyKmp/BothyKmpApp.swift"))
        .withPropertyName("iosAppSwift")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../settings.gradle.kts"))
        .withPropertyName("androidSettingsGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../../desktop/settings.gradle.kts"))
        .withPropertyName("desktopSettingsGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("../build.gradle.kts"))
        .withPropertyName("androidRootBuildGradle")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    api(platform("cc.noharry:agent-bom:${providers.gradleProperty("agentRuntimeVersion").get()}"))
    api("cc.noharry:agent-app-protocol")
    implementation(project(":bothy-mobile-core"))
    implementation("cc.noharry:agent-runtime")
    implementation("cc.noharry:agent-models")
    implementation("cc.noharry:agent-store")
    implementation("cc.noharry:agent-kit")
    implementation("cc.noharry:agent-app-server")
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
}
