package cc.noharry.bothy.desktop.gui.settings

import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderProfileOption
import cc.noharry.bothy.client.protocol.DesktopProviderItemDto
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConfiguredModelMeta

/** Read-only view model for one configured provider row in Desktop Settings -> Models & Providers. */
data class DesktopProviderSummary(
    val providerId: String,
    val displayName: String,
    val provider: ModelProvider,
    val endpoint: ProviderEndpoint,
    val baseUrl: String,
    val hasApiKey: Boolean,
    val activeModel: String,
    val isActiveProfile: Boolean,
    val catalog: List<ConfiguredModelMeta>,
    val isCatalogPersisted: Boolean,
) {
    val enabledCount: Int get() = catalog.count { it.enabled }
}

/**
 * Merges newly fetched model IDs into [existing] without clobbering any existing entry's
 * `enabled`, `contextWindow`, `supportsImages`, or `supportsReasoning` fields.
 */
fun mergeFetchedProviderModels(
    existing: List<ConfiguredModelMeta>,
    fetchedIds: List<String>,
    defaultEnabledForNew: Boolean = true,
): List<ConfiguredModelMeta> {
    val merged = LinkedHashMap<String, ConfiguredModelMeta>()
    existing.forEach { entry ->
        val id = entry.id.trim()
        if (id.isNotEmpty() && id !in merged) {
            merged[id] = entry.copy(id = id)
        }
    }
    fetchedIds.forEach { rawId ->
        val id = rawId.trim()
        if (id.isNotEmpty() && id !in merged) {
            merged[id] = ConfiguredModelMeta(id = id, enabled = defaultEnabledForNew)
        }
    }
    return merged.values.toList()
}

/** Resolves the effective model catalog for a provider (persisted list wins; otherwise seeds from known IDs). */
fun resolveProviderModelCatalog(
    savedCatalog: List<ConfiguredModelMeta>,
    knownModelIds: List<String>,
): List<ConfiguredModelMeta> {
    if (savedCatalog.isNotEmpty()) {
        return mergeFetchedProviderModels(savedCatalog, emptyList())
    }
    return knownModelIds
        .map(String::trim)
        .filter(String::isNotEmpty)
        .distinct()
        .map { ConfiguredModelMeta(id = it, enabled = true) }
}

/** Returns a new catalog with [modelId]'s enabled flag updated (appending it if absent). */
fun toggleModelInCatalog(
    catalog: List<ConfiguredModelMeta>,
    modelId: String,
    enabled: Boolean,
): List<ConfiguredModelMeta> {
    val trimmed = modelId.trim()
    if (trimmed.isEmpty()) return catalog
    var found = false
    val updated = catalog.map { entry ->
        if (entry.id == trimmed) {
            found = true
            entry.copy(enabled = enabled)
        } else {
            entry
        }
    }
    return if (found) updated else updated + ConfiguredModelMeta(id = trimmed, enabled = enabled)
}

/** Sets [enabled] on all catalog entries whose IDs are in [visibleIds], preserving others. */
fun setVisibleModelsEnabled(
    catalog: List<ConfiguredModelMeta>,
    visibleIds: Set<String>,
    enabled: Boolean,
): List<ConfiguredModelMeta> = catalog.map { entry ->
    if (entry.id in visibleIds) entry.copy(enabled = enabled) else entry
}

/** Inserts or replaces [meta] in [catalog], preserving order for existing entries. */
fun upsertModelInCatalog(
    catalog: List<ConfiguredModelMeta>,
    meta: ConfiguredModelMeta,
): List<ConfiguredModelMeta> {
    val trimmed = meta.id.trim()
    if (trimmed.isEmpty()) return catalog
    val normalized = meta.copy(id = trimmed)
    var replaced = false
    val updated = catalog.map { entry ->
        if (entry.id == trimmed) {
            replaced = true
            normalized
        } else {
            entry
        }
    }
    return if (replaced) updated else updated + normalized
}

/** Removes [modelId] from [catalog]. */
fun removeModelFromCatalog(
    catalog: List<ConfiguredModelMeta>,
    modelId: String,
): List<ConfiguredModelMeta> = catalog.filterNot { it.id == modelId.trim() }

/** Case-insensitive substring filter over [catalog]. */
fun filterCatalogModels(
    catalog: List<ConfiguredModelMeta>,
    query: String,
): List<ConfiguredModelMeta> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return catalog
    return catalog.filter { it.id.lowercase().contains(needle) }
}

/** Projects [state] and persisted [catalogs] into ordered configured provider cards for Settings -> Models. */
fun buildDesktopProviderSummaries(
    state: BothyState,
    catalogs: Map<String, List<ConfiguredModelMeta>>,
): List<DesktopProviderSummary> {
    val editor = state.configEditor
    if (state.configuredProviders.isNotEmpty()) {
        return state.configuredProviders.map { dto ->
            buildDesktopProviderItemSummary(dto, editor, state, catalogs)
        }
    }
    if (editor.profileOptions.isNotEmpty()) {
        return editor.profileOptions.map { option ->
            buildOptionSummary(option, editor, state, catalogs)
        }
    }
    val hasActive = editor.profileId.isNotBlank() ||
        editor.baseUrl.isNotBlank() ||
        editor.hasApiKey ||
        editor.model.isNotBlank()
    if (!hasActive) return emptyList()
    val id = editor.profileId.ifBlank { editor.provider.wireName }
    val saved = catalogs[id].orEmpty()
    val known = collectKnownModelIds(id, editor.model, editor.modelOptions, state.services)
    return listOf(
        DesktopProviderSummary(
            providerId = id,
            displayName = resolveProviderDisplayName(id, editor.profileLabel, state.services, editor.baseUrl),
            provider = editor.provider,
            endpoint = editor.endpoint,
            baseUrl = editor.baseUrl,
            hasApiKey = editor.hasApiKey,
            activeModel = editor.model,
            isActiveProfile = true,
            catalog = resolveProviderModelCatalog(saved, known),
            isCatalogPersisted = saved.isNotEmpty(),
        ),
    )
}

private fun buildDesktopProviderItemSummary(
    dto: DesktopProviderItemDto,
    editor: ProviderEditState,
    state: BothyState,
    catalogs: Map<String, List<ConfiguredModelMeta>>,
): DesktopProviderSummary {
    val isActive = dto.active || dto.id.equals(state.config.providerId, ignoreCase = true)
    val (provider, endpoint) = wireToDesktopProviderAndEndpoint(dto.wire, dto.id)
    val saved = catalogs[dto.id].orEmpty()
    val activeModel = if (isActive) editor.model.ifEmpty { dto.model } else dto.model
    val known = collectKnownModelIds(
        providerId = dto.id,
        activeModel = activeModel,
        modelOptions = if (isActive) editor.modelOptions else emptyList(),
        services = state.services,
        extraModels = dto.models + state.fetchedModelsByProvider[dto.id].orEmpty(),
    )
    val effectiveBaseUrl = if (isActive && dto.baseUrl.isBlank()) editor.baseUrl else dto.baseUrl
    return DesktopProviderSummary(
        providerId = dto.id,
        displayName = resolveProviderDisplayName(dto.id, dto.label, state.services, effectiveBaseUrl),
        provider = if (isActive && dto.wire.isBlank()) editor.provider else provider,
        endpoint = if (isActive && dto.wire.isBlank()) editor.endpoint else endpoint,
        baseUrl = effectiveBaseUrl,
        hasApiKey = if (isActive) (dto.hasApiKey || editor.hasApiKey) else dto.hasApiKey,
        activeModel = activeModel,
        isActiveProfile = isActive,
        catalog = resolveProviderModelCatalog(saved, known),
        isCatalogPersisted = saved.isNotEmpty(),
    )
}

private fun wireToDesktopProviderAndEndpoint(wire: String, providerId: String): Pair<ModelProvider, ProviderEndpoint> {
    val norm = wire.lowercase()
    val isAnthropic = "anthropic" in norm || norm == "messages" || providerId.equals("anthropic", ignoreCase = true)
    val provider = if (isAnthropic) ModelProvider.ANTHROPIC else ModelProvider.OPENAI
    val endpoint = when {
        isAnthropic -> ProviderEndpoint.MESSAGES
        "responses" in norm -> ProviderEndpoint.RESPONSES
        else -> ProviderEndpoint.CHAT_COMPLETIONS
    }
    return provider to endpoint
}

private fun buildOptionSummary(
    option: ProviderProfileOption,
    editor: ProviderEditState,
    state: BothyState,
    catalogs: Map<String, List<ConfiguredModelMeta>>,
): DesktopProviderSummary {
    val isActive = option.selected || option.id == editor.profileId
    val saved = catalogs[option.id].orEmpty()
    val known = collectKnownModelIds(
        providerId = option.id,
        activeModel = if (isActive) editor.model.ifEmpty { option.model } else option.model,
        modelOptions = if (isActive) editor.modelOptions else emptyList(),
        services = state.services,
        extraModels = option.models + state.fetchedModelsByProvider[option.id].orEmpty(),
    )
    val optionBaseUrl = if (isActive) editor.baseUrl else ""
    return DesktopProviderSummary(
        providerId = option.id,
        displayName = resolveProviderDisplayName(option.id, option.label, state.services, optionBaseUrl),
        provider = if (isActive) editor.provider else option.provider,
        endpoint = if (isActive) editor.endpoint else option.endpoint,
        baseUrl = optionBaseUrl,
        hasApiKey = if (isActive) editor.hasApiKey else option.ready,
        activeModel = if (isActive) editor.model.ifEmpty { option.model } else option.model,
        isActiveProfile = isActive,
        catalog = resolveProviderModelCatalog(saved, known),
        isCatalogPersisted = saved.isNotEmpty(),
    )
}
