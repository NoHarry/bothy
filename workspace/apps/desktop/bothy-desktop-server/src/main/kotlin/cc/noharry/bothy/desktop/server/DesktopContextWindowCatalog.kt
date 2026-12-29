package cc.noharry.bothy.desktop.server

import cc.noharry.agent.models.ModelContextWindowCatalog

/**
 * Resolves accurate model context window limits from explicit user config, `:agent-kit`'s shared
 * pure-KMP [ModelContextWindowCatalog], and desktop-specific family heuristics.
 */
internal object DesktopContextWindowCatalog {
    fun resolve(
        providerId: String,
        modelId: String,
        explicitOverride: Long? = null,
        configuredModelLimit: Long? = null,
    ): Long? {
        explicitOverride?.takeIf { it > 0L }?.let { return it }
        configuredModelLimit?.takeIf { it > 0L }?.let { return it }
        lookupFromCatalog(providerId, modelId)?.let { return it }
        return DesktopPolicyParsers.inferHeuristicContextWindow(providerId, modelId)
            ?: ModelContextWindowCatalog.resolve(providerId, modelId)
    }

    fun lookupFromCatalog(providerId: String, modelId: String): Long? =
        ModelContextWindowCatalog.lookupFromCatalog(providerId, modelId)
}
