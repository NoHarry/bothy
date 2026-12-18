plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

description = "The app server's plans plugin: timed and watched plans, their alarm and watches. Experimental."

/*
 * The app server's plans plugin: timed and watched plans (the plan_manage tool, today's date and the plans going given
 * to every round, the plans page's requests and sections, the book in files/plans/), their alarm (PlanAlarmReceiver,
 * which this module's manifest brings), the watches on MCP servers, and what an automation may run on its own
 * (automation-policy.json in its assets). A host that wants it lists PlansPlugin among its plugins; the app server
 * itself knows nothing of it, and a host that does not merges no alarm receiver.
 */
android {
    namespace = "cc.noharry.agent.appserver.plans"
    compileSdk = 34
    defaultConfig {
        minSdk = 26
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

// The app server is experimental (ExperimentalAppServerApi); a plugin builds on what the server keeps for plugins
// (AppServerPluginApi).
kotlin {
    jvmToolchain(17)
    compilerOptions {
        optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
        optIn.add("cc.noharry.agent.appserver.AppServerPluginApi")
        optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
    }
}

dependencies {
    val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").get()
    api("cc.noharry:agent-app-server:$agentRuntimeVersion")
    implementation("cc.noharry:agent-kit:$agentRuntimeVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}

// Its tests start it on the server's plugin host, which the server keeps public only for tests.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { "UnitTest" in it.name }.configureEach {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.InternalAppServerApi")
}
