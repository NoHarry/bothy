package cc.noharry.bothy.client.protocol

/**
 * Pure-KMP helpers for comparing URL origins (`scheme://host:effectivePort`) consistently
 * when enforcing credential boundaries across provider and MCP edits.
 */
object UrlOrigin {
    private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")

    /**
     * Returns a normalized `scheme://host:effectivePort` string, or `null` when
     * [rawUrl] is not a valid absolute URL with an explicit scheme and host.
     */
    fun normalize(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        val schemeSep = trimmed.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = trimmed.substring(0, schemeSep).lowercase()
        if (!SCHEME_RE.matches(scheme)) return null
        val afterScheme = trimmed.substring(schemeSep + 3)
        val authority = extractAuthority(afterScheme) ?: return null
        val hostPort = parseHostAndPort(authority) ?: return null
        val port = resolveEffectivePort(scheme, hostPort.second) ?: return null
        val host = hostPort.first.lowercase()
        if (host.isEmpty()) return null
        val formattedHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
        return "$scheme://$formattedHost:$port"
    }

    /** Resolves the effective port for [scheme] and optional explicit [explicitPort]. */
    fun effectivePort(scheme: String, explicitPort: Int? = null): Int? =
        resolveEffectivePort(scheme.lowercase(), explicitPort)

    /** Returns `true` only when both URLs parse to the exact same normalized origin. */
    fun sameOrigin(firstUrl: String, secondUrl: String): Boolean {
        val first = normalize(firstUrl) ?: return false
        val second = normalize(secondUrl) ?: return false
        return first == second
    }

    private fun extractAuthority(afterScheme: String): String? {
        val end = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val raw = if (end >= 0) afterScheme.substring(0, end) else afterScheme
        if (raw.isEmpty()) return null
        val at = raw.lastIndexOf('@')
        return if (at >= 0) raw.substring(at + 1) else raw
    }

    private fun parseHostAndPort(authority: String): Pair<String, Int?>? {
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close <= 1) return null
            val host = authority.substring(1, close)
            val rest = authority.substring(close + 1)
            if (rest.isEmpty()) return host to null
            if (!rest.startsWith(':')) return null
            val port = parsePortNumber(rest.substring(1)) ?: return null
            return host to port
        }
        val colon = authority.indexOf(':')
        if (colon < 0) return authority to null
        if (authority.indexOf(':', colon + 1) >= 0) return null
        val host = authority.substring(0, colon)
        val port = parsePortNumber(authority.substring(colon + 1)) ?: return null
        return host to port
    }

    private fun parsePortNumber(raw: String): Int? {
        if (raw.isEmpty() || !raw.all { it in '0'..'9' }) return null
        return raw.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    private fun resolveEffectivePort(scheme: String, explicitPort: Int?): Int? {
        if (explicitPort != null) return explicitPort.takeIf { it in 1..65535 }
        return when (scheme) {
            "http", "ws" -> 80
            "https", "wss" -> 443
            else -> null
        }
    }
}
