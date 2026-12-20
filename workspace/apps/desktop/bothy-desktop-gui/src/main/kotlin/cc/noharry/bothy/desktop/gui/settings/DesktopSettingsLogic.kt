package cc.noharry.bothy.desktop.gui.settings

import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.bothy.client.protocol.UrlOrigin
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.settings.SettingsRoute
import kotlin.math.abs
import kotlin.math.round

/** Ordered desktop settings navigation sections matching DSH & frontier-agent settings layout. */
enum class DesktopSettingsSection {
    GENERAL,
    MODELS,
    TOOLS_MCP,
    MEMORY,
    USAGE_DATA,
    SHORTCUTS,
}

/** Supported wire protocol choices presented as desktop selector chips. */
enum class DesktopWireProtocol(
    val provider: ModelProvider,
    val endpoint: ProviderEndpoint,
    val label: String,
) {
    OPENAI_RESPONSES(ModelProvider.OPENAI, ProviderEndpoint.RESPONSES, "OpenAI Responses"),
    CHAT_COMPLETIONS(ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "Chat Completions"),
    ANTHROPIC_MESSAGES(ModelProvider.ANTHROPIC, ProviderEndpoint.MESSAGES, "Anthropic Messages"),
    ;

    companion object {
        fun from(provider: ModelProvider, endpoint: ProviderEndpoint): DesktopWireProtocol = when {
            provider == ModelProvider.ANTHROPIC || endpoint == ProviderEndpoint.MESSAGES -> ANTHROPIC_MESSAGES
            endpoint == ProviderEndpoint.RESPONSES -> OPENAI_RESPONSES
            else -> CHAT_COMPLETIONS
        }
    }
}

/** Maps shared [SettingsRoute] entry points onto desktop [DesktopSettingsSection] tabs. */
fun SettingsRoute.toDesktopSettingsSection(): DesktopSettingsSection = when (this) {
    SettingsRoute.Home, SettingsRoute.AppearanceLanguage, SettingsRoute.DeviceControl -> DesktopSettingsSection.GENERAL
    SettingsRoute.Models -> DesktopSettingsSection.MODELS
    SettingsRoute.ToolsMcpSkills -> DesktopSettingsSection.TOOLS_MCP
    SettingsRoute.Memory -> DesktopSettingsSection.MEMORY
    SettingsRoute.UsageData -> DesktopSettingsSection.USAGE_DATA
}

/** Filters settings rail sections by bilingual section titles and capability keywords. */
fun filterDesktopSettingsSections(query: String): List<DesktopSettingsSection> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return DesktopSettingsSection.entries
    return DesktopSettingsSection.entries.filter { section ->
        sectionSearchKeywords(section).any { it.contains(needle) }
    }
}

private fun sectionSearchKeywords(section: DesktopSettingsSection): List<String> = when (section) {
    DesktopSettingsSection.GENERAL ->
        listOf("general", "通用", "外观", "theme", "主题", "dark", "light", "language", "语言", "中文", "english", "connection", "连接", "tcp", "local", "remote", "server")
    DesktopSettingsSection.MODELS ->
        listOf("models", "providers", "模型", "服务商", "api", "key", "openai", "anthropic", "deepseek", "gemini", "context", "上下文", "vision", "图片", "reasoning", "思考", "base url")
    DesktopSettingsSection.TOOLS_MCP ->
        listOf("tools", "mcp", "acp", "skills", "工具", "技能", "插件", "plugin", "server", "http", "代理")
    DesktopSettingsSection.MEMORY ->
        listOf("memory", "记忆", "facts", "偏好", "长期记忆")
    DesktopSettingsSection.USAGE_DATA ->
        listOf("usage", "data", "用量", "数据", "token", "cost", "费用", "cache", "清空", "clear")
    DesktopSettingsSection.SHORTCUTS ->
        listOf("shortcuts", "keyboard", "快捷键", "按键", "hotkeys", "cmd", "ctrl", "esc", "enter")
}

/** Human-readable wire protocol pill label for [endpoint]. */
fun protocolDisplayName(endpoint: ProviderEndpoint): String = when (endpoint) {
    ProviderEndpoint.RESPONSES -> DesktopWireProtocol.OPENAI_RESPONSES.label
    ProviderEndpoint.CHAT_COMPLETIONS -> DesktopWireProtocol.CHAT_COMPLETIONS.label
    ProviderEndpoint.MESSAGES -> DesktopWireProtocol.ANTHROPIC_MESSAGES.label
}

private val CONTEXT_WINDOW_PATTERN = Regex("^(\\d+(?:\\.\\d+)?)([km])?$", RegexOption.IGNORE_CASE)

/**
 * Parses a human-friendly context window string (`128k`, `200K`, `1m`, `1.5m`, `200000`, `200,000`)
 * into a positive integer token count, or returns `null` if blank or invalid.
 */
fun parseContextWindowInput(raw: String): Int? {
    val normalized = raw.trim().replace(",", "").replace("_", "")
    if (normalized.isEmpty()) return null
    val match = CONTEXT_WINDOW_PATTERN.matchEntire(normalized) ?: return null
    val base = match.groupValues[1].toDoubleOrNull() ?: return null
    val scale = when (match.groupValues[2].lowercase()) {
        "k" -> 1_000.0
        "m" -> 1_000_000.0
        else -> 1.0
    }
    val scaled = base * scale
    if (!scaled.isFinite() || scaled <= 0.0 || scaled > Int.MAX_VALUE.toDouble()) return null
    val rounded = round(scaled)
    if (abs(scaled - rounded) >= 1e-6) return null
    return rounded.toInt().takeIf { it > 0 }
}

/**
 * Formats a positive token count into a concise badge/field string (`128k`, `1m`, `1.5m`, `131072`)
 * that round-trips cleanly through [parseContextWindowInput].
 */
fun formatContextWindowShort(tokens: Int?): String {
    if (tokens == null || tokens <= 0) return ""
    return when {
        tokens % 1_000_000 == 0 -> "${tokens / 1_000_000}m"
        tokens > 1_000_000 && tokens % 100_000 == 0 ->
            "${tokens / 1_000_000}.${(tokens % 1_000_000) / 100_000}m"
        tokens % 1_000 == 0 -> "${tokens / 1_000}k"
        else -> tokens.toString()
    }
}

/** Whether applying [(kind, host, port)] modifies the persisted transport tuple. */
internal fun hasDesktopTransportChanged(
    current: AppPreferencesSnapshot,
    kind: TransportKind,
    host: String,
    port: Int?,
): Boolean {
    if (kind != current.transportKind) return true
    if (kind != TransportKind.TCP) return false
    val effectiveHost = host.trim().ifEmpty { current.tcpHost }
    val effectivePort = port?.takeIf { it in 1..65535 } ?: current.tcpPort
    return effectiveHost != current.tcpHost || effectivePort != current.tcpPort
}

/** Validates TCP host & port strings, returning `(host to port)` or a localized error message. */
internal fun validateDesktopTcpTarget(
    host: String,
    portText: String,
    isZh: Boolean,
): Pair<Pair<String, Int>?, String?> {
    val trimmedHost = host.trim()
    if (trimmedHost.isEmpty()) {
        return null to if (isZh) "请输入有效的主机地址。" else "Enter a valid host address."
    }
    val port = portText.trim().toIntOrNull()
    if (port == null || port !in 1..65535) {
        return null to if (isZh) "请输入有效端口（1–65535）。" else "Enter a valid port (1–65535)."
    }
    return (trimmedHost to port) to null
}

/** Whether editing an existing provider requires entering a fresh non-empty API key. */
internal fun requiresFreshDesktopApiKey(
    isCreate: Boolean,
    openedHasApiKey: Boolean,
    openedProvider: ModelProvider,
    openedBaseUrl: String,
    currentProvider: ModelProvider,
    currentBaseUrl: String,
): Boolean {
    if (isCreate || !openedHasApiKey) return false
    val providerChanged = currentProvider != openedProvider
    val originChanged = !UrlOrigin.sameOrigin(openedBaseUrl, currentBaseUrl)
    return providerChanged || originChanged
}

/** Validates connection fields before saving/creating a provider profile. */
internal fun validateDesktopProviderConnection(
    isCreate: Boolean,
    openedProfileId: String,
    activeProfileId: String,
    baseUrl: String,
    apiKey: String,
    requiresFreshKey: Boolean,
    isZh: Boolean,
    knownProfileIds: Set<String> = emptySet(),
): String? = when {
    baseUrl.trim().isEmpty() || UrlOrigin.normalize(baseUrl.trim()) == null ->
        if (isZh) "请输入有效的接口地址 (Base URL)。" else "Enter a valid Base URL."
    requiresFreshKey && apiKey.trim().isEmpty() ->
        if (isZh) "接口地址来源或协议已变更，请重新输入 API Key。" else "Origin or protocol changed; enter a fresh API key."
    !isCreate &&
        openedProfileId.isNotEmpty() &&
        activeProfileId.isNotEmpty() &&
        !activeProfileId.equals(openedProfileId, ignoreCase = true) &&
        knownProfileIds.none { it.equals(openedProfileId, ignoreCase = true) } ->
        if (isZh) "当前激活的服务商已变更，请刷新后重试。" else "Active provider changed while editing."
    else -> null
}

/** Collects deduplicated candidate model IDs for a provider from active config, fetched options, and presets. */
internal fun collectKnownModelIds(
    providerId: String,
    activeModel: String,
    modelOptions: List<String>,
    services: List<ServiceView>,
    extraModels: List<String> = emptyList(),
): List<String> = buildList {
    if (activeModel.isNotBlank()) add(activeModel.trim())
    modelOptions.map(String::trim).filter(String::isNotEmpty).forEach(::add)
    extraModels.map(String::trim).filter(String::isNotEmpty).forEach(::add)
    val preset = services.firstOrNull {
        it.id.equals(providerId, ignoreCase = true) || it.label.equals(providerId, ignoreCase = true)
    }
    preset?.defaultModel?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
    preset?.models?.map(String::trim)?.filter(String::isNotEmpty)?.forEach(::add)
}.distinct()

private val GENERIC_VENDOR_PROVIDER_IDS = setOf(
    "openai", "anthropic", "deepseek", "google", "gemini", "ollama", "ollama_anthropic", "ollama_responses", "openai-compatible",
)

private val OFFICIAL_HOSTS_BY_VENDOR = mapOf(
    "openai" to setOf("api.openai.com"),
    "anthropic" to setOf("api.anthropic.com"),
    "deepseek" to setOf("api.deepseek.com"),
    "google" to setOf("generativelanguage.googleapis.com", "aiplatform.googleapis.com"),
    "gemini" to setOf("generativelanguage.googleapis.com", "aiplatform.googleapis.com"),
    "ollama" to setOf("localhost", "127.0.0.1", "::1", "ollama.com"),
    "ollama_anthropic" to setOf("ollama.com"),
    "ollama_responses" to setOf("ollama.com"),
)

/** Extracts a concise host[:port] label from [baseUrl] for displaying custom gateway endpoints. */
internal fun extractProviderHostLabel(baseUrl: String): String? {
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return null
    val withoutScheme = trimmed.substringAfter("://", "")
    if (withoutScheme.isEmpty()) return null
    val authority = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#').trim().lowercase()
    return authority.takeIf { it.isNotEmpty() }
}

/** True when a generic built-in vendor ID (e.g. `openai`) actually points to a custom third-party host. */
internal fun isShadowedGenericProvider(providerId: String, baseUrl: String): Boolean {
    val key = providerId.trim().lowercase()
    if (key !in GENERIC_VENDOR_PROVIDER_IDS) return false
    val hostPort = extractProviderHostLabel(baseUrl) ?: return false
    val host = hostPort.substringBefore(':')
    val official = OFFICIAL_HOSTS_BY_VENDOR[key].orEmpty()
    return host !in official
}

/** Resolves a friendly provider display label using matching service presets when the endpoint matches. */
internal fun resolveProviderDisplayName(
    providerId: String,
    fallbackLabel: String,
    services: List<ServiceView>,
    baseUrl: String = "",
): String {
    if (isShadowedGenericProvider(providerId, baseUrl)) {
        val customFallback = fallbackLabel.trim().takeIf { it.isNotEmpty() && !it.equals(providerId, ignoreCase = true) }
        return customFallback ?: extractProviderHostLabel(baseUrl) ?: providerId
    }
    val matched = services.firstOrNull { it.id.equals(providerId, ignoreCase = true) }
    return matched?.label?.takeIf { it.isNotBlank() }
        ?: fallbackLabel.takeIf { it.isNotBlank() }
        ?: providerId
}
