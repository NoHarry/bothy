// Mirrors workspace/apps/android/settings.gradle.kts repository resolution policy for cc.noharry:
// -PagentRuntimeRepo=<dir> resolves cc.noharry strictly from that local repository;
// otherwise a -SNAPSHOT agentRuntimeVersion resolves cc.noharry from mavenLocal();
// release versions resolve strictly from mavenCentral().
val androidWorkspaceProperties = java.util.Properties().apply {
    val propsFile = file("../../android/gradle.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use(::load)
    }
}
val agentRuntimeRepo = providers.gradleProperty("agentRuntimeRepo").orNull?.takeIf { it.isNotEmpty() }
val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").orNull
    ?.takeIf { it.isNotEmpty() }
    ?: androidWorkspaceProperties.getProperty("agentRuntimeVersion").orEmpty()

allprojects {
    repositories {
        google()
        mavenCentral()
        when {
            agentRuntimeRepo != null -> exclusiveContent {
                forRepository { maven { url = rootProject.file(agentRuntimeRepo).toURI() } }
                filter { includeGroup("cc.noharry") }
            }
            agentRuntimeVersion.endsWith("-SNAPSHOT") -> exclusiveContent {
                forRepository { mavenLocal() }
                filter { includeGroup("cc.noharry") }
            }
        }
    }
}

val newBuildDir: Directory =
    rootProject.layout.buildDirectory
        .dir("../../build")
        .get()
rootProject.layout.buildDirectory.value(newBuildDir)

subprojects {
    val newSubprojectBuildDir: Directory = newBuildDir.dir(project.name)
    project.layout.buildDirectory.value(newSubprojectBuildDir)
}
subprojects {
    project.evaluationDependsOn(":app")
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}
