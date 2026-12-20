import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
    distribution
}

val guiMainClass = "cc.noharry.bothy.desktop.gui.BothyDesktopGuiMainKt"

compose.desktop {
    application {
        mainClass = guiMainClass
    }
}

val stageDistLibs = tasks.register("stageDistLibs") {
    val jarTask = tasks.named<Jar>("jar")
    val runtimeArtifacts = configurations.runtimeClasspath.map { cfg -> cfg.incoming.artifacts.artifacts }
    val outputDir = layout.buildDirectory.dir("staged-dist-libs")
    dependsOn(jarTask)
    inputs.files(jarTask.flatMap { it.archiveFile })
    inputs.files(configurations.runtimeClasspath)
    outputs.dir(outputDir)
    doLast {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        val appJar = jarTask.get().archiveFile.get().asFile
        val artifacts = runtimeArtifacts.get()
        val nameCounts = (listOf(appJar.name) + artifacts.map { it.file.name }).groupingBy { it }.eachCount()

        appJar.copyTo(out.resolve(appJar.name), overwrite = true)
        artifacts.forEach { artifact ->
            val src = artifact.file
            val targetName = if ((nameCounts[src.name] ?: 0) > 1) {
                val prefix = when (val id = artifact.id.componentIdentifier) {
                    is ModuleComponentIdentifier -> id.group
                    is ProjectComponentIdentifier -> id.buildTreePath.trim(':').replace(':', '-')
                    else -> "dep"
                }
                "$prefix-${src.name}"
            } else {
                src.name
            }
            val dst = out.resolve(targetName)
            check(!dst.exists()) { "Duplicate staged distribution JAR: $targetName" }
            src.copyTo(dst)
        }
    }
}

val createStartScripts = tasks.register<CreateStartScripts>("startScripts") {
    dependsOn(stageDistLibs)
    applicationName = "bothy-desktop-gui"
    mainClass.set(guiMainClass)
    classpath = files(stageDistLibs.map { task ->
        task.outputs.files.singleFile.listFiles()?.sortedBy { it.name } ?: emptyList()
    })
    outputDir = layout.buildDirectory.dir("scripts").get().asFile
}

distributions {
    main {
        distributionBaseName.set("bothy-desktop-gui")
        contents {
            into("bin") { from(createStartScripts) }
            into("lib") { from(stageDistLibs) }
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
    compilerOptions.jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.ENABLE)
    compilerOptions.optIn.add("cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi")
}

dependencies {
    implementation("cc.noharry.bothy:bothy-ui")
    implementation("cc.noharry.bothy:bothy-client")
    implementation(project(":bothy-desktop-protocol"))
    implementation(project(":bothy-desktop-server"))
    implementation("org.jetbrains.compose.desktop:desktop-jvm:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4-desktop:1.13.0")
}
