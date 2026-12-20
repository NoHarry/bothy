package cc.noharry.bothy.hardening

private val testSource = Regex(
    """(?:test|androidTest|androidUnitTest|androidHostTest|androidInstrumentedTest|commonTest|jvmTest|iosTest|iosArm64Test|iosSimulatorArm64Test|screenshotTest|testFixtures|unitTest)(?:$|[A-Z])""",
)

internal fun isProductionSourceSet(name: String): Boolean = !testSource.matchesAt(name, 0)

// Check every assignment, including unsupported expressions and calls continued on the next line.
internal fun hasMinSdk26(gradle: String): Boolean {
    val code = stripCommentsAndStrings(gradle)
    val assignments = Regex("""\bminSdk\s*=(?!=)""").findAll(code).toList()
    val literal = Regex("""\s*26[ \t]*(?:[;}]|\z|[\r\n](?!\s*[-+*/%.?]))""")
    return assignments.isNotEmpty() && assignments.all { literal.matchesAt(code, it.range.last + 1) }
}

internal fun stripKotlinComments(source: String): String = sanitizeKotlin(source, stripStrings = false)

internal fun stripCommentsAndStrings(source: String): String = sanitizeKotlin(source, stripStrings = true)

private fun sanitizeKotlin(source: String, stripStrings: Boolean): String {
    val out = StringBuilder(source)
    var i = 0
    while (i < source.length) {
        var start = i
        when {
            source.startsWith("//", i) -> i = lineCommentEnd(source, i)
            source.startsWith("/*", i) -> i = blockCommentEnd(source, i)
            source[i] == '"' || source[i] == '\'' -> {
                i = literalEnd(source, i)
                if (!stripStrings) continue
                // Leave a token so an expression containing a string cannot become a bare number.
                start++
            }
            else -> { i++; continue }
        }
        for (k in start until i) {
            if (source[k] != '\n' && source[k] != '\r') out[k] = ' '
        }
    }
    return out.toString()
}

private fun lineCommentEnd(source: String, start: Int): Int =
    source.indexOf('\n', start).takeIf { it >= 0 } ?: source.length

private fun blockCommentEnd(source: String, start: Int): Int {
    var depth = 1
    var i = start + 2
    while (i < source.length && depth > 0) {
        when {
            source.startsWith("/*", i) -> { depth++; i += 2 }
            source.startsWith("*/", i) -> { depth--; i += 2 }
            else -> i++
        }
    }
    return i
}

/** Exclusive end of a character, regular string or raw string, including nested templates. */
internal fun literalEnd(source: String, start: Int): Int {
    val quote = source[start]
    val raw = source.startsWith("\"\"\"", start)
    var i = start + if (raw) 3 else 1
    while (i < source.length) {
        when {
            !raw && source[i] == '\\' -> i = (i + 2).coerceAtMost(source.length)
            quote == '"' && source.startsWith("\${", i) -> i = skipInterpolation(source, i + 2)
            raw && source.startsWith("\"\"\"", i) -> {
                // Kotlin closes with the last three quotes of the run.
                while (i < source.length && source[i] == '"') i++
                return i
            }
            !raw && source[i] == quote -> return i + 1
            else -> i++
        }
    }
    return i
}

internal fun skipInterpolation(source: String, start: Int): Int {
    var depth = 1
    var i = start
    while (i < source.length && depth > 0) {
        when {
            source.startsWith("//", i) -> i = lineCommentEnd(source, i)
            source.startsWith("/*", i) -> i = blockCommentEnd(source, i)
            source[i] == '"' || source[i] == '\'' -> i = literalEnd(source, i)
            source[i] == '{' -> { depth++; i++ }
            source[i] == '}' -> { depth--; i++ }
            else -> i++
        }
    }
    return i
}
