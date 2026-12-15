package cc.noharry.bothy.server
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
        val buildFile = File("build.gradle.kts").readText()
        val appBuild = File("../bothy-app/build.gradle.kts").readText()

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

        assertTrue(manifest.contains("AgentRuntimeSmokeActivity"))
        assertTrue(activity.contains("AgentRuntimeBuilder.create().model(new FixtureModelClient()).build()"))
        assertTrue(activity.contains("runtime.resumeThread("))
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
        val roots = listOf(File("src/main"), File("../bothy-mobile-server/src/main")) + pluginMainDirs()
        val missing = roots.filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .filter { file -> implementsProvider(file.readText()) }
            .filterNot { file -> file.readText().contains("override val providerConcurrency") }
            .map { it.path }
        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun internalSdkApisAreNotUsedInMainSources() {
        val hits = allMainSourceFiles().flatMap { file ->
            val stripped = stripComments(file.readText())
            INTERNAL_SDK_APIS.filter(stripped::contains).map { "${file.path}:$it" }
        }
        assertEquals(emptyList<String>(), hits)
    }

    @Test
    fun androidRegexLiteralsEscapeClosingBraces() {
        assertTrue(hasUnescapedBareClosingBrace("foo}bar"))
        assertFalse(hasUnescapedBareClosingBrace("""foo\}bar\d{1,2}\p{L}"""))
        val violations = allMainSourceFiles().flatMap { file ->
            findBareClosingBraceRegexes(file.readText()).map { "${file.path}: $it" }
        }
        assertEquals(emptyList<String>(), violations)
    }

    @Test
    fun packagedModelProviderProfilesContainNoApiKeys() {
        val asset = File("src/main/assets/model-provider-profiles.json")
        assertTrue("Missing ${asset.path}", asset.isFile)
        val profiles = Json.parseToJsonElement(asset.readText()).jsonObject["profiles"]!!.jsonArray
        assertTrue("Expected at least one packaged profile", profiles.isNotEmpty())
        val populated = profiles.mapNotNull { entry ->
            val obj = entry.jsonObject
            val key = obj["apiKey"]?.jsonPrimitive?.content.orEmpty().trim()
            if (key.isNotEmpty()) obj["id"]?.jsonPrimitive?.content ?: "<unknown>" else null
        }
        assertEquals("Packaged provider profiles must never carry API keys", emptyList<String>(), populated)
    }

    @Test
    fun runtimeModulesUseMinSdk26AndNoDesugaring() {
        val runtimeBuildFiles = listOf(
            File("build.gradle.kts"),
            File("../bothy-app/build.gradle.kts"),
            File("../bothy-mobile-server/build.gradle.kts"),
            File("../../flutter/android/app/build.gradle.kts"),
        ) + File("../plugins").listFiles().orEmpty()
            .filter { it.isDirectory }
            .map { File(it, "build.gradle.kts") }
            .filter { it.isFile }
        val minSdkRe = Regex("""minSdk\s*=\s*(\d+)""")
        for (file in runtimeBuildFiles) {
            val text = file.readText()
            val minSdk = minSdkRe.find(text)?.groupValues?.get(1)?.toInt()
            assertTrue("${file.path} must declare minSdk >= 26 (found $minSdk)", minSdk != null && minSdk >= 26)
        }
        val allGradleFiles = (File("..").walkTopDown() + File("../../flutter/android").walkTopDown())
            .filter { it.isFile && it.name.endsWith(".gradle.kts") && "/build/" !in it.path.replace('\\', '/') }
            .toList()
        val desugaringHits = allGradleFiles.filter { it.readText().contains("coreLibraryDesugaring") }.map { it.path }
        assertEquals("1.0.0 modules (minSdk 26) must not use coreLibraryDesugaring", emptyList<String>(), desugaringHits)
    }

    private fun pluginMainDirs(): List<File> =
        File("../plugins").listFiles().orEmpty()
            .filter { it.isDirectory }
            .map { File(it, "src/main") }
            .filter { it.isDirectory }

    private fun allMainSourceFiles(): List<File> {
        val moduleDirs = listOf(
            File("src/main"),
            File("../bothy-app/src/main"),
            File("../bothy-mobile-server/src/main"),
            File("../bothy-protocol/src/main"),
            File("../bothy-voice/src/main"),
            File("../bothy-llm/src/main"),
            File("../bothy-playground/src/main"),
            File("../../flutter/android/app/src/main/kotlin"),
        ) + pluginMainDirs()
        return moduleDirs.filter { it.isDirectory }.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
        }
    }

    private fun stripComments(text: String): String =
        text.replace(Regex("""/\*[\s\S]*?\*/"""), " ").replace(Regex("""//.*"""), " ")

    private fun findBareClosingBraceRegexes(source: String): List<String> {
        val patterns = mutableListOf<String>()
        for (match in REGEX_CALL_START_RE.findAll(source)) {
            val literal = readStringLiteralAt(source, match.range.last + 1) ?: continue
            if (hasUnescapedBareClosingBrace(literal)) patterns += literal
        }
        var searchFrom = 0
        while (true) {
            val idx = source.indexOf(".toRegex(", searchFrom)
            if (idx < 0) break
            searchFrom = idx + 9
            val literal = readPrecedingStringLiteral(source, idx) ?: continue
            if (hasUnescapedBareClosingBrace(literal)) patterns += literal
        }
        return patterns
    }

    private fun readStringLiteralAt(source: String, startIndex: Int): String? {
        var i = startIndex
        while (i < source.length && source[i].isWhitespace()) i++
        if (i >= source.length || source[i] != '"') return null
        if (source.startsWith("\"\"\"", i)) {
            val end = source.indexOf("\"\"\"", i + 3)
            return if (end >= 0) source.substring(i + 3, end) else null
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
            if (ch == '"') return out.toString()
            out.append(ch)
            i++
        }
        return null
    }

    private fun readPrecedingStringLiteral(source: String, dotIndex: Int): String? {
        var end = dotIndex - 1
        while (end >= 0 && source[end].isWhitespace()) end--
        if (end < 0 || source[end] != '"') return null
        if (end >= 2 && source.substring(end - 2, end + 1) == "\"\"\"") {
            val start = source.lastIndexOf("\"\"\"", end - 3)
            return if (start >= 0) source.substring(start + 3, end - 2) else null
        }
        var i = end - 1
        while (i >= 0) {
            if (source[i] == '"') {
                var slashes = 0
                var k = i - 1
                while (k >= 0 && source[k] == '\\') { slashes++; k-- }
                if (slashes % 2 == 0) return readStringLiteralAt(source, i)
            }
            i--
        }
        return null
    }

    private fun hasUnescapedBareClosingBrace(pattern: String): Boolean {
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch == '\\') {
                if (i + 2 < pattern.length && (pattern[i + 1] == 'p' || pattern[i + 1] == 'P') && pattern[i + 2] == '{') {
                    val end = pattern.indexOf('}', i + 3)
                    if (end > 0) {
                        i = end + 1
                        continue
                    }
                }
                i += 2
                continue
            }
            if (ch == '{') {
                val quant = QUANTIFIER_RE.matchAt(pattern, i)
                if (quant != null) {
                    i = quant.range.last + 1
                    continue
                }
            }
            if (ch == '}') return true
            i++
        }
        return false
    }

    private fun implementsProvider(text: String): Boolean {
        val code = stripComments(text).replace(Regex("""\s+"""), " ")
        return PROVIDER_INTERFACES.any { name ->
            Regex("""(?:class|object)(?:\s+\w[\w.]*)?\s*(?:\([^;{]*\))?\s*:\s*[^;{]*\b${Regex.escape(name)}\b""").containsMatchIn(code)
        }
    }
}

private val PLAN_COMPAT_TOKENS = listOf("execute_plan", "COMPAT_PLAN", "PlanExecutor", "PendingPlan")
private val PROVIDER_INTERFACES = listOf("ModelClient", "ToolProvider", "ExecEngine", "McpClientProvider")
private val INTERNAL_SDK_APIS = listOf("InternalAppServerApi", "InternalAgentRuntimeApi")
private val REGEX_CALL_START_RE = Regex("""(?:Regex|Pattern\.compile)\s*\(""")
private val QUANTIFIER_RE = Regex("""\{\d+(?:,\d*)?\}""")
