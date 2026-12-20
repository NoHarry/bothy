@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.ModelProvider

private val PROVIDER_ID_SANITIZE_RE = Regex("[^a-z0-9._-]+")
private val MULTI_DASH_RE = Regex("-{2,}")
private val HOST_SLUG_SKIP = setOf("api", "www", "v1", "v2", "ai", "cloud", "gateway", "proxy", "openai")

/**
 * Derives a guaranteed-unique ASCII provider ID for a newly created provider so adding a provider
 * with a blank label, non-ASCII/Chinese label, or colliding name NEVER overwrites an existing one.
 */
fun deriveUniqueProviderId(
    rawLabel: String,
    baseUrl: String,
    fallbackProvider: ModelProvider,
    existingIds: Set<String>,
): String {
    val sanitized = sanitizeProviderSlug(rawLabel)
    val base = sanitized
        ?: extractHostSlug(baseUrl)
        ?: fallbackProvider.name.lowercase()
    val taken = existingIds.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    if (base !in taken) return base
    var suffix = 2
    while ("$base-$suffix" in taken) {
        suffix += 1
    }
    return "$base-$suffix"
}

internal fun sanitizeProviderSlug(raw: String): String? {
    val cleaned = raw.trim().lowercase()
        .replace(PROVIDER_ID_SANITIZE_RE, "-")
        .replace(MULTI_DASH_RE, "-")
        .trim('-', '.')
    return cleaned.takeIf { it.isNotEmpty() && it.any(Char::isLetterOrDigit) }
}

private fun extractHostSlug(baseUrl: String): String? {
    val trimmed = baseUrl.trim()
    val withoutScheme = trimmed.substringAfter("://", trimmed)
    val hostPort = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    val host = hostPort.substringBefore(':').lowercase()
    if (host.isEmpty() || host == "localhost" || host.all { it.isDigit() || it == '.' }) return null
    val parts = host.split('.').filter { it.isNotBlank() }
    val meaningful = if (parts.size >= 2) parts.dropLast(1) else parts
    val chosen = meaningful.firstOrNull { it !in HOST_SLUG_SKIP } ?: meaningful.firstOrNull()
    return chosen?.let(::sanitizeProviderSlug)
}

internal fun providerForWire(wire: String, providerId: String): ModelProvider {
    val norm = wire.lowercase()
    val isAnthropic = "anthropic" in norm || norm == "messages" || providerId.equals("anthropic", ignoreCase = true)
    return if (isAnthropic) ModelProvider.ANTHROPIC else ModelProvider.OPENAI
}

suspend fun BothyStore.refreshConfiguredProviders() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val result = client.listDesktopProviders()
        if (isStaleGeneration(generation)) return
        updateStateImmediate { it.copy(configuredProviders = result.providers) }
    } catch (_: Throwable) {
        // Ignore on hosts without desktop/providers/list (e.g., mobile servers).
    }
}

suspend fun BothyStore.refreshPlugins() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val list = client.listPlugins()
        if (isStaleGeneration(generation)) return
        updateStateImmediate { it.copy(plugins = list) }
    } catch (_: Throwable) {
        // Keep last known plugins list on hosts without plugins/list.
    }
}
