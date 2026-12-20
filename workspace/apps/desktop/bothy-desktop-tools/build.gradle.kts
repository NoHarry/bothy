plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val agentRuntimeVersion = rootProject.providers.gradleProperty("agentRuntimeVersion").get()

dependencies {
    implementation(project(":bothy-desktop-process"))
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation(platform("cc.noharry:agent-bom:$agentRuntimeVersion"))
    implementation("cc.noharry:agent-runtime")
    implementation("cc.noharry:agent-kit")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.xerial:sqlite-jdbc:3.55.0.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
