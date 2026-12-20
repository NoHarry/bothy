// AGP 9 compiles Kotlin itself (built-in Kotlin); the Kotlin plugin on this classpath sets the compiler
// version for Android and JVM modules alike, and the Compose compiler plugin must match it.
plugins {
    id("com.android.application") version "9.4.1" apply false
    id("com.android.library") version "9.4.1" apply false
    id("com.android.kotlin.multiplatform.library") version "9.4.1" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    // Its task types dump and check the plugins' public API (registerApiChecks, below).
    id("org.jetbrains.kotlinx.binary-compatibility-validator") version "0.18.2" apply false
}

// One version for the app and the server it carries: a release takes its tag's (-PbothyVersion=0.1.0), a development
// build says which commit it is.
fun gitOutput(vararg args: String): String? = runCatching {
    providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrNull()?.takeIf { it.isNotEmpty() }

val bothyVersionCode = providers.gradleProperty("bothyVersionCode").orNull?.toIntOrNull()
    ?: gitOutput("rev-list", "--count", "HEAD")?.toIntOrNull() ?: 1
val bothyCommit = gitOutput("rev-parse", "--short", "HEAD").orEmpty()
extra["bothyVersionCode"] = bothyVersionCode
extra["bothyVersionName"] = providers.gradleProperty("bothyVersion").orNull?.takeIf { it.isNotBlank() }
    ?: ("0.1.0-dev.$bothyVersionCode" + if (bothyCommit.isNotEmpty()) "+$bothyCommit" else "")

// Unit tests create temp dirs (createTempDirectory, TemporaryFolder, Robolectric) and rarely delete them,
// which left 100k+ folders in the system Temp. Give every Test task its own java.io.tmpdir under the
// module's build directory, emptied before each run, so leftovers stay bounded and `clean` removes them.
subprojects {
    // Kotlin 2.2+ compiles interface bodies to JVM default methods; keep the Kotlin 1.9 DefaultImpls-only ABI so the
    // reviewed release API baseline stays byte-identical until an API freeze review decides otherwise.
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
        compilerOptions.jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.DISABLE)
    }
    tasks.withType<Test>().configureEach {
        val testTmp = project.layout.buildDirectory.dir("tmp/test-tmp/$name").get().asFile
        systemProperty("java.io.tmpdir", testTmp.absolutePath)
        System.getProperty("bothy.disableVoice")?.let { systemProperty("bothy.disableVoice", it) }
        doFirst {
            testTmp.deleteRecursively()
            testTmp.mkdirs()
        }
    }
}

// The app server's first-party plugins (plugins/): what each module builds with, as in the runtime's own build. Interface
// bodies compile to JVM default methods with DefaultImpls kept beside them, as the app server's own; tests reach the
// runtime's internal seams as the runtime's modules' tests do. Their public API is recorded in api/<module>.api, as
// binary-compatibility-validator dumps it from the classes the module builds (an Android library's release classes,
// Kotlin and Java): apiCheck fails when they differ, apiDump writes it.
subprojects {
    if (projectDir.parentFile != rootProject.file("plugins")) return@subprojects
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
        compilerOptions.jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.ENABLE)
        if (name.endsWith("TestKotlin")) {
            compilerOptions.optIn.add("cc.noharry.agent.spi.InternalAgentRuntimeApi")
            compilerOptions.optIn.add("cc.noharry.agent.spi.ExperimentalAgentRuntimeApi")
        }
    }
    plugins.withId("com.android.library") { registerApiChecks("compileReleaseKotlin", "compileReleaseJavaWithJavac") }
    plugins.withId("com.android.kotlin.multiplatform.library") { registerApiChecks("compileAndroidMain", null) }
    plugins.withId("org.jetbrains.kotlin.jvm") { registerApiChecks("compileKotlin", "compileJava") }
}

/** apiCheck and apiDump of the module's api/<module>.api, from the classes the two compile tasks write. */
fun Project.registerApiChecks(kotlinCompile: String, javaCompile: String? = null) {
    val apiReader = configurations.create("apiReader") {
        isCanBeConsumed = false
    }
    dependencies {
        // What binary-compatibility-validator 0.18.2 reads classes with; follow it when the validator is updated.
        apiReader("org.ow2.asm:asm:9.6")
        apiReader("org.ow2.asm:asm-tree:9.6")
        apiReader("org.jetbrains.kotlin:kotlin-metadata-jvm:${org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion(logger)}")
    }
    val dumpName = "$name.api"
    val built = tasks.register<kotlinx.validation.KotlinApiBuildTask>("apiBuild") {
        // Looked up when the task is configured, after AGP has made the release tasks.
        inputClassesDirs.from(
            tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>(kotlinCompile).flatMap { it.destinationDirectory },
        )
        if (javaCompile != null) {
            inputClassesDirs.from(
                tasks.named<JavaCompile>(javaCompile).flatMap { it.destinationDirectory },
            )
        }
        runtimeClasspath.from(apiReader)
        outputApiFile.set(layout.buildDirectory.file("api/$dumpName"))
    }
    val check = tasks.register<kotlinx.validation.KotlinApiCompareTask>("apiCheck") {
        group = "verification"
        projectApiFile.set(layout.projectDirectory.file("api/$dumpName"))
        generatedApiFile.set(built.flatMap { it.outputApiFile })
    }
    tasks.register<Copy>("apiDump") {
        group = "other"
        from(built.flatMap { it.outputApiFile })
        into(layout.projectDirectory.dir("api"))
    }
    tasks.named("check") { dependsOn(check) }
}

// The plugins stand on their own: their classpaths reach the runtime (its artifacts, or its projects from source) and
// other plugins, never one of Bothy's modules, so plugins/ can be a repository of its own as it is.
val pluginProjects = subprojects.filter { it.projectDir.parentFile == rootProject.file("plugins") }
val testConversationFileRules by tasks.registering(Exec::class) {
    group = "verification"
    commandLine("python3", "-m", "unittest", "discover", "-s", rootProject.file("tools"), "-p", "test_*conversation_file*.py")
}
val checkNoConversationFiles by tasks.registering(Exec::class) {
    group = "verification"
    description = "Plugin conversation state uses the log, with explicit configuration/cache/import exceptions."
    dependsOn(testConversationFileRules)
    commandLine("python3", rootProject.file("tools/check_conversation_files.py"))
}
fun resolvedBoundaryIds(classpath: Configuration): List<String> =
    classpath.incoming.resolutionResult.allComponents.mapNotNull { component ->
        when (val id = component.id) {
            is ProjectComponentIdentifier ->
                if (id.buildTreePath == id.projectPath) id.projectPath else "cc.noharry:${id.projectName}"
            is ModuleComponentIdentifier -> "${id.group}:${id.module}"
            else -> null
        }
    }

// AGP supplies production variants here, including any flavors, without test components.
val appClasspaths = mutableListOf<Pair<Configuration, Configuration>>()
project(":bothy-app") {
    plugins.withId("com.android.application") {
        extensions.getByType<com.android.build.api.variant.ApplicationAndroidComponentsExtension>().onVariants {
            appClasspaths += it.compileConfiguration to it.runtimeConfiguration
        }
    }
}

fun collectClientUiBoundaryViolations(): List<String> {
    val forbiddenProjects = setOf(
        ":bothy-mobile-core", ":bothy-mobile-server", ":bothy-server", ":bothy-app",
        ":bothy-voice", ":bothy-llm", ":bothy-playground", ":bothy-protocol", ":bothy-ios-framework",
        ":agent-app-cards", ":agent-app-pages", ":agent-app-memory",
        ":agent-app-images", ":agent-app-plans", ":agent-app-a2a", ":agent-device-capabilities",
    )
    val forbiddenArtifacts = setOf(
        "cc.noharry:agent-runtime", "cc.noharry:agent-runtime-jvm", "cc.noharry:agent-runtime-android",
        "cc.noharry:agent-app-server", "cc.noharry:agent-app-server-jvm", "cc.noharry:agent-app-server-android",
        "cc.noharry:agent-models", "cc.noharry:agent-models-jvm", "cc.noharry:agent-models-android",
        "cc.noharry:agent-store", "cc.noharry:agent-store-jvm", "cc.noharry:agent-store-android",
        "cc.noharry:agent-kit", "cc.noharry:agent-kit-jvm", "cc.noharry:agent-kit-android",
    )
    val violations = mutableListOf<String>()
    listOf(":bothy-client", ":bothy-ui").forEach { clientPath ->
        project(clientPath).configurations.filter {
            it.isCanBeResolved && (
                it.name.endsWith("CompileClasspath") ||
                    it.name.endsWith("RuntimeClasspath") ||
                    it.name.endsWith("CompileKlibraries")
                )
        }.forEach { cfg ->
            resolvedBoundaryIds(cfg).filter { it in forbiddenProjects || it in forbiddenArtifacts }
                .distinct().forEach { violations += "$clientPath (${cfg.name}) -> $it" }
        }
    }
    return violations
}

fun collectBoundaryViolations(): List<String> {
    val violations = mutableListOf<String>()
    val standaloneModules = listOf(":bothy-playground", ":bothy-voice", ":bothy-llm")
    standaloneModules.forEach { path ->
        val proj = project(path)
        proj.configurations.filter {
            it.isCanBeResolved && (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath"))
        }.forEach { cfg ->
            resolvedBoundaryIds(cfg).filter { id ->
                (id.startsWith(":") && id != path) || id.startsWith("cc.noharry:agent-")
            }.distinct().forEach { violations += "$path (${cfg.name}) -> $it" }
        }
    }

    val mobileForbiddenProjects = setOf(
        ":bothy-voice", ":bothy-llm", ":bothy-playground", ":bothy-protocol", ":bothy-server",
        ":agent-app-plans", ":agent-app-images", ":agent-app-a2a",
    )
    val mobileForbiddenArtifacts = setOf(
        "cc.noharry:agent-app-plans", "cc.noharry:agent-app-images", "cc.noharry:agent-app-a2a",
    )
    listOf(":bothy-mobile-core", ":bothy-mobile-server").forEach { mobilePath ->
        project(mobilePath).configurations.filter {
            it.isCanBeResolved && (it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath") || it.name.endsWith("CompileKlibraries"))
        }.forEach { cfg ->
            resolvedBoundaryIds(cfg).filter { it in mobileForbiddenProjects || it in mobileForbiddenArtifacts }
                .distinct().forEach { violations += "$mobilePath (${cfg.name}) -> $it" }
        }
    }

    violations += collectClientUiBoundaryViolations()

    val appAllowedProjects = setOf(":bothy-app", ":bothy-server", ":bothy-protocol")
    val appMainCompileForbidden = setOf(
        "cc.noharry:agent-runtime", "cc.noharry:agent-app-server", "cc.noharry:agent-models",
        "cc.noharry:agent-store", "cc.noharry:agent-kit",
    )
    appClasspaths.forEach { (compile, runtime) ->
        resolvedBoundaryIds(compile).filter { id ->
            (id.startsWith(":") && id !in appAllowedProjects) || id in appMainCompileForbidden
        }.distinct().forEach { violations += ":bothy-app (${compile.name}) -> $it" }
        // Include inherited declarations (implementation, runtimeOnly, etc.) without traversing the server's graph.
        runtime.allDependencies.withType(ProjectDependency::class.java)
            .map { it.path }.filterNot { it in appAllowedProjects }
            .forEach { violations += ":bothy-app (${runtime.name}) -> $it" }
    }
    return violations.distinct()
}

val checkModuleBoundaries = tasks.register("checkModuleBoundaries") {
    group = "verification"
    description = "Verify standalone modules, mobile server exclusions and app compile and direct runtime dependencies."
    val boundaryViolations = provider { collectBoundaryViolations() }
    inputs.property("boundaryViolations", boundaryViolations)
    doLast {
        val found = boundaryViolations.get()
        check(found.isEmpty()) { "Module boundary violations detected:\n${found.joinToString("\n")}" }
    }
}

val checkPluginsStandAlone by tasks.registering {
    group = "verification"
    description = "The plugins' classpaths reach no Bothy module."
    dependsOn(checkNoConversationFiles, checkModuleBoundaries)
    val allowed = pluginProjects.map { it.path }.toSet()
    val reached = pluginProjects.map { plugin ->
        plugin.provider {
            val classpaths = plugin.configurations.filter {
                it.isCanBeResolved && (
                    it.name.endsWith("CompileClasspath") ||
                        it.name.endsWith("RuntimeClasspath") ||
                        it.name.endsWith("CompileKlibraries")
                    )
            }
            classpaths.flatMap { classpath ->
                // This build's projects, not the runtime's when it is built from source.
                classpath.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ProjectComponentIdentifier }
                    .filter { it.buildTreePath == it.projectPath }.map { it.projectPath }
            }.map { "${plugin.path} -> $it" }
        }
    }
    inputs.property("reached", reached.map { it.get() }.flatten())
    doLast {
        val bothy = reached.flatMap { it.get() }.filter { it.substringAfter(" -> ") !in allowed }.distinct()
        check(bothy.isEmpty()) { "A plugin reaches a module of Bothy's: $bothy" }
    }
}
