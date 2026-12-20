package cc.noharry.bothy.mobile.core

/** Single HTTP GET fetch request executed by [MobileWebFetchTransport] without following redirects. */
data class MobileWebFetchRequest(
    val url: String,
    val host: String,
    val headers: Map<String, String> = emptyMap(),
    val maxTransferBytes: Int,
)

/** Raw HTTP response returned by [MobileWebFetchTransport]. */
data class MobileWebFetchResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    val transferTruncated: Boolean = false,
)

/** Thrown by platform transports when DNS resolution yields a private, local, or non-routable IP. */
class MobileNetworkAddressDeniedException(hostname: String) :
    Exception("Network target resolves to a denied private or local address: $hostname")

/** Platform HTTP GET transport with redirects disabled and DNS-level SSRF checks. */
fun interface MobileWebFetchTransport {
    suspend fun fetch(request: MobileWebFetchRequest): MobileWebFetchResponse
}

/** Returns the default platform SSRF-guarded [MobileWebFetchTransport] (JDK/Android/Darwin). */
internal expect fun createDefaultMobileWebFetchTransport(): MobileWebFetchTransport

/** Parsed and normalized absolute HTTP/HTTPS URL. */
internal data class ParsedMobileUrl(
    val scheme: String,
    val host: String,
    val port: Int?,
    val pathAndQuery: String,
) {
    val isHttps: Boolean get() = scheme == "https"

    fun toNormalizedString(): String {
        val formattedHost = if (':' in host && !host.startsWith("[")) "[$host]" else host
        val defaultPort = if (isHttps) 443 else 80
        val portSuffix = if (port != null && port != defaultPort) ":$port" else ""
        return "$scheme://$formattedHost$portSuffix$pathAndQuery"
    }

    fun resolveRedirect(location: String): ParsedMobileUrl? {
        val trimmed = location.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return parseMobileHttpUrl(trimmed)
        }
        if (trimmed.startsWith("//")) return parseMobileHttpUrl("$scheme:$trimmed")
        val targetPath = when {
            trimmed.startsWith("/") -> trimmed
            trimmed.startsWith("?") -> "${pathAndQuery.substringBefore('?')}$trimmed"
            else -> {
                val baseDir = pathAndQuery.substringBefore('?').substringBeforeLast('/', "")
                "$baseDir/$trimmed"
            }
        }
        val cleanPath = targetPath.substringBefore('#').ifEmpty { "/" }
        return copy(pathAndQuery = cleanPath)
    }
}

internal fun parseMobileHttpUrl(rawUrl: String): ParsedMobileUrl? {
    val trimmed = rawUrl.trim().substringBefore('#')
    val schemeSep = trimmed.indexOf("://")
    if (schemeSep <= 0) return null
    val scheme = trimmed.substring(0, schemeSep).lowercase()
    if (scheme != "http" && scheme != "https") return null
    val rest = trimmed.substring(schemeSep + 3)
    val slashIdx = rest.indexOfFirst { it == '/' || it == '?' }
    val authority = if (slashIdx < 0) rest else rest.substring(0, slashIdx)
    val pathRaw = if (slashIdx < 0) "/" else rest.substring(slashIdx)
    if (authority.isEmpty() || '@' in authority) return null
    val (host, port) = parseAuthority(authority) ?: return null
    val pathAndQuery = if (pathRaw.startsWith("?")) "/$pathRaw" else pathRaw.ifEmpty { "/" }
    return ParsedMobileUrl(scheme = scheme, host = host, port = port, pathAndQuery = pathAndQuery)
}

private fun parseAuthority(authority: String): Pair<String, Int?>? {
    val hostPart: String
    val portPart: String?
    if (authority.startsWith("[")) {
        val endBracket = authority.indexOf(']')
        if (endBracket <= 1) return null
        hostPart = authority.substring(1, endBracket).lowercase()
        val tail = authority.substring(endBracket + 1)
        if (tail.isNotEmpty() && !tail.startsWith(":")) return null
        portPart = tail.removePrefix(":").takeIf { tail.startsWith(":") }
    } else {
        val colon = authority.lastIndexOf(':')
        if (colon >= 0 && authority.indexOf(':') == colon) {
            hostPart = authority.substring(0, colon).trimEnd('.').lowercase()
            portPart = authority.substring(colon + 1)
        } else {
            if (':' in authority) return null
            hostPart = authority.trimEnd('.').lowercase()
            portPart = null
        }
    }
    if (hostPart.isBlank() || hostPart.any { it.isWhitespace() || it == '/' || it == '\\' }) return null
    val port = if (portPart != null) portPart.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null else null
    return hostPart to port
}

internal fun isDeniedMobileHost(rawHost: String): Boolean {
    val host = rawHost.trim().trimStart('[').trimEnd(']').trimEnd('.').lowercase()
    if (host.isEmpty()) return true
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
        return true
    }
    parseIpv4Literal(host)?.let { return isDeniedIpv4Bytes(it) }
    if (':' in host) {
        val ipv6 = parseIpv6Literal(host) ?: return true
        return isDeniedIpv6Bytes(ipv6)
    }
    return false
}

internal fun isDeniedIpAddressBytes(bytes: ByteArray): Boolean = when (bytes.size) {
    4 -> isDeniedIpv4Bytes(bytes)
    16 -> isDeniedIpv6Bytes(bytes)
    else -> true
}

internal fun isDeniedIpv4Bytes(bytes: ByteArray): Boolean {
    if (bytes.size != 4) return true
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF
    return when {
        b0 == 0 || b0 == 10 || b0 == 127 -> true
        b0 == 100 && b1 in 64..127 -> true
        b0 == 169 && b1 == 254 -> true
        b0 == 172 && b1 in 16..31 -> true
        b0 == 192 && b1 == 168 -> true
        b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2) -> true
        b0 == 198 && (b1 == 18 || b1 == 19 || (b1 == 51 && b2 == 100)) -> true
        b0 == 203 && b1 == 0 && b2 == 113 -> true
        b0 >= 224 -> true
        else -> false
    }
}

internal fun isDeniedIpv6Bytes(bytes: ByteArray): Boolean {
    if (bytes.size != 16) return true
    val isAllZero = bytes.all { it == 0.toByte() }
    val isLoopback = (0 until 15).all { bytes[it] == 0.toByte() } && bytes[15] == 1.toByte()
    if (isAllZero || isLoopback) return true
    if (isIpv4MappedIpv6(bytes)) return isDeniedIpv4Bytes(bytes.copyOfRange(12, 16))
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return when {
        (b0 and 0xFE) == 0xFC -> true // fc00::/7 unique local
        b0 == 0xFE && (b1 and 0xC0) == 0x80 -> true // fe80::/10 link-local
        b0 == 0xFE && (b1 and 0xC0) == 0xC0 -> true // fec0::/10 site-local
        b0 == 0xFF -> true // ff00::/8 multicast
        else -> false
    }
}

private fun isIpv4MappedIpv6(bytes: ByteArray): Boolean =
    (0 until 10).all { bytes[it] == 0.toByte() } &&
        (bytes[10].toInt() and 0xFF) == 0xFF &&
        (bytes[11].toInt() and 0xFF) == 0xFF

private fun parseIpv4Literal(host: String): ByteArray? {
    val parts = host.split('.')
    if (parts.size != 4) return null
    val out = ByteArray(4)
    for (i in 0 until 4) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return null
        val value = part.toIntOrNull() ?: return null
        if (value !in 0..255) return null
        out[i] = value.toByte()
    }
    return out
}

private fun parseIpv6Literal(raw: String): ByteArray? {
    val host = raw.substringBefore('%')
    val doubleColon = host.indexOf("::")
    if (doubleColon != host.lastIndexOf("::")) return null
    val leftGroups = if (doubleColon >= 0) parseIpv6Groups(host.substring(0, doubleColon)) else parseIpv6Groups(host)
    val rightGroups = if (doubleColon >= 0) parseIpv6Groups(host.substring(doubleColon + 2)) else emptyList()
    if (leftGroups == null || rightGroups == null) return null
    val totalGroups = leftGroups.size + rightGroups.size
    if (doubleColon < 0 && totalGroups != 8) return null
    if (doubleColon >= 0 && totalGroups >= 8) return null
    val missing = 8 - totalGroups
    val all = leftGroups + List(missing) { 0 } + rightGroups
    val out = ByteArray(16)
    for (i in 0 until 8) {
        out[i * 2] = ((all[i] ushr 8) and 0xFF).toByte()
        out[i * 2 + 1] = (all[i] and 0xFF).toByte()
    }
    return out
}

private fun parseIpv6Groups(section: String): List<Int>? {
    if (section.isEmpty()) return emptyList()
    val parts = section.split(':')
    val out = mutableListOf<Int>()
    for ((idx, part) in parts.withIndex()) {
        if ('.' in part) {
            if (idx != parts.lastIndex) return null
            val v4 = parseIpv4Literal(part) ?: return null
            out += (((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
            out += (((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
        } else {
            if (part.isEmpty() || part.length > 4) return null
            val value = part.toIntOrNull(16) ?: return null
            out += value
        }
    }
    return out
}
