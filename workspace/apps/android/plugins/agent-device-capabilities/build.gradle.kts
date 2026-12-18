import java.util.zip.ZipFile

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

description = "Calendar, notification and media tools for the agent; on the app server, as its plugin."

/*
 * The device's calendar, notifications and media as tool providers (cc.noharry.agent.device), for any host. Its plugin
 * for the app server (cc.noharry.agent.device.appserver, DeviceToolsPlugin) is compiled against agent-app-server without
 * carrying it. The module depends on agent-api, and its manifest declares the plugin, which the
 * server loads when the app has it (PluginDiscovery). A host with the runtime alone never loads the plugin's class
 * (testWithoutAppServer runs the module's tests where the server is missing).
 */
android {
    namespace = "cc.noharry.agent.device"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

// The plugin uses the app server, experimental (ExperimentalAppServerApi), and what it keeps for plugins
// (AppServerPluginApi); its tests start it on the server's plugin host and read the server's tool rows, public only for
// tests (InternalAppServerApi).
kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
    }
}
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { "UnitTest" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
}

dependencies {
    val runtimeVersion = providers.gradleProperty("agentRuntimeVersion").get()
    api(platform("cc.noharry:agent-bom:$runtimeVersion"))
    api("cc.noharry:agent-api")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    compileOnly("cc.noharry:agent-app-server")
    compileOnly("cc.noharry:agent-app-protocol")

    testImplementation("cc.noharry:agent-app-server")
    testImplementation("cc.noharry:agent-app-protocol")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}

// Exercise the standalone providers with the server and protocol classes absent. Look for their class entries so
// the same filter works with composite-build classes and with jars from the local Maven repository.
val serverClasses = listOf(
    "cc/noharry/agent/appserver/plugin/AppServerPlugin.class",
    "cc/noharry/agent/appserver/protocol/ExperimentalAppServerApi.class",
)
val testWithoutAppServer by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs provider tests on a classpath without the app server."
    val unitTests = tasks.named<Test>("testDebugUnitTest")
    testClassesDirs = files(unitTests.map { it.testClassesDirs })
    classpath = files(unitTests.map { it.classpath }).filter { entry ->
        when {
            entry.isDirectory -> serverClasses.none { entry.resolve(it).isFile }
            entry.extension == "jar" && entry.isFile ->
                ZipFile(entry).use { jar -> serverClasses.none { jar.getEntry(it) != null } }
            else -> true
        }
    }
    filter.excludeTestsMatching("cc.noharry.agent.device.appserver.*")
    systemProperty("agent.withoutAppServer", "true")
}
tasks.named("check") { dependsOn(testWithoutAppServer) }
