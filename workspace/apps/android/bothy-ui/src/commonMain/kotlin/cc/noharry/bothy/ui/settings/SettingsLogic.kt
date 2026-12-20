package cc.noharry.bothy.ui.settings

import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.costUsd
import cc.noharry.bothy.client.protocol.UrlOrigin
import cc.noharry.bothy.client.protocol.totalTokens
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.TransportKind
import kotlin.math.abs
import kotlin.math.roundToLong

/** Aggregated usage metrics derived from [UsageData] for [UsageDataScreen]. */
internal data class UsageSummary(
    val total: ModelUsage = ModelUsage(),
    val byModel: List<Pair<String, ModelUsage>> = emptyList(),
    val sortedDays: List<String> = emptyList(),
    val totalCostUsd: Double = 0.0,
    val hasCost: Boolean = false,
    val hasUnpricedModels: Boolean = false,
)

/** Aggregates per-model, per-day, and estimated USD cost totals from [data]. */
internal fun aggregateUsage(data: UsageData): UsageSummary {
    val byModelMap = linkedMapOf<String, ModelUsage>()
    var total = ModelUsage()
    for (dayModels in data.days.values) {
        for ((model, usage) in dayModels) {
            total += usage
            byModelMap[model] = (byModelMap[model] ?: ModelUsage()) + usage
        }
    }
    var totalCostUsd = 0.0
    var hasCost = false
    var hasUnpricedModels = false
    for ((model, usage) in byModelMap) {
        val usd = data.prices.costUsd(model, usage)
        if (usd != null) {
            hasCost = true
            totalCostUsd += usd
        } else if (usage.totalTokens > 0L) {
            hasUnpricedModels = true
        }
    }
    val sortedModels = byModelMap.entries
        .sortedByDescending { it.value.totalTokens }
        .map { it.key to it.value }
    val sortedDays = data.days.keys.sortedDescending()
    return UsageSummary(
        total = total,
        byModel = sortedModels,
        sortedDays = sortedDays,
        totalCostUsd = totalCostUsd,
        hasCost = hasCost,
        hasUnpricedModels = hasUnpricedModels,
    )
}

/** Pure-KMP thousands-separated integer formatter (e.g. `1234567` -> `"1,234,567"`). */
internal fun formatIntWithCommas(value: Long): String {
    val negative = value < 0L
    val digits = abs(value).toString()
    val buf = StringBuilder(digits.length + digits.length / 3 + 1)
    if (negative) buf.append('-')
    for (i in digits.indices) {
        if (i > 0 && (digits.length - i) % 3 == 0) buf.append(',')
        buf.append(digits[i])
    }
    return buf.toString()
}

/** Pure-KMP fixed 3-decimal USD formatter (e.g. `0.1256` -> `"$0.126"`). */
internal fun formatUsd(amount: Double): String {
    if (!amount.isFinite()) return "$0.000"
    val negative = amount < 0.0
    val millis = abs(amount * 1000.0).roundToLong()
    val whole = millis / 1000L
    val frac = (millis % 1000L).toString().padStart(3, '0')
    val prefix = if (negative && millis > 0L) "-$" else "$"
    return "$prefix$whole.$frac"
}

/** Whether editing a provider requires entering a fresh non-empty API key. */
internal fun requiresFreshProviderApiKey(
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

/** Whether editing an existing MCP server changed its URL origin. */
internal fun isMcpOriginChanged(existingUrl: String?, currentUrl: String): Boolean {
    val previous = existingUrl?.trim().orEmpty()
    if (previous.isEmpty()) return false
    return !UrlOrigin.sameOrigin(previous, currentUrl)
}

/** Deduplicated list of selectable model IDs for the active profile quick picker. */
internal fun activeModelCandidates(
    editor: ProviderEditState,
    services: List<ServiceView>,
): List<String> = buildList {
    if (editor.model.isNotBlank()) add(editor.model.trim())
    addAll(editor.modelOptions.map(String::trim).filter(String::isNotEmpty))
    val matchedService = services.firstOrNull {
        it.id.equals(editor.service, ignoreCase = true) ||
            it.id.equals(editor.profileId, ignoreCase = true)
    }
    matchedService?.models?.map(String::trim)?.filter(String::isNotEmpty)?.let(::addAll)
}.distinct()

/** Whether the connected host exposes a startup-enforced sandbox policy worth displaying. */
internal fun shouldShowSandboxStatus(state: BothyState): Boolean {
    if (!state.connected) return false
    val caps = state.serverCapabilities
    val hasWorkspace = !caps.workspaceRoot.isNullOrBlank() || !state.workspacePath.isNullOrBlank()
    return hasWorkspace ||
        state.deviceStatus.isDesktop ||
        caps.shellEnabled ||
        ServerFeatures.SCRIPTS in caps.features
}

/** Whether applying [(kind, host, port)] modifies the persisted transport tuple. */
internal fun hasTransportConfigChanged(
    current: AppPreferencesSnapshot,
    kind: TransportKind,
    host: String,
    port: Int?,
): Boolean {
    if (kind != current.transportKind) return true
    if (kind != TransportKind.TCP) return false
    val normalizedHost = host.trim()
    val effectiveHost = normalizedHost.ifEmpty { current.tcpHost }
    val effectivePort = port?.takeIf { it in 1..65535 } ?: current.tcpPort
    return effectiveHost != current.tcpHost || effectivePort != current.tcpPort
}
