import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.13.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}

val agentRuntimeVersion = providers.gradleProperty("agentRuntimeVersion").get()

subprojects {
    group = "cc.noharry.bothy.desktop"
    version = "0.1.0-SNAPSHOT"
    extra["agentRuntimeVersion"] = agentRuntimeVersion

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            jvmToolchain(17)
        }
    }

    tasks.withType<Test>().configureEach {
        val testTmp = project.layout.buildDirectory.dir("tmp/test-tmp/$name").get().asFile
        systemProperty("java.io.tmpdir", testTmp.absolutePath)
        doFirst {
            testTmp.deleteRecursively()
            testTmp.mkdirs()
        }
    }
}

fun resolvedIds(classpath: Configuration): List<String> =
    classpath.incoming.resolutionResult.allComponents.mapNotNull { component ->
        when (val id = component.id) {
            is ProjectComponentIdentifier ->
                if (id.buildTreePath == id.projectPath) id.projectPath else "cc.noharry:${id.projectName}"
            is ModuleComponentIdentifier -> "${id.group}:${id.module}"
            else -> null
        }
    }

val ALLOWED_PROTOCOL_AGENT_MODULES = setOf(
    "cc.noharry:agent-app-protocol",
    "cc.noharry:agent-app-protocol-jvm",
    "cc.noharry:agent-bom",
)
val ALLOWED_PROTOCOL_AGENT_NAMES = setOf("agent-app-protocol", "agent-bom")

fun desktopFrontendViolations(frontend: Project, label: String, allowedExternalBothy: Set<String> = emptySet()): List<String> = buildList {
    frontend.configurations.forEach { cfg ->
        cfg.dependencies.forEach { dep ->
            val forbiddenProject = dep is ProjectDependency &&
                dep.path !in setOf(":bothy-desktop-protocol", ":bothy-desktop-server")
            val forbiddenAgent = dep.group == "cc.noharry" && dep.name !in ALLOWED_PROTOCOL_AGENT_NAMES
            val forbiddenExternalBothy = dep.group == "cc.noharry.bothy" && dep.name !in allowedExternalBothy
            if (forbiddenProject || forbiddenAgent || forbiddenExternalBothy ||
                dep.name in setOf("bothy-desktop-tools", "bothy-desktop-process", "bothy-mobile-core")) {
                add("$label direct dependency on " + dep.name + " via " + cfg.name)
            }
        }
    }
    val forbidden = Regex("""\bcc\.noharry\.(?:agent\.(?!appserver\.protocol\b)|bothy\.(?:mobile\.|server\.|desktop\.(?:tools\.|process\.|server\.(?!DesktopLauncher\b))))""")
    frontend.fileTree("src").matching { include("**/*.kt", "**/*.java", "**/*.kts") }.forEach { source ->
        val code = source.readText().replace("`", "").replace(Regex("""\s*\.\s*"""), ".")
        if (forbidden.containsMatchIn(code)) add("$label bypasses launcher or protocol in " + source.name)
    }
}

val serverAgentImports = setOf(
    "cc.noharry.agent.AgentRuntime",
    "cc.noharry.agent.Approval",
    "cc.noharry.agent.ApprovalPolicy",
    "cc.noharry.agent.ApprovalScope",
    "cc.noharry.agent.ApprovalState",
    "cc.noharry.agent.InputOrigin",
    "cc.noharry.agent.InputPart",
    "cc.noharry.agent.MessagePhase",
    "cc.noharry.agent.Question",
    "cc.noharry.agent.SteerOptions",
    "cc.noharry.agent.TurnInput",
    "cc.noharry.agent.TurnOptions",
    "cc.noharry.agent.TurnStatus",
    "cc.noharry.agent.Usage",
    "cc.noharry.agent.acp.",
    "cc.noharry.agent.appserver.",
    "cc.noharry.agent.kit.",
    "cc.noharry.agent.mcp.",
    "cc.noharry.agent.model.",
    "cc.noharry.agent.models.",
    "cc.noharry.agent.runtime.",
    "cc.noharry.agent.session.",
    "cc.noharry.agent.spi.",
    "cc.noharry.agent.store.",
    "cc.noharry.agent.transport.",
    "cc.noharry.agent.vfs.",
)

val importPart = """(?:[A-Za-z0-9_*]+|`[^`\r\n]+`)"""
val importRe = Regex("""\bimport\s+(?:static\s+)?($importPart(?:\s*\.\s*$importPart)*)""")
// Match literals and comments in source order so comment delimiters inside strings are inert.
val nonCode = Regex("""//[^\r\n]*|/\*[\s\S]*?\*/|"{3}[\s\S]*?"{3,}|"(?:\\.|[^"\\])*+"|'(?:\\.|[^'\\])*+'""")

fun disallowedAgentImports(source: String, allowed: Set<String>): List<String> =
    importRe.findAll(nonCode.replace(source, " "))
        .map { it.groupValues[1].replace("`", "").replace(Regex("""\s+"""), "") }
        .filter { imp ->
            imp.startsWith("cc.noharry.agent.") && allowed.none { prefix ->
                if (prefix.endsWith(".")) imp.startsWith(prefix) else imp == prefix || imp.startsWith("$prefix.")
            }
        }
        .toList()

fun agentImportViolations(module: Project, allowedAgentPrefixes: Set<String>): List<String> = buildList {
    module.fileTree("src/main").matching { include("**/*.kt", "**/*.java") }.forEach { source ->
        for (imp in disallowedAgentImports(source.readText(), allowedAgentPrefixes)) {
            add("${module.path} (${source.name}) imports disallowed SDK namespace: $imp")
        }
    }
}

tasks.register("checkDesktopBoundaries") {
    group = "verification"
    description = "Verify compile and runtime dependency boundaries across desktop modules."
    val violations = provider {
        val found = mutableListOf<String>()

        // L2 protocol: pure wire contract + client over agent-app-protocol; never depends on runtime/store/kit/server/tools/TUI/GUI.
        listOf("compileClasspath", "runtimeClasspath").forEach { cfgName ->
            val cfg = project(":bothy-desktop-protocol").configurations.getByName(cfgName)
            resolvedIds(cfg)
                .filter {
                    it in setOf(":bothy-desktop-tools", ":bothy-desktop-server", ":bothy-tui", ":bothy-desktop-gui") ||
                        (it.startsWith("cc.noharry:agent-") && it !in ALLOWED_PROTOCOL_AGENT_MODULES)
                }
                .distinct()
                .forEach { found += ":bothy-desktop-protocol ($cfgName) -> $it" }
        }

        // L2 tools: host-agnostic, never depends on protocol, server, TUI, or GUI.
        listOf("compileClasspath", "runtimeClasspath").forEach { cfgName ->
            val cfg = project(":bothy-desktop-tools").configurations.getByName(cfgName)
            resolvedIds(cfg)
                .filter { it in setOf(":bothy-desktop-protocol", ":bothy-desktop-server", ":bothy-tui", ":bothy-desktop-gui") }
                .distinct()
                .forEach { found += ":bothy-desktop-tools ($cfgName) -> $it" }
        }

        // L1 server: never depends on TUI or GUI.
        listOf("compileClasspath", "runtimeClasspath").forEach { cfgName ->
            val cfg = project(":bothy-desktop-server").configurations.getByName(cfgName)
            resolvedIds(cfg)
                .filter { it in setOf(":bothy-tui", ":bothy-desktop-gui") }
                .distinct()
                .forEach { found += ":bothy-desktop-server ($cfgName) -> $it" }
        }

        // L0 TUI: compiles only against protocol (agent-app-protocol + bothy-desktop-protocol) and server launcher facade.
        val tuiCompile = project(":bothy-tui").configurations.getByName("compileClasspath")
        resolvedIds(tuiCompile)
            .filter {
                it in setOf(":bothy-desktop-tools", ":bothy-desktop-process", "cc.noharry:bothy-mobile-core", "cc.noharry.bothy:bothy-mobile-core") ||
                    (it.startsWith("cc.noharry:agent-") && it !in ALLOWED_PROTOCOL_AGENT_MODULES)
            }
            .distinct()
            .forEach { found += ":bothy-tui (compileClasspath) -> $it" }
        found += desktopFrontendViolations(project(":bothy-tui"), "TUI")

        // L0 Desktop GUI (when Android KMP composite build is enabled): same protocol-only + DesktopLauncher compile boundary.
        findProject(":bothy-desktop-gui")?.let { gui ->
            val guiCompile = gui.configurations.getByName("compileClasspath")
            resolvedIds(guiCompile)
                .filter {
                    it in setOf(":bothy-desktop-tools", ":bothy-desktop-process", ":bothy-tui", "cc.noharry:bothy-mobile-core", "cc.noharry.bothy:bothy-mobile-core") ||
                        (it.startsWith("cc.noharry:agent-") && it !in ALLOWED_PROTOCOL_AGENT_MODULES)
                }
                .distinct()
                .forEach { found += ":bothy-desktop-gui (compileClasspath) -> $it" }
            found += desktopFrontendViolations(gui, "Desktop GUI", allowedExternalBothy = setOf("bothy-ui", "bothy-client"))
        }

        listOf("compileClasspath", "runtimeClasspath").forEach { cfgName ->
            val cfg = project(":bothy-desktop-process").configurations.getByName(cfgName)
            resolvedIds(cfg).filter { it.startsWith("cc.noharry:agent-") ||
                (it.startsWith(":bothy-") && it != ":bothy-desktop-process") }
                .forEach { found += "Process helper depends on $it" }
        }

        // Zero SQLite across all desktop modules (session storage uses pure-Kotlin .flog; checkpoints use pure-Kotlin JSON + CAS blobs).
        subprojects.forEach { sub ->
            listOf("compileClasspath", "runtimeClasspath").forEach { cfgName ->
                sub.configurations.findByName(cfgName)?.let { cfg ->
                    resolvedIds(cfg)
                        .filter { it.contains("sqlite-jdbc", ignoreCase = true) }
                        .distinct()
                        .forEach { found += "${sub.path} ($cfgName) -> forbidden $it" }
                }
            }
        }

        // Source-level per-layer SDK import allowlists (aligned with former harness.yaml layers).
        found += agentImportViolations(project(":bothy-desktop-server"), serverAgentImports)
        found += agentImportViolations(
            project(":bothy-desktop-protocol"),
            setOf("cc.noharry.agent.appserver.protocol."),
        )
        found += agentImportViolations(
            project(":bothy-desktop-tools"),
            setOf(
                "cc.noharry.agent.kit.",
                "cc.noharry.agent.mcp.",
                "cc.noharry.agent.spi.",
                "cc.noharry.agent.vfs.",
            ),
        )
        found += agentImportViolations(project(":bothy-desktop-process"), emptySet())

        found.distinct()
    }
    inputs.property("violations", violations)
    doLast {
        val store = "cc.noharry.agent.store.SessionStore"
        val sample = "import cc.noharry.`agent`.store.SessionStore as Store; // import $store\n" +
            "/* import $store */ val example = \"import $store\"\n" +
            "val raw = \"\"\"\nimport $store\n\"\"\""
        check(disallowedAgentImports(sample, emptySet()) == listOf(store))
        check(disallowedAgentImports(sample, serverAgentImports).isEmpty())
        check(
            disallowedAgentImports(
                "import cc.noharry.agent.Approval; import cc.noharry.agent.ApprovalExtra; import cc.noharry.agent.*",
                serverAgentImports,
            ) == listOf("cc.noharry.agent.ApprovalExtra", "cc.noharry.agent.*")
        )
        val found = violations.get()
        check(found.isEmpty()) { "Desktop module boundary violations:\n${found.joinToString("\n")}" }
    }
}
