package cc.noharry.bothy.server

import cc.noharry.bothy.hardening.hasMinSdk26
import cc.noharry.bothy.hardening.isProductionSourceSet
import cc.noharry.bothy.hardening.literalEnd
import cc.noharry.bothy.hardening.skipInterpolation
import cc.noharry.bothy.hardening.stripCommentsAndStrings
import cc.noharry.bothy.hardening.stripKotlinComments
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The demo's own release and hygiene checks, which used to sit in the SDK's tests and read this module from there. */
class ReleaseHardeningTest {
    /** The release is not shrunk (owner 2026-10-25: 「不需要混淆」): an open-source demo, its APK as built. */
    @Test
    fun releaseBuildIsUnshrunkOverTheAndroidRuntime() {
        val buildFile = stripKotlinComments(File("build.gradle.kts").readText())
        val appBuild = stripKotlinComments(File("../bothy-app/build.gradle.kts").readText())

        assertTrue(buildFile.contains("cc.noharry:agent-runtime"))
        assertFalse(buildFile.contains("agent-runtime-android"))
        assertTrue(buildFile.contains("sourceCompatibility = JavaVersion.VERSION_17"))
        assertTrue(appBuild.contains("release"))
        assertTrue(appBuild.contains("isMinifyEnabled = false"))
        assertFalse(appBuild.contains("isMinifyEnabled = true"))
    }

    @Test
    fun releaseSmokeActivityReferencesRuntimeApi() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val activity = File("src/main/java/cc/noharry/bothy/server/AgentRuntimeSmokeActivity.java").readText()
        val smoke = File("src/main/java/cc/noharry/bothy/server/AgentRuntimeSmoke.kt").readText()

        assertTrue(manifest.contains("AgentRuntimeSmokeActivity"))
        assertTrue(activity.contains("AgentRuntimeSmoke.runSmoke()"))
        assertTrue(smoke.contains("DefaultAgentRuntime("))
        assertTrue(smoke.contains("runtime.createSession("))
    }

    @Test
    fun noExecutePlanCompatibilityPathRemains() {
        val main = File("src/main")
        val hits = main.walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "java", "json", "md", "txt", "xml") }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { index, line ->
                    PLAN_COMPAT_TOKENS.firstOrNull(line::contains)?.let { "${file.path}:${index + 1}:$it" }
                }
            }
            .toList()
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun providersDeclareExplicitConcurrency() {
        assertProviderDetectorEdgeCases()
        val roots = listOf(File("."), File("../bothy-mobile-core"), File("../bothy-mobile-server")) + pluginModuleDirs()
        val missing = roots.flatMap { productionSourceFiles(it, setOf("kt")) }
            .flatMap { file -> findProvidersMissingConcurrency(file.readText()).map { "${file.path}:$it" } }
        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun internalSdkApisAreNotUsedInMainSources() {
        val hits = allProductionSourceFiles().flatMap { file ->
            val stripped = stripCommentsAndStrings(file.readText())
            INTERNAL_SDK_APIS.filter(stripped::contains).map { "${file.path}:$it" }
        }
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun androidRegexLiteralsEscapeClosingBraces() {
        assertRegexDetectorEdgeCases()
        val violations = allProductionSourceFiles().flatMap { file ->
            findBareClosingBraceRegexes(file.readText()).map { "${file.path}: $it" }
        }
        assertEquals(emptyList<String>(), violations)
    }

    @Test
    fun packagedModelProviderProfilesContainNoApiKeys() {
        val assetRoots = listOf(File("src"), File("../bothy-app/src"), File("../bothy-mobile-server/src"))
        val assets = assetRoots.filter { it.isDirectory }.flatMap { srcDir ->
            srcDir.listFiles().orEmpty()
                .filter { it.isDirectory && isProductionSourceSet(it.name) }
                .map { File(it, "assets/model-provider-profiles.json") }
                .filter { it.isFile }
        }
        assertTrue("Expected at least one packaged model-provider-profiles.json", assets.isNotEmpty())
        val populated = assets.flatMap { asset ->
            val profiles = Json.parseToJsonElement(asset.readText()).jsonObject["profiles"]!!.jsonArray
            assertTrue("Expected at least one profile in ${asset.path}", profiles.isNotEmpty())
            profiles.mapNotNull { entry ->
                val obj = entry.jsonObject
                val key = obj["apiKey"]?.jsonPrimitive?.content.orEmpty().trim()
                if (key.isNotEmpty()) "${asset.path}:${obj["id"]?.jsonPrimitive?.content ?: "<unknown>"}" else null
            }
        }
        assertEquals("Packaged provider profiles must never carry API keys", emptyList<String>(), populated)
    }

    @Test
    fun runtimeModulesUseMinSdk26AndNoDesugaring() {
        assertMinSdkAndDesugaringEdgeCases()
        val runtimeBuildFiles = listOf(
            File("build.gradle.kts"),
            File("../bothy-app/build.gradle.kts"),
            File("../bothy-mobile-core/build.gradle.kts"),
            File("../bothy-mobile-server/build.gradle.kts"),
            File("../bothy-client/build.gradle.kts"),
            File("../bothy-ui/build.gradle.kts"),
            File("../bothy-mobile-android/build.gradle.kts"),
        ) + pluginModuleDirs().map { File(it, "build.gradle.kts") }.filter { it.isFile }
        for (file in runtimeBuildFiles) {
            assertTrue("${file.path} must declare minSdk = 26", hasMinSdk26(file.readText()))
        }
        val allGradleFiles = File("..").walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" }
            .filter { it.isFile && it.name.endsWith(".gradle.kts") }
            .toList()
        val desugaringHits = allGradleFiles.filter { hasActiveDesugaring(it.readText()) }.map { it.path }
        assertEquals("1.0.0 modules (minSdk 26) must not use coreLibraryDesugaring", emptyList<String>(), desugaringHits)
    }

    @Test
    fun bothyServerOnlyExposesBothyServerAndManifestComponents() {
        assertEquals(
            listOf("a.b.Leaked", "a.b.Other"),
            findTopLevelPublicDeclarations(
                """
                package a.b
                @Deprecated("old") class Leaked
                @Deprecated("old") internal class Hidden
                @Deprecated(
                    "old", ReplaceWith("new()")
                ) class Other
                """.trimIndent(),
                isJava = false,
            ),
        )
        assertEquals(
            listOf("a.b.Leaked", "a.b.plus", "a.b.`my op`", "a.b.SecondOnLine", "cc.noharry.bothy.server.other.BothyServer"),
            findTopLevelPublicDeclarations(
                "package a.b\ninternal data class Ok(\n    val field: Int,\n)\nclass Leaked\noperator fun plus(x: Int) = x\ninfix fun `my op`(x: Int) = x\ninternal class Safe; class SecondOnLine\n",
                isJava = false,
            ) + findTopLevelPublicDeclarations(
                "package cc.noharry.bothy.server.other\nclass BothyServer\n",
                isJava = false,
            ),
        )
        val allowedPublic = setOf(
            "cc.noharry.bothy.server.server.BothyServer",
            "cc.noharry.bothy.server.AgentRuntimeSmokeActivity",
            "cc.noharry.bothy.server.TextBroadcastReceiver",
            "cc.noharry.bothy.server.plans.PlanNoticeReceiver",
            "cc.noharry.bothy.server.voice.VoiceForegroundService",
        )
        val serverSources = productionSourceFiles(File("."))
        assertTrue("Expected non-empty bothy-server production sources", serverSources.isNotEmpty())
        val violations = serverSources.flatMap { file ->
            findTopLevelPublicDeclarations(file.readText(), file.extension == "java")
                .filter { it !in allowedPublic }
                .map { "${file.path}:$it" }
        }
        assertEquals("bothy-server production sources must keep all non-manifest implementations internal", emptyList<String>(), violations)
    }

    @Test
    fun bothyAppMainOnlyImportsProtocolAndBothyServer() {
        assertEquals(
            listOf("cc.noharry.agent.store.SessionStore"),
            extractImports("import cc.noharry.`agent`.`store`.SessionStore as Store"),
        )
        assertEquals(
            listOf("a.B", "c.D", "cc.noharry.agent.store.SessionStore"),
            extractImports("import a.B; import c . D ; import cc.noharry. agent.store.SessionStore;"),
        )
        val appSources = productionSourceFiles(File("../bothy-app"))
        assertTrue("Expected non-empty bothy-app production sources", appSources.isNotEmpty())
        val violations = appSources.flatMap { file ->
            extractImports(file.readText()).mapNotNull { imp ->
                val forbiddenAgent = imp.startsWith("cc.noharry.agent.") && !imp.startsWith("cc.noharry.agent.appserver.protocol.")
                val forbiddenServer = imp.startsWith("cc.noharry.bothy.server.") && imp != "cc.noharry.bothy.server.server.BothyServer"
                if (forbiddenAgent || forbiddenServer) "${file.path}:$imp" else null
            }
        }
        assertEquals("bothy-app production sources must talk to server strictly via protocol and BothyServer", emptyList<String>(), violations)
    }

    @Test
    fun bothyServerNeverImportsAppOrCompose() {
        val serverSources = productionSourceFiles(File("."))
        assertTrue("Expected non-empty bothy-server production sources", serverSources.isNotEmpty())
        val violations = serverSources.flatMap { file ->
            extractImports(file.readText()).mapNotNull { imp ->
                if (imp.startsWith("cc.noharry.bothy.app.") || imp.startsWith("androidx.compose.")) "${file.path}:$imp" else null
            }
        }
        assertEquals("bothy-server must never import bothy-app or Compose", emptyList<String>(), violations)
    }

    @Test
    fun moduleAndPluginNamespaceIsolationIsEnforced() {
        val expectedPlugins = setOf(
            "agent-app-cards",
            "agent-app-pages",
            "agent-app-memory",
            "agent-app-images",
            "agent-app-plans",
            "agent-app-a2a",
            "agent-device-capabilities",
        )
        val actualPlugins = pluginModuleDirs().map { it.name }.toSet()
        assertEquals("Expected exact first-party plugin set", expectedPlugins, actualPlugins)

        val bothyModules = mapOf(
            "bothy-server" to File("."),
            "bothy-app" to File("../bothy-app"),
            "bothy-mobile-core" to File("../bothy-mobile-core"),
            "bothy-mobile-server" to File("../bothy-mobile-server"),
            "bothy-client" to File("../bothy-client"),
            "bothy-ui" to File("../bothy-ui"),
            "bothy-ios-framework" to File("../bothy-ios-framework"),
            "bothy-mobile-android" to File("../bothy-mobile-android"),
            "bothy-protocol" to File("../bothy-protocol"),
            "bothy-voice" to File("../bothy-voice"),
            "bothy-llm" to File("../bothy-llm"),
            "bothy-playground" to File("../bothy-playground"),
        )
        val allModules = bothyModules + pluginModuleDirs().associateBy { it.name }
        val serverAndMobile = setOf("bothy-server", "bothy-mobile-core", "bothy-mobile-server")
        val androidServers = setOf("bothy-server", "bothy-mobile-server")
        val isolationRules = listOf(
            NamespaceRule("cc.noharry.bothy.", bothyModules.keys),
            NamespaceRule("cc.noharry.bothy.app.", setOf("bothy-app")),
            NamespaceRule(
                "cc.noharry.bothy.server.",
                setOf("bothy-server"),
                facadeModules = setOf("bothy-app"),
                facadeImports = setOf("cc.noharry.bothy.server.server.BothyServer"),
            ),
            NamespaceRule("cc.noharry.bothy.mobile.server.", setOf("bothy-mobile-server", "bothy-mobile-android")),
            NamespaceRule("cc.noharry.bothy.mobile.core.", setOf("bothy-mobile-core", "bothy-mobile-server", "bothy-ios-framework")),
            NamespaceRule("cc.noharry.bothy.ios.", setOf("bothy-ios-framework")),
            NamespaceRule("cc.noharry.bothy.voice.", setOf("bothy-voice", "bothy-server")),
            NamespaceRule("cc.noharry.bothy.llm.", setOf("bothy-llm", "bothy-server")),
            NamespaceRule("cc.noharry.bothy.playground.", setOf("bothy-playground")),
            NamespaceRule("cc.noharry.agent.store.", serverAndMobile + "agent-app-pages"),
            NamespaceRule("cc.noharry.agent.appserver.core.", serverAndMobile + expectedPlugins),
            NamespaceRule("cc.noharry.agent.runtime.", serverAndMobile + expectedPlugins),
            NamespaceRule("cc.noharry.agent.spi.", serverAndMobile + expectedPlugins),
            NamespaceRule("cc.noharry.agent.mcp.", setOf("bothy-server") + expectedPlugins),
            NamespaceRule("cc.noharry.agent.model.", setOf("bothy-server") + expectedPlugins),
            NamespaceRule("cc.noharry.agent.models.", serverAndMobile),
            NamespaceRule("cc.noharry.agent.transport.", setOf("bothy-server") + expectedPlugins),
            NamespaceRule("cc.noharry.agent.appserver.server.", androidServers + expectedPlugins),
            NamespaceRule("cc.noharry.agent.appserver.runtime.", androidServers + expectedPlugins),
            NamespaceRule("cc.noharry.agent.appserver.tools.", androidServers + expectedPlugins),
            NamespaceRule("cc.noharry.agent.appserver.models.", serverAndMobile),
            NamespaceRule("cc.noharry.agent.appserver.a2ui.", serverAndMobile + "agent-app-cards"),
            NamespaceRule("cc.noharry.agent.androiduse.", androidServers),
            NamespaceRule("cc.noharry.agent.device.", androidServers + "agent-device-capabilities"),
            NamespaceRule("cc.noharry.agent.appserver.pages.", serverAndMobile + "agent-app-pages"),
            NamespaceRule("cc.noharry.agent.appserver.memory.", serverAndMobile + "agent-app-memory"),
            NamespaceRule("cc.noharry.agent.appserver.image.", setOf("bothy-server", "agent-app-images")),
            NamespaceRule("cc.noharry.agent.appserver.plans.", setOf("bothy-server", "agent-app-plans")),
            NamespaceRule("cc.noharry.agent.appserver.a2a.", setOf("bothy-server", "agent-app-a2a")),
            NamespaceRule("cc.noharry.agent.a2a.", setOf("bothy-server", "agent-app-a2a")),
        )

        val violations = mutableListOf<String>()
        for ((moduleName, dir) in allModules) {
            val sources = productionSourceFiles(dir)
            assertTrue("Expected non-empty production sources for $moduleName", sources.isNotEmpty())
            for (file in sources) {
                for (imp in extractImports(file.readText())) {
                    for (rule in isolationRules) {
                        if (!imp.startsWith(rule.prefix)) continue
                        val allowed = moduleName in rule.allowedModules ||
                            (moduleName in rule.facadeModules && imp in rule.facadeImports)
                        if (!allowed) {
                            violations += "$moduleName (${file.name}) -> $imp violates ${rule.prefix} isolation"
                        }
                    }
                }
            }
        }
        assertEquals("Android module and plugin namespace isolation violations", emptyList<String>(), violations)
    }

    @Test
    fun androidLayerSdkImportAllowlistsAreEnforced() {
        fun matchesAllowlist(imp: String, allowed: Set<String>): Boolean =
            allowed.any { prefix ->
                if (prefix.endsWith(".")) imp.startsWith(prefix) else imp == prefix || imp.startsWith("$prefix.")
            }

        val protocolOnly = setOf("cc.noharry.agent.appserver.protocol.")
        val moduleAllowlists: List<Pair<String, Pair<List<File>, Set<String>>>> = listOf(
            "bothy-app" to (productionSourceFiles(File("../bothy-app")) to protocolOnly),
            "bothy-mobile-android" to (productionSourceFiles(File("../bothy-mobile-android")) to emptySet()),
            "bothy-ios-framework" to (productionSourceFiles(File("../bothy-ios-framework")) to emptySet()),
            "bothy-ui" to (productionSourceFiles(File("../bothy-ui")) to protocolOnly),
            "bothy-client" to (productionSourceFiles(File("../bothy-client")) to protocolOnly),
            "bothy-protocol" to (productionSourceFiles(File("../bothy-protocol")) to protocolOnly),
            "bothy-voice" to (productionSourceFiles(File("../bothy-voice")) to emptySet()),
            "bothy-llm" to (productionSourceFiles(File("../bothy-llm")) to emptySet()),
            "bothy-playground" to (productionSourceFiles(File("../bothy-playground")) to emptySet()),
            "bothy-mobile-core/commonMain" to (
                File("../bothy-mobile-core/src/commonMain").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList() to setOf(
                    "cc.noharry.agent.ApprovalPolicy",
                    "cc.noharry.agent.appserver.",
                    "cc.noharry.agent.kit.",
                    "cc.noharry.agent.models.",
                    "cc.noharry.agent.session.",
                    "cc.noharry.agent.spi.",
                    "cc.noharry.agent.store.",
                    "cc.noharry.agent.vfs.",
                )
            ),
            "bothy-mobile-core/iosMain" to (
                File("../bothy-mobile-core/src/iosMain").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList() to setOf(
                    "cc.noharry.agent.appserver.",
                    "cc.noharry.agent.store.",
                )
            ),
            "bothy-mobile-core/jvmMain" to (
                File("../bothy-mobile-core/src/jvmMain").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList() to setOf(
                    "cc.noharry.agent.appserver.",
                    "cc.noharry.agent.kit.",
                    "cc.noharry.agent.spi.",
                    "cc.noharry.agent.store.",
                    "cc.noharry.agent.vfs.",
                )
            ),
            "bothy-mobile-server" to (
                productionSourceFiles(File("../bothy-mobile-server")) to setOf(
                    "cc.noharry.agent.androiduse.",
                    "cc.noharry.agent.appserver.",
                    "cc.noharry.agent.device.",
                    "cc.noharry.agent.kit.",
                    "cc.noharry.agent.session.",
                    "cc.noharry.agent.spi.",
                    "cc.noharry.agent.store.",
                    "cc.noharry.agent.vfs.",
                )
            ),
            "bothy-server" to (
                productionSourceFiles(File(".")) to setOf(
                    "cc.noharry.agent.AgentRuntime",
                    "cc.noharry.agent.ApprovalPolicy",
                    "cc.noharry.agent.TurnStatus",
                    "cc.noharry.agent.a2a.",
                    "cc.noharry.agent.androiduse.",
                    "cc.noharry.agent.appserver.",
                    "cc.noharry.agent.device.",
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
            ),
        )

        val violations = mutableListOf<String>()
        for ((layer, pair) in moduleAllowlists) {
            val (files, allowed) = pair
            assertTrue("Expected non-empty sources for layer $layer", files.isNotEmpty())
            for (file in files) {
                for (imp in extractImports(file.readText())) {
                    if (imp.startsWith("cc.noharry.agent.") && !matchesAllowlist(imp, allowed)) {
                        violations += "$layer (${file.name}) imports disallowed SDK symbol: $imp"
                    }
                }
            }
        }
        assertEquals("Per-layer SDK import allowlist violations", emptyList<String>(), violations)
    }

    private data class NamespaceRule(
        val prefix: String,
        val allowedModules: Set<String>,
        val facadeModules: Set<String> = emptySet(),
        val facadeImports: Set<String> = emptySet(),
    )

    private fun extractImports(source: String): List<String> =
        IMPORT_STMT_RE.findAll(stripCommentsAndStrings(source))
            .map { it.groupValues[1].replace("`", "").replace(Regex("""\s+"""), "") }
            .filter { it.isNotEmpty() }
            .toList()

    private fun findTopLevelPublicDeclarations(source: String, isJava: Boolean): List<String> {
        val stripped = stripCommentsAndStrings(source)
        val pkg = PACKAGE_DECL_RE.find(stripped)?.groupValues?.get(1)?.replace(Regex("""\s+"""), "").orEmpty()
        fun qualify(name: String): String = if (pkg.isEmpty()) name else "$pkg.$name"
        val out = mutableListOf<String>()
        var braceDepth = 0
        var parenDepth = 0

        fun inspectTopStatement(stmt: String) {
            val trimmed = stmt.trim().replace(LEADING_ANNOTATIONS_RE, "")
            if (trimmed.isEmpty() || trimmed.startsWith("package ") || trimmed.startsWith("import ")) return
            if (isJava) {
                JAVA_PUBLIC_TYPE_RE.find(trimmed)?.let { out += qualify(it.groupValues[1]) }
            } else {
                KOTLIN_TOP_DECL_RE.find(trimmed)?.let { m ->
                    val mods = m.groupValues[1]
                    if ("internal" !in mods && "private" !in mods && "protected" !in mods) {
                        out += qualify(m.groupValues[2])
                    }
                }
            }
        }

        val currentStmt = StringBuilder()
        for (rawLine in stripped.lines()) {
            for (ch in rawLine) {
                if (ch == ';' && braceDepth == 0 && parenDepth == 0) {
                    inspectTopStatement(currentStmt.toString())
                    currentStmt.setLength(0)
                    continue
                }
                // Preserve the outer () across lines, masking nested annotation/constructor arguments.
                if (braceDepth == 0 && (parenDepth == 0 || (ch == ')' && parenDepth == 1))) {
                    currentStmt.append(ch)
                }
                when (ch) {
                    '{' -> braceDepth++
                    '}' -> if (braceDepth > 0) braceDepth--
                    '(' -> parenDepth++
                    ')' -> if (parenDepth > 0) parenDepth--
                }
            }
            if (parenDepth == 0 && currentStmt.isNotEmpty()) {
                inspectTopStatement(currentStmt.toString())
                currentStmt.setLength(0)
            }
        }
        return out
    }

    private fun assertProviderDetectorEdgeCases() {
        val masked = """
            class Good : ToolProvider { override val providerConcurrency = 1 }
            class Bad : ToolProvider { /* /* override val providerConcurrency = 1 */ */ val s = "override val providerConcurrency" }
            abstract class Base : ModelClient { fun f() {} }
        """.trimIndent()
        assertEquals(listOf("Bad"), findProvidersMissingConcurrency(masked))
    }

    @Test
    fun providersCanDeclareConcurrencyInThePrimaryConstructor() {
        val source = "class C(override val providerConcurrency: Int) : ModelClient"
        assertEquals(emptyList<String>(), findProvidersMissingConcurrency(source))
    }

    @Test
    fun nestedTypesCannotSupplyConcurrencyForTheOuterProvider() {
        val source = """
            object Outer : ToolProvider {
                class Child(override val providerConcurrency: Int) : ToolProvider
                object Other : ModelClient { override val providerConcurrency = 1 }
            }
        """.trimIndent()
        assertEquals(listOf("Outer"), findProvidersMissingConcurrency(source))
    }

    @Test
    fun delegatedProvidersCannotBorrowTheFollowingDeclarationBody() {
        val source = """
            class X(d: ToolProvider) : ToolProvider by d
            class Y : ToolProvider { override val providerConcurrency = 1 }
            class Z(d: ToolProvider) : ToolProvider by d
        """.trimIndent()
        assertEquals(listOf("X", "Z"), findProvidersMissingConcurrency(source))
    }

    @Test
    fun productionSourcesExcludeOnlyReservedTestPrefixes() {
        listOf("betaTest", "testing", "androidTester").forEach { assertTrue(it, isProductionSourceSet(it)) }
        listOf(
            "test",
            "androidTest",
            "androidUnitTest",
            "androidHostTest",
            "commonTest",
            "jvmTest",
            "iosTest",
            "screenshotTest",
            "testFixtures",
            "unitTest",
        ).forEach {
            assertFalse(it, isProductionSourceSet(it))
            assertFalse(it, isProductionSourceSet(it + "Debug"))
        }
    }

    @Test
    fun rawClosingQuoteRunsLeaveFollowingCodeVisible() {
        val source = "val text = \"\"\"\"session.create\"\"\"\"\nInternalAgentRuntimeApi"
        assertTrue(stripCommentsAndStrings(source).contains("InternalAgentRuntimeApi"))
    }

    private fun assertRegexDetectorEdgeCases() {
        val pattern = """${'$'}{Regex.escape(key ?: "")}}"""
        assertEquals(listOf(pattern), findBareClosingBraceRegexes("""Regex(pattern = "$pattern")"""))
        assertEquals(listOf(pattern), findBareClosingBraceRegexes("\"$pattern\".toRegex()"))
        val nested = """${'$'}{run { Regex.escape(key ?: "}") }}"""
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""Regex("$nested")"""))
        assertEquals(listOf("foo}"), findBareClosingBraceRegexes("""val r = Regex(pattern = "foo}")"""))
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""val r = Regex("${'$'}{Regex.escape(value)}")"""))
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""val r = Regex("[a[b]}]")"""))
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""// val r = Regex("foo}")"""))
    }

    private fun assertMinSdkAndDesugaringEdgeCases() {
        assertTrue(hasMinSdk26("// minSdk = 21\nandroid { minSdk = 26 /* API */ }"))
        assertFalse(hasMinSdk26("val example = \"minSdk = 26\""))
        for (invalid in listOf("21", "27", "(21)", "26 - 2", "26.plus(1)", "26\n.minus(2)", "platformVersion")) {
            assertFalse(invalid, hasMinSdk26("minSdk = 26; minSdk = $invalid"))
        }
        assertFalse(hasActiveDesugaring("// no coreLibraryDesugaring here\nminSdk = 26\n"))
        assertTrue(hasActiveDesugaring("coreLibraryDesugaring(\"com.android.tools:desugar_jdk_libs:2.0.4\")\n"))
    }

    private fun pluginModuleDirs(): List<File> =
        File("../plugins").listFiles().orEmpty().filter { it.isDirectory }

    private fun productionSourceFiles(moduleDir: File, exts: Set<String> = setOf("kt", "java")): List<File> {
        val src = File(moduleDir, "src")
        if (!src.isDirectory) return emptyList()
        return src.listFiles().orEmpty()
            .filter { it.isDirectory && isProductionSourceSet(it.name) }
            .flatMap { variantDir ->
                variantDir.walkTopDown().filter { it.isFile && it.extension in exts }.toList()
            }
    }

    private fun allProductionSourceFiles(): List<File> {
        val modules = listOf(
            File("."),
            File("../bothy-app"),
            File("../bothy-mobile-core"),
            File("../bothy-mobile-server"),
            File("../bothy-client"),
            File("../bothy-ui"),
            File("../bothy-ios-framework"),
            File("../bothy-mobile-android"),
            File("../bothy-protocol"),
            File("../bothy-voice"),
            File("../bothy-llm"),
            File("../bothy-playground"),
        ) + pluginModuleDirs()
        return modules.flatMap { productionSourceFiles(it) }
    }

    private fun hasActiveDesugaring(gradleText: String): Boolean =
        stripKotlinComments(gradleText).contains("coreLibraryDesugaring")

    private fun findProvidersMissingConcurrency(source: String): List<String> {
        val code = stripCommentsAndStrings(source)
        val missing = mutableListOf<String>()
        for (match in TYPE_DECL_RE.findAll(code)) {
            val modifiers = match.groupValues[1]
            if (Regex("""\babstract\b""").containsMatchIn(modifiers)) continue
            val name = match.groupValues[3].ifEmpty { "<anonymous>" }
            val start = match.range.last + 1
            val colonIdx = skipPrimaryCtorToColon(code, start) ?: continue
            val bodyStart = headerEnd(code, colonIdx)
            val supertypes = code.substring(colonIdx + 1, bodyStart)
            if (PROVIDER_INTERFACES.none { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(supertypes) }) continue
            if (hasDirectOverride(code, start, colonIdx, targetDepth = 1)) continue
            if (code.getOrNull(bodyStart) != '{' ||
                !hasDirectOverride(code, bodyStart + 1, code.length, targetDepth = 0)
            ) missing += name
        }
        return missing
    }

    private fun skipPrimaryCtorToColon(code: String, start: Int): Int? {
        var i = start
        var paren = 0
        var angle = 0
        while (i < code.length) {
            when (code[i]) {
                '(' -> paren++
                ')' -> if (paren > 0) paren--
                '<' -> if (paren == 0) angle++
                '>' -> if (paren == 0 && angle > 0) angle--
                ':' -> if (paren == 0 && angle == 0) return i
                '{', '}', ';', '=' -> if (paren == 0 && angle == 0) return null
                '\n' -> if (paren == 0 && angle == 0 && NEXT_DECLARATION.matchesAt(code, i)) return null
            }
            i++
        }
        return null
    }

    private fun headerEnd(code: String, start: Int): Int {
        var i = start
        var paren = 0
        while (i < code.length) {
            when (code[i]) {
                '(' -> paren++
                ')' -> if (paren > 0) paren-- else return i
                '{' -> if (paren == 0) return i
                ';', '}' -> if (paren == 0) return i
                '\n' -> if (paren == 0 && NEXT_DECLARATION.matchesAt(code, i)) return i
            }
            i++
        }
        return code.length
    }

    private fun hasDirectOverride(code: String, start: Int, end: Int, targetDepth: Int): Boolean {
        var depth = 0
        for (i in start until end) {
            when (code[i]) {
                '(', '{' -> depth++
                ')', '}' -> if (--depth < 0) return false
                'o' -> if (depth == targetDepth && OVERRIDE_CONCURRENCY_RE.matchesAt(code, i)) return true
            }
        }
        return false
    }

    private fun findBareClosingBraceRegexes(source: String): List<String> {
        val code = stripKotlinComments(source)
        val patterns = mutableListOf<String>()
        for (match in REGEX_CALL_START_RE.findAll(code)) {
            val argStart = skipNamedPatternArg(code, match.range.last + 1)
            val literal = readStringLiteralAt(code, argStart) ?: continue
            if (hasUnescapedBareClosingBrace(literal)) patterns += literal
        }
        var i = 0
        while (i < code.length) {
            if (code[i] == '"' || code[i] == '\'') {
                val end = literalEnd(code, i)
                if (code[i] == '"' && TO_REGEX_RE.matchesAt(code, end)) {
                    val literal = readStringLiteralAt(code, i)
                    if (literal != null && hasUnescapedBareClosingBrace(literal)) patterns += literal
                }
                i = end
            } else {
                i++
            }
        }
        return patterns
    }

    private fun skipNamedPatternArg(code: String, start: Int): Int {
        var i = start
        while (i < code.length && code[i].isWhitespace()) i++
        val named = Regex("""pattern\s*=\s*""").matchAt(code, i)
        return if (named != null) named.range.last + 1 else i
    }

    private fun readStringLiteralAt(source: String, startIndex: Int): String? {
        var i = startIndex
        while (i < source.length && source[i].isWhitespace()) i++
        if (i >= source.length || source[i] != '"') return null
        if (source.startsWith("\"\"\"", i)) {
            val end = literalEnd(source, i) - 3
            return if (end >= i + 3) source.substring(i + 3, end) else null
        }
        val out = StringBuilder()
        i++
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\\' && i + 1 < source.length) {
                val next = source[i + 1]
                if (next == '\\' || next == '"') out.append(next) else out.append('\\').append(next)
                i += 2
                continue
            }
            if (source.startsWith("\${", i)) {
                val end = skipInterpolation(source, i + 2)
                out.append(source, i, end)
                i = end
                continue
            }
            if (ch == '"') return out.toString()
            out.append(ch)
            i++
        }
        return null
    }

    private fun hasUnescapedBareClosingBrace(pattern: String): Boolean {
        var i = 0
        var charClassDepth = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                i = advanceRegexEscape(pattern, i)
                continue
            }
            if (ch == '$' && i + 1 < pattern.length && pattern[i + 1] == '{') {
                i = skipInterpolation(pattern, i + 2)
                continue
            }
            if (ch == '[') {
                charClassDepth++
                i++
                if (i < pattern.length && pattern[i] == '^') i++
                if (i < pattern.length && pattern[i] == ']') i++
                continue
            }
            if (ch == ']' && charClassDepth > 0) {
                charClassDepth--
                i++
                continue
            }
            if (charClassDepth == 0 && ch == '{') {
                val quant = QUANTIFIER_RE.matchAt(pattern, i)
                if (quant != null) { i = quant.range.last + 1; continue }
            }
            if (charClassDepth == 0 && ch == '}') return true
            i++
        }
        return false
    }

    private fun advanceRegexEscape(pattern: String, slashIdx: Int): Int {
        if (slashIdx + 1 >= pattern.length) return slashIdx + 1
        val next = pattern[slashIdx + 1]
        if (next == 'Q') {
            val end = pattern.indexOf("\\E", slashIdx + 2)
            return if (end >= 0) end + 2 else pattern.length
        }
        if ((next == 'p' || next == 'P') && slashIdx + 2 < pattern.length && pattern[slashIdx + 2] == '{') {
            val end = pattern.indexOf('}', slashIdx + 3)
            if (end > 0) return end + 1
        }
        return slashIdx + 2
    }
}

private val PLAN_COMPAT_TOKENS = listOf("execute_plan", "COMPAT_PLAN", "PlanExecutor", "PendingPlan")
private val PROVIDER_INTERFACES = listOf("ModelClient", "ToolProvider", "ExecEngine", "McpClientProvider")
private val INTERNAL_SDK_APIS = listOf("InternalAppServerApi", "InternalAgentRuntimeApi")
private val TYPE_DECL_RE = Regex("""(?<!:)\b((?:(?:public|private|internal|protected|open|final|abstract|sealed|data|inner|value|enum)\s+)*)(class|object)\b(?:\s+(\w+))?""")
private val NEXT_DECLARATION = Regex("""\s*(?:@|(?:\w+\s+)*(?:class|object|interface|fun|val|var|typealias)\b)""")
private val OVERRIDE_CONCURRENCY_RE = Regex("""\boverride\s+val\s+providerConcurrency\b""")
private val REGEX_CALL_START_RE = Regex("""(?:Regex|Pattern\.compile)\s*\(""")
private val TO_REGEX_RE = Regex("""\s*\.toRegex\(""")
private val QUANTIFIER_RE = Regex("""\{\d+(?:,\d*)?\}""")
private val PACKAGE_DECL_RE = Regex("""(?m)^\s*package\s+([A-Za-z0-9_.\s]+?)(?:\s*;|\s*$)""")
private const val IMPORT_PART = """(?:[A-Za-z0-9_*]+|`[^`\r\n]+`)"""
private val IMPORT_STMT_RE = Regex("""\bimport\s+(?:static\s+)?($IMPORT_PART(?:\s*\.\s*$IMPORT_PART)*)""")
private val LEADING_ANNOTATIONS_RE = Regex("""^(?:@[A-Za-z_][A-Za-z0-9_.]*(?:\([^)]*\))?\s+)+""")
private val JAVA_PUBLIC_TYPE_RE = Regex("""^public\s+(?:(?:final|abstract|static|sealed|non-sealed)\s+)*(?:class|interface|enum|record)\s+(\w+)""")
private val KOTLIN_TOP_DECL_RE = Regex("""^((?:(?:public|private|internal|protected|open|final|abstract|sealed|data|value|enum|inline|suspend|operator|infix|tailrec|expect|actual|const|lateinit|annotation|external)\s+)*)(?:class|object|interface|fun|val|var|typealias)\s+(?:<[^>]+>\s+)?(?:[A-Za-z0-9_.<>?]+\.)?(`[^`\r\n]+`|\w+)""")
