package cc.noharry.agent.appserver.a2ui

/**
 * Pure-KMP validation for a remote picture URL a card may name: https, no credentials, at most
 * [MAX_PICTURE_URL_CHARS], and not a local name or non-public IP literal.
 */
internal fun isPublicHttpsPictureUrl(reference: String): Boolean {
    if (reference.length > MAX_PICTURE_URL_CHARS) return false
    if (reference.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
    if (!reference.startsWith("https://", ignoreCase = true)) return false
    val remainder = reference.substring(8)
    val authorityEnd = remainder.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) remainder.length else it }
    val authority = remainder.substring(0, authorityEnd)
    if (authority.isEmpty() || '@' in authority) return false
    val host = extractHost(authority)?.lowercase() ?: return false
    if (host.isEmpty() || host == "localhost" || LOCAL_HOST_SUFFIXES.any { host.endsWith(it) }) return false
    return when {
        ':' in host -> isPublicIpv6(host)
        IPV4_CANDIDATE.matches(host) -> isPublicIpv4(host)
        else -> isValidDomainName(host)
    }
}

private fun extractHost(authority: String): String? {
    if (authority.startsWith('[')) {
        val close = authority.indexOf(']')
        if (close <= 1) return null
        val rest = authority.substring(close + 1)
        if (rest.isNotEmpty() && !isValidPortSuffix(rest)) return null
        return authority.substring(1, close)
    }
    val colon = authority.indexOf(':')
    if (colon < 0) return authority
    if (authority.indexOf(':', colon + 1) >= 0) return null
    return if (isValidPortSuffix(authority.substring(colon))) authority.substring(0, colon) else null
}

private fun isValidPortSuffix(suffix: String): Boolean {
    if (!suffix.startsWith(':') || suffix.length <= 1) return false
    val port = suffix.substring(1).toIntOrNull() ?: return false
    return port in 1..65535
}

private fun isPublicIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { part ->
        if (part.isEmpty() || (part.length > 1 && part.startsWith('0'))) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..255) return false
        value
    }
    return isPublicIpv4Octets(octets[0], octets[1], octets[2], octets[3])
}

private fun isPublicIpv4Octets(a: Int, b: Int, c: Int, d: Int): Boolean {
    if (a == 0 || a == 10 || a == 127) return false
    if (a == 100 && (b and 0xC0) == 64) return false
    if (a == 169 && b == 254) return false
    if (a == 172 && b in 16..31) return false
    if (a == 192 && b == 168) return false
    if (a == 192 && b == 0 && c == 0) return false
    if (a >= 224) return false
    return !(a == 255 && b == 255 && c == 255 && d == 255)
}

private fun isPublicIpv6(rawHost: String): Boolean {
    val host = rawHost.substringBefore('%')
    val bytes = parseIpv6Bytes(host) ?: return false
    if (bytes.all { it == 0.toByte() }) return false
    if (bytes.take(15).all { it == 0.toByte() } && bytes[15] == 1.toByte()) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    if (b0 == 0xFF) return false // multicast
    if ((b0 and 0xFE) == 0xFC) return false // unique local fc00::/7
    if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false // link-local fe80::/10
    if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false // site-local fec0::/10
    val isMappedV4 = (0..9).all { bytes[it] == 0.toByte() } && bytes[10] == 0xFF.toByte() && bytes[11] == 0xFF.toByte()
    if (isMappedV4) {
        return isPublicIpv4Octets(
            bytes[12].toInt() and 0xFF,
            bytes[13].toInt() and 0xFF,
            bytes[14].toInt() and 0xFF,
            bytes[15].toInt() and 0xFF,
        )
    }
    return true
}

private fun parseIpv6Bytes(host: String): ByteArray? {
    val doubleColon = host.indexOf("::")
    if (doubleColon >= 0 && host.indexOf("::", doubleColon + 2) >= 0) return null
    val left = if (doubleColon >= 0) host.substring(0, doubleColon) else host
    val right = if (doubleColon >= 0) host.substring(doubleColon + 2) else ""
    val leftGroups = parseIpv6Side(left) ?: return null
    val rightGroups = parseIpv6Side(right) ?: return null
    val total = leftGroups.size + rightGroups.size
    if (doubleColon < 0 && total != 8) return null
    if (doubleColon >= 0 && total > 7) return null
    val groups = IntArray(8)
    for (i in leftGroups.indices) groups[i] = leftGroups[i]
    val offset = 8 - rightGroups.size
    for (i in rightGroups.indices) groups[offset + i] = rightGroups[i]
    return ByteArray(16).apply {
        for (i in 0 until 8) {
            this[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
            this[i * 2 + 1] = (groups[i] and 0xFF).toByte()
        }
    }
}

private fun parseIpv6Side(side: String): List<Int>? {
    if (side.isEmpty()) return emptyList()
    val tokens = side.split(':')
    val out = ArrayList<Int>(tokens.size + 1)
    for (i in tokens.indices) {
        val token = tokens[i]
        if (token.isEmpty()) return null
        if ('.' in token) {
            if (i != tokens.lastIndex) return null
            val v4 = token.split('.').map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
            if (v4.size != 4) return null
            out += (v4[0] shl 8) or v4[1]
            out += (v4[2] shl 8) or v4[3]
        } else {
            if (token.length > 4) return null
            out += token.toIntOrNull(16) ?: return null
        }
    }
    return out
}

private fun isValidDomainName(host: String): Boolean {
    if (host.startsWith('.') || host.endsWith('.')) return false
    return host.split('.').all { label ->
        label.isNotEmpty() && label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
}

private val IPV4_CANDIDATE = Regex("""[0-9.]+""")
private val LOCAL_HOST_SUFFIXES = listOf(".local", ".localhost", ".lan", ".internal", ".home.arpa")
private const val MAX_PICTURE_URL_CHARS = 2048
