import java.nio.file.Files
import java.security.MessageDigest
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}

val agentRuntimeVersion = rootProject.providers.gradleProperty("agentRuntimeVersion").get()

application {
    applicationName = "bothy-desktop-server"
    mainClass.set("cc.noharry.bothy.desktop.server.DesktopServerMainKt")
}

val resolvedRuntimeVersion = configurations.runtimeClasspath.map { cfg ->
    cfg.incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
        .first { it.group == "cc.noharry" && (it.name == "agent-runtime" || it.name == "agent-runtime-jvm") }.version
}
val buildRevision = providers.gradleProperty("buildRevision").orElse(providers.exec {
    commandLine("git", "rev-parse", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().ifBlank { "unknown" } })

val sdkJars = configurations.runtimeClasspath.get().incoming.artifactView {
    componentFilter { id ->
        (id is ModuleComponentIdentifier && id.group == "cc.noharry") ||
            (id is ProjectComponentIdentifier && id.buildTreePath != id.projectPath)
    }
}.files
val repoDir = rootDir.resolve("../../..").canonicalFile
val treeChanges = providers.exec {
    workingDir(repoDir)
    commandLine("git", "status", "--porcelain=v1", "-z", "--no-renames", "--untracked-files=all")
    isIgnoreExitValue = true
}
fun digest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

val generateProvenance = tasks.register("generateProvenance") {
    val outDir = layout.buildDirectory.dir("generated/resources/provenance")
    inputs.property("agentRuntimeVersion", resolvedRuntimeVersion)
    inputs.property("buildRevision", buildRevision)
    inputs.files(sdkJars)
    // Include untracked desktop sources as well as staged and unstaged changes.
    val status = treeChanges.standardOutput.asText.get()
    val changes = status.split('\u0000').filter { it.isNotEmpty() }.sorted()
    val tree = changes.joinToString("\u0000") { entry ->
        val path = repoDir.resolve(entry.drop(3))
        val hash = when {
            Files.isSymbolicLink(path.toPath()) -> digest(Files.readSymbolicLink(path.toPath()).toString().toByteArray())
            path.isFile -> digest(path.readBytes())
            else -> "-"
        }
        "$entry $hash"
    }
    inputs.property("workingTreeStatus", when {
        treeChanges.result.get().exitValue != 0 -> "unknown"
        changes.isEmpty() -> "clean"
        else -> "dirty"
    })
    inputs.property("workingTreeSha256", digest(tree.toByteArray()))
    outputs.dir(outDir)
    doLast {
        val file = outDir.get().file("bothy-desktop-provenance.properties").asFile
        file.parentFile.mkdirs()
        val version = inputs.properties.getValue("agentRuntimeVersion")
        val revision = inputs.properties.getValue("buildRevision")
        file.writeText(buildString {
            appendLine("agentRuntimeVersion=$version")
            appendLine("buildRevision=$revision")
            for (name in listOf("workingTreeStatus", "workingTreeSha256")) {
                appendLine("$name=" + inputs.properties.getValue(name))
            }
            sdkJars.files.filter { it.extension == "jar" }.sortedBy { it.name }.forEach {
                appendLine("sdkSha256." + it.name + "=" + digest(it.readBytes()))
            }
        })
    }
}

sourceSets.named("main") {
    resources.srcDir(generateProvenance)
}

dependencies {
    implementation(project(":bothy-desktop-protocol"))
    implementation(project(":bothy-desktop-tools"))
    implementation(platform("cc.noharry:agent-bom:$agentRuntimeVersion"))
    implementation("cc.noharry:agent-api")
    implementation("cc.noharry:agent-store")
    implementation("cc.noharry:agent-runtime")
    implementation("cc.noharry:agent-models")
    implementation("cc.noharry:agent-kit")
    implementation("cc.noharry:agent-app-server")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    runtimeOnly("org.xerial:sqlite-jdbc:3.55.0.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
