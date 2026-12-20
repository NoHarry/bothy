plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}

application {
    applicationName = "bothy-tui"
    mainClass.set("cc.noharry.bothy.tui.BothyTuiMainKt")
}

kotlin {
    compilerOptions.optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
}

dependencies {
    implementation(project(":bothy-desktop-protocol"))
    // Embedded server mode + `bothy-tui serve` delegates strictly through DesktopLauncher.
    implementation(project(":bothy-desktop-server"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jline:jline-terminal:3.30.17")
    implementation("org.jline:jline-reader:3.30.17")
    implementation("org.jline:jline-terminal-jni:3.30.17")
    implementation("com.github.ajalt.mordant:mordant:3.1.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
