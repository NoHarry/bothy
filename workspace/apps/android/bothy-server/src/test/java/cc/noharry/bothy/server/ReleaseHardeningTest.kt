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
        assertProviderDetectorEdgeCases()
        val roots = listOf(File("."), File("../bothy-mobile-server")) + pluginModuleDirs()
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
            File("../bothy-mobile-server/build.gradle.kts"),
            File("../../flutter/android/app/build.gradle.kts"),
        ) + pluginModuleDirs().map { File(it, "build.gradle.kts") }.filter { it.isFile }
        for (file in runtimeBuildFiles) {
            val mins = activeMinSdkValues(file.readText())
            assertTrue("${file.path} must declare active minSdk >= 26 (found $mins)", mins.isNotEmpty() && mins.all { it >= 26 })
        }
        val allGradleFiles = (File("..").walkTopDown() + File("../../flutter/android").walkTopDown())
            .filter { it.isFile && it.name.endsWith(".gradle.kts") && "/build/" !in it.path.replace('\\', '/') }
            .toList()
        val desugaringHits = allGradleFiles.filter { hasActiveDesugaring(it.readText()) }.map { it.path }
        assertEquals("1.0.0 modules (minSdk 26) must not use coreLibraryDesugaring", emptyList<String>(), desugaringHits)
    }

    private fun assertProviderDetectorEdgeCases() {
        val masked = """
            class Good : ToolProvider { override val providerConcurrency = 1 }
            class Bad : ToolProvider { /* /* override val providerConcurrency = 1 */ */ val s = "override val providerConcurrency" }
            abstract class Base : ModelClient { fun f() {} }
        """.trimIndent()
        assertEquals(listOf("Bad"), findProvidersMissingConcurrency(masked))
    }

    private fun assertRegexDetectorEdgeCases() {
        assertEquals(listOf("foo}"), findBareClosingBraceRegexes("""val r = Regex(pattern = "foo}")"""))
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""val r = Regex("${'$'}{Regex.escape(value)}")"""))
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""val r = Regex("[a[b]}]")"""))
        assertEquals(emptyList<String>(), findBareClosingBraceRegexes("""// val r = Regex("foo}")"""))
    }

    private fun assertMinSdkAndDesugaringEdgeCases() {
        val maskedMin = "// minSdk = 26\nminSdk = 21\n"
        assertEquals(listOf(21), activeMinSdkValues(maskedMin))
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
            File("../bothy-mobile-server"),
            File("../bothy-protocol"),
            File("../bothy-voice"),
            File("../bothy-llm"),
            File("../bothy-playground"),
            File("../../flutter/android/app"),
        ) + pluginModuleDirs()
        return modules.flatMap { productionSourceFiles(it) }
    }

    private fun isProductionSourceSet(name: String): Boolean =
        name != "test" && !name.endsWith("Test") && !(name.startsWith("test") && name.length > 4 && name[4].isUpperCase())

    private fun activeMinSdkValues(gradleText: String): List<Int> =
        MIN_SDK_RE.findAll(stripKotlinComments(gradleText)).map { it.groupValues[1].toInt() }.toList()

    private fun hasActiveDesugaring(gradleText: String): Boolean =
        stripKotlinComments(gradleText).contains("coreLibraryDesugaring")

    private fun findProvidersMissingConcurrency(source: String): List<String> {
        val code = stripCommentsAndStrings(source)
        val missing = mutableListOf<String>()
        for (match in TYPE_DECL_RE.findAll(code)) {
            val modifiers = match.groupValues[1]
            if (Regex("""\babstract\b""").containsMatchIn(modifiers)) continue
            val name = match.groupValues[3].ifEmpty { "<anonymous>" }
            val colonIdx = skipPrimaryCtorToColon(code, match.range.last + 1) ?: continue
            val bodyStart = findHeaderOpenBrace(code, colonIdx) ?: continue
            val supertypes = code.substring(colonIdx + 1, bodyStart)
            if (PROVIDER_INTERFACES.none { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(supertypes) }) continue
            val bodyEnd = findMatchingBrace(code, bodyStart)
            val body = code.substring(bodyStart, bodyEnd + 1)
            if (!OVERRIDE_CONCURRENCY_RE.containsMatchIn(body)) missing += name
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
                '{', ';', '=' -> if (paren == 0 && angle == 0) return null
            }
            i++
        }
        return null
    }

    private fun findHeaderOpenBrace(code: String, start: Int): Int? {
        var i = start
        var paren = 0
        while (i < code.length) {
            when (code[i]) {
                '(' -> paren++
                ')' -> if (paren > 0) paren--
                '{' -> if (paren == 0) return i
                ';' -> if (paren == 0) return null
            }
            i++
        }
        return null
    }

    private fun findMatchingBrace(code: String, openIdx: Int): Int {
        var depth = 0
        for (i in openIdx until code.length) {
            if (code[i] == '{') depth++
            else if (code[i] == '}') {
                depth--
                if (depth == 0) return i
            }
        }
        return code.length - 1
    }

    private fun findBareClosingBraceRegexes(source: String): List<String> {
        val code = stripKotlinComments(source)
        val patterns = mutableListOf<String>()
        for (match in REGEX_CALL_START_RE.findAll(code)) {
            val argStart = skipNamedPatternArg(code, match.range.last + 1)
            val literal = readStringLiteralAt(code, argStart) ?: continue
            if (hasUnescapedBareClosingBrace(literal)) patterns += literal
        }
        var searchFrom = 0
        while (true) {
            val idx = code.indexOf(".toRegex(", searchFrom)
            if (idx < 0) break
            searchFrom = idx + 9
            val literal = readPrecedingStringLiteral(code, idx) ?: continue
            if (hasUnescapedBareClosingBrace(literal)) patterns += literal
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

    private fun skipInterpolation(pattern: String, start: Int): Int {
        var depth = 1
        var i = start
        while (i < pattern.length && depth > 0) {
            if (pattern[i] == '{') depth++ else if (pattern[i] == '}') depth--
            i++
        }
        return i
    }

    private fun stripKotlinComments(source: String): String =
        sanitizeKotlin(source, stripStrings = false)

    private fun stripCommentsAndStrings(source: String): String =
        sanitizeKotlin(source, stripStrings = true)

    private fun sanitizeKotlin(source: String, stripStrings: Boolean): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            if (source.startsWith("//", i)) {
                val nl = source.indexOf('\n', i)
                if (nl < 0) break
                out.append('\n')
                i = nl + 1
            } else if (source.startsWith("/*", i)) {
                i = skipNestedBlockComment(source, i, out)
            } else if (source.startsWith("\"\"\"", i)) {
                i = copyOrBlankTripleString(source, i, stripStrings, out)
            } else if (source[i] == '"' || source[i] == '\'') {
                i = copyOrBlankQuoted(source, i, stripStrings, out)
            } else {
                out.append(source[i++])
            }
        }
        return out.toString()
    }

    private fun skipNestedBlockComment(source: String, start: Int, out: StringBuilder): Int {
        var depth = 1
        var i = start + 2
        while (i < source.length && depth > 0) {
            if (source.startsWith("/*", i)) { depth++; i += 2 }
            else if (source.startsWith("*/", i)) { depth--; i += 2 }
            else { if (source[i] == '\n') out.append('\n'); i++ }
        }
        out.append(' ')
        return i
    }

    private fun copyOrBlankTripleString(source: String, start: Int, blank: Boolean, out: StringBuilder): Int {
        val end = source.indexOf("\"\"\"", start + 3)
        val stop = if (end >= 0) end + 3 else source.length
        if (!blank) {
            out.append(source, start, stop)
        } else {
            out.append("\"\"\"")
            for (k in (start + 3) until (stop - 3).coerceAtLeast(start + 3)) {
                out.append(if (source[k] == '\n') '\n' else ' ')
            }
            if (end >= 0) out.append("\"\"\"")
        }
        return stop
    }

    private fun copyOrBlankQuoted(source: String, start: Int, blank: Boolean, out: StringBuilder): Int {
        val quote = source[start]
        out.append(quote)
        var i = start + 1
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\\' && i + 1 < source.length) {
                if (!blank) out.append(ch).append(source[i + 1]) else out.append("  ")
                i += 2
                continue
            }
            if (ch == quote) {
                out.append(quote)
                return i + 1
            }
            out.append(if (blank && ch != '\n') ' ' else ch)
            i++
        }
        return i
    }
}

private val PLAN_COMPAT_TOKENS = listOf("execute_plan", "COMPAT_PLAN", "PlanExecutor", "PendingPlan")
private val PROVIDER_INTERFACES = listOf("ModelClient", "ToolProvider", "ExecEngine", "McpClientProvider")
private val INTERNAL_SDK_APIS = listOf("InternalAppServerApi", "InternalAgentRuntimeApi")
private val TYPE_DECL_RE = Regex("""((?:(?:public|private|internal|protected|open|final|abstract|sealed|data|inner|value|enum)\s+)*)(class|object)(?:\s+(\w+))?""")
private val OVERRIDE_CONCURRENCY_RE = Regex("""\boverride\s+val\s+providerConcurrency\b""")
private val MIN_SDK_RE = Regex("""\bminSdk\s*=\s*(\d+)""")
private val REGEX_CALL_START_RE = Regex("""(?:Regex|Pattern\.compile)\s*\(""")
private val QUANTIFIER_RE = Regex("""\{\d+(?:,\d*)?\}""")
