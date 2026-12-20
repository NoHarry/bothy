package cc.noharry.bothy.client.state

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * Lossless JSON AST preserving exact numeric lexemes and exact arbitrary-precision
 * decimal equality without rounding through IEEE-754 `Double`.
 */
sealed interface LosslessJsonValue {
    /** Formats this value as pretty-printed JSON preserving exact original numeric tokens. */
    fun toPrettyJson(indent: String = "  "): String = buildString {
        writePretty(this, indent, 0)
    }

    fun writePretty(out: StringBuilder, indent: String, depth: Int)
}

data object LosslessJsonNull : LosslessJsonValue {
    override fun writePretty(out: StringBuilder, indent: String, depth: Int) {
        out.append("null")
    }
}

data class LosslessJsonBool(val value: Boolean) : LosslessJsonValue {
    override fun writePretty(out: StringBuilder, indent: String, depth: Int) {
        out.append(if (value) "true" else "false")
    }
}

data class LosslessJsonString(val value: String) : LosslessJsonValue {
    override fun writePretty(out: StringBuilder, indent: String, depth: Int) {
        out.append(Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value)))
    }
}

/**
 * Exact canonical representation of a JSON decimal number:
 * `(-1)^negative * significand * 10^exponent10`, normalized so zero is always
 * `(false, "0", "0")` and non-zero [significand] has no leading or trailing base-10 zeros.
 */
class LosslessJsonNumber(
    val raw: String,
    val negative: Boolean,
    val significand: String,
    val exponent10: String,
) : LosslessJsonValue {
    override fun writePretty(out: StringBuilder, indent: String, depth: Int) {
        out.append(raw)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is LosslessJsonNumber &&
                other.negative == negative &&
                other.significand == significand &&
                other.exponent10 == exponent10
            )

    override fun hashCode(): Int {
        var result = negative.hashCode()
        result = 31 * result + significand.hashCode()
        result = 31 * result + exponent10.hashCode()
        return result
    }

    override fun toString(): String = "LosslessJsonNumber($raw)"

    companion object {
        fun fromRaw(raw: String): LosslessJsonNumber {
            var idx = 0
            var negative = false
            if (idx < raw.length && raw[idx] == '-') {
                negative = true
                idx++
            }
            val intStart = idx
            while (idx < raw.length && raw[idx] in '0'..'9') idx++
            val intPart = raw.substring(intStart, idx)
            var fracPart = ""
            if (idx < raw.length && raw[idx] == '.') {
                idx++
                val fracStart = idx
                while (idx < raw.length && raw[idx] in '0'..'9') idx++
                fracPart = raw.substring(fracStart, idx)
            }
            val expRaw = if (idx < raw.length && (raw[idx] == 'e' || raw[idx] == 'E')) {
                raw.substring(idx + 1)
            } else {
                "0"
            }
            return normalizeParts(raw, negative, intPart + fracPart, fracPart.length, expRaw)
        }

        private fun normalizeParts(
            raw: String,
            negative: Boolean,
            combined: String,
            fracLen: Int,
            expRaw: String,
        ): LosslessJsonNumber {
            val firstNonZero = combined.indexOfFirst { it != '0' }
            if (firstNonZero < 0) {
                return LosslessJsonNumber(raw = raw, negative = false, significand = "0", exponent10 = "0")
            }
            val lastNonZero = combined.indexOfLast { it != '0' }
            val trailingZeros = (combined.length - 1) - lastNonZero
            val sig = combined.substring(firstNonZero, lastNonZero + 1)
            val delta = trailingZeros.toLong() - fracLen.toLong()
            val exp = addDecimalStrings(canonicalDecimalInt(expRaw), delta.toString())
            return LosslessJsonNumber(raw = raw, negative = negative, significand = sig, exponent10 = exp)
        }
    }
}

data class LosslessJsonArray(val items: List<LosslessJsonValue>) : LosslessJsonValue {
    override fun writePretty(out: StringBuilder, indent: String, depth: Int) {
        if (items.isEmpty()) {
            out.append("[]")
            return
        }
        val childIndent = indent.repeat(depth + 1)
        val closingIndent = indent.repeat(depth)
        out.append("[\n")
        items.forEachIndexed { index, item ->
            out.append(childIndent)
            item.writePretty(out, indent, depth + 1)
            if (index + 1 < items.size) out.append(",\n") else out.append('\n')
        }
        out.append(closingIndent).append(']')
    }
}

class LosslessJsonObject(
    val entries: List<Pair<String, LosslessJsonValue>>,
) : LosslessJsonValue {
    private val map: Map<String, LosslessJsonValue> = entries.toMap()

    val hasDuplicateKeys: Boolean get() = map.size != entries.size

    override fun writePretty(out: StringBuilder, indent: String, depth: Int) {
        if (entries.isEmpty()) {
            out.append("{}")
            return
        }
        val childIndent = indent.repeat(depth + 1)
        val closingIndent = indent.repeat(depth)
        out.append("{\n")
        entries.forEachIndexed { index, (key, value) ->
            out.append(childIndent)
            out.append(Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(key)))
            out.append(": ")
            value.writePretty(out, indent, depth + 1)
            if (index + 1 < entries.size) out.append(",\n") else out.append('\n')
        }
        out.append(closingIndent).append('}')
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LosslessJsonObject) return false
        if (hasDuplicateKeys || other.hasDuplicateKeys) return entries == other.entries
        return map == other.map
    }

    override fun hashCode(): Int = if (hasDuplicateKeys) entries.hashCode() else map.hashCode()
}

/**
 * Parses strict RFC 8259 JSON without lossy IEEE-754 number conversion,
 * returning `null` if [source] is not valid JSON or exceeds nesting limits.
 */
fun tryParseLosslessJson(source: String): LosslessJsonValue? = try {
    LosslessJsonParser(source).parseDocument()
} catch (_: Throwable) {
    // Malformed JSON or excessive nesting depth returns null per lossless parser contract.
    null
}

/**
 * Pretty-prints [raw] JSON while preserving exact numeric tokens without
 * rounding through `Double`. Falls back to [raw] on any parse or format error.
 */
fun formatLosslessJson(raw: String, indent: String = "  "): String =
    tryParseLosslessJson(raw)?.toPrettyJson(indent) ?: raw

private class LosslessJsonParser(private val source: String) {
    private var pos: Int = 0
    private var depth: Int = 0

    fun parseDocument(): LosslessJsonValue {
        skipWhitespace()
        val value = parseValue()
        skipWhitespace()
        if (pos != source.length) fail("Unexpected trailing content")
        return value
    }

    private fun parseValue(): LosslessJsonValue {
        if (pos >= source.length) fail("Unexpected end of JSON")
        return when (val ch = source[pos]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> LosslessJsonString(parseString())
            't' -> parseLiteral("true", LosslessJsonBool(true))
            'f' -> parseLiteral("false", LosslessJsonBool(false))
            'n' -> parseLiteral("null", LosslessJsonNull)
            '-', in '0'..'9' -> parseNumber()
            else -> fail("Unexpected token '$ch'")
        }
    }

    private fun parseLiteral(expected: String, value: LosslessJsonValue): LosslessJsonValue {
        if (!source.startsWith(expected, pos)) fail("Invalid literal")
        pos += expected.length
        return value
    }

    private fun parseObject(): LosslessJsonObject {
        enterContainer()
        try {
            pos++ // '{'
            skipWhitespace()
            val entries = mutableListOf<Pair<String, LosslessJsonValue>>()
            if (pos < source.length && source[pos] == '}') {
                pos++
                return LosslessJsonObject(entries)
            }
            while (true) {
                entries += parseObjectMember()
                skipWhitespace()
                if (pos >= source.length) fail("Unterminated object")
                when (source[pos]) {
                    '}' -> {
                        pos++
                        return LosslessJsonObject(entries)
                    }
                    ',' -> pos++
                    else -> fail("Expected ',' or '}'")
                }
            }
        } finally {
            depth--
        }
    }

    private fun parseObjectMember(): Pair<String, LosslessJsonValue> {
        skipWhitespace()
        if (pos >= source.length || source[pos] != '"') fail("Expected object key")
        val key = parseString()
        skipWhitespace()
        if (pos >= source.length || source[pos] != ':') fail("Expected ':' after key")
        pos++
        skipWhitespace()
        return key to parseValue()
    }

    private fun parseArray(): LosslessJsonArray {
        enterContainer()
        try {
            pos++ // '['
            skipWhitespace()
            val items = mutableListOf<LosslessJsonValue>()
            if (pos < source.length && source[pos] == ']') {
                pos++
                return LosslessJsonArray(items)
            }
            while (true) {
                skipWhitespace()
                items += parseValue()
                skipWhitespace()
                if (pos >= source.length) fail("Unterminated array")
                when (source[pos]) {
                    ']' -> {
                        pos++
                        return LosslessJsonArray(items)
                    }
                    ',' -> pos++
                    else -> fail("Expected ',' or ']'")
                }
            }
        } finally {
            depth--
        }
    }

    private fun parseString(): String {
        pos++ // '"'
        val out = StringBuilder()
        while (pos < source.length) {
            val ch = source[pos++]
            if (ch == '"') return out.toString()
            if (ch.code < 0x20) fail("Unescaped control character")
            if (ch != '\\') {
                out.append(ch)
            } else {
                out.append(parseEscape())
            }
        }
        fail("Unterminated string")
    }

    private fun parseEscape(): Char {
        if (pos >= source.length) fail("Unterminated escape sequence")
        return when (val esc = source[pos++]) {
            '"', '\\', '/' -> esc
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> parseUnicodeEscape()
            else -> fail("Invalid escape character")
        }
    }

    private fun parseUnicodeEscape(): Char {
        if (pos + 4 > source.length) fail("Invalid unicode escape")
        var codeUnit = 0
        for (i in 0 until 4) {
            val digit = hexDigit(source[pos + i])
            if (digit < 0) fail("Invalid unicode escape")
            codeUnit = (codeUnit shl 4) or digit
        }
        pos += 4
        return codeUnit.toChar()
    }

    private fun parseNumber(): LosslessJsonNumber {
        val start = pos
        if (pos < source.length && source[pos] == '-') pos++
        consumeIntDigits()
        consumeFractionDigits()
        consumeExponentDigits()
        return LosslessJsonNumber.fromRaw(source.substring(start, pos))
    }

    private fun consumeIntDigits() {
        if (pos >= source.length) fail("Expected digit")
        if (source[pos] == '0') {
            pos++
            if (pos < source.length && source[pos] in '0'..'9') fail("Leading zeros are not allowed")
        } else if (source[pos] in '0'..'9') {
            while (pos < source.length && source[pos] in '0'..'9') pos++
        } else {
            fail("Expected digit")
        }
    }

    private fun consumeFractionDigits() {
        if (pos >= source.length || source[pos] != '.') return
        pos++
        if (pos >= source.length || source[pos] !in '0'..'9') fail("Expected fraction digit")
        while (pos < source.length && source[pos] in '0'..'9') pos++
    }

    private fun consumeExponentDigits() {
        if (pos >= source.length || (source[pos] != 'e' && source[pos] != 'E')) return
        pos++
        if (pos < source.length && (source[pos] == '+' || source[pos] == '-')) pos++
        if (pos >= source.length || source[pos] !in '0'..'9') fail("Expected exponent digit")
        while (pos < source.length && source[pos] in '0'..'9') pos++
    }

    private fun enterContainer() {
        depth++
        if (depth > MAX_DEPTH) fail("JSON nesting depth exceeded")
    }

    private fun skipWhitespace() {
        while (pos < source.length && source[pos].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) {
            pos++
        }
    }

    private fun fail(reason: String): Nothing = throw IllegalArgumentException("$reason at index $pos")

    private companion object {
        const val MAX_DEPTH = 256
    }
}

private fun hexDigit(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch.code - '0'.code
    in 'A'..'F' -> ch.code - 'A'.code + 10
    in 'a'..'f' -> ch.code - 'a'.code + 10
    else -> -1
}

private fun canonicalDecimalInt(raw: String): String {
    var start = 0
    var negative = false
    if (start < raw.length && (raw[start] == '+' || raw[start] == '-')) {
        negative = raw[start] == '-'
        start++
    }
    val digits = raw.substring(start).trimStart('0')
    if (digits.isEmpty()) return "0"
    return if (negative) "-$digits" else digits
}

private fun addDecimalStrings(a: String, b: String): String {
    val aNeg = a.startsWith('-')
    val bNeg = b.startsWith('-')
    val aMag = if (aNeg) a.substring(1) else a
    val bMag = if (bNeg) b.substring(1) else b
    return if (aNeg == bNeg) {
        val sum = addUnsigned(aMag, bMag)
        if (sum == "0" || !aNeg) sum else "-$sum"
    } else {
        val cmp = compareUnsigned(aMag, bMag)
        when {
            cmp == 0 -> "0"
            cmp > 0 -> subUnsigned(aMag, bMag).let { if (aNeg) "-$it" else it }
            else -> subUnsigned(bMag, aMag).let { if (bNeg) "-$it" else it }
        }
    }
}

private fun compareUnsigned(a: String, b: String): Int =
    if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)

private fun addUnsigned(a: String, b: String): String {
    var i = a.length - 1
    var j = b.length - 1
    var carry = 0
    val out = StringBuilder()
    while (i >= 0 || j >= 0 || carry != 0) {
        val sum = carry + (if (i >= 0) a[i--] - '0' else 0) + (if (j >= 0) b[j--] - '0' else 0)
        out.append(('0'.code + (sum % 10)).toChar())
        carry = sum / 10
    }
    return out.reverse().toString().trimStart('0').ifEmpty { "0" }
}

private fun subUnsigned(larger: String, smaller: String): String {
    var i = larger.length - 1
    var j = smaller.length - 1
    var borrow = 0
    val out = StringBuilder()
    while (i >= 0) {
        var diff = (larger[i--] - '0') - borrow - (if (j >= 0) smaller[j--] - '0' else 0)
        if (diff < 0) {
            diff += 10
            borrow = 1
        } else {
            borrow = 0
        }
        out.append(('0'.code + diff).toChar())
    }
    return out.reverse().toString().trimStart('0').ifEmpty { "0" }
}
