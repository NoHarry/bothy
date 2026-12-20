package cc.noharry.bothy.desktop.server

import cc.noharry.agent.models.ModelProviderCatalog
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Resolves accurate model context window limits from explicit user config, `:agent-models`'
 * embedded vendor catalog (`EmbeddedServicesCatalog`), and conservative family heuristics.
 */
internal object DesktopContextWindowCatalog {
    private data class CatalogIndex(
        val byProviderAndModel: Map<Pair<String, String>, Long>,
        val byModelOnly: Map<String, Long>,
    )

    private val index: CatalogIndex by lazy(::loadCatalogIndex)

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
    }

    fun lookupFromCatalog(providerId: String, modelId: String): Long? {
        val rawModel = modelId.trim().lowercase()
        if (rawModel.isEmpty()) return null
        val canonicalProvider = ModelProviderCatalog.find(providerId)?.id?.lowercase() ?: providerId.trim().lowercase()
        val candidates = modelIdCandidates(rawModel)
        for (m in candidates) {
            index.byProviderAndModel[canonicalProvider to m]?.let { return it }
        }
        for (m in candidates) {
            index.byModelOnly[m]?.let { return it }
        }
        return null
    }

    private fun modelIdCandidates(lowerModel: String): List<String> = buildList {
        add(lowerModel)
        val withoutTag = lowerModel.substringBefore(':')
        if (withoutTag != lowerModel && withoutTag.isNotEmpty()) add(withoutTag)
        val afterSlash = lowerModel.substringAfterLast('/')
        if (afterSlash != lowerModel && afterSlash.isNotEmpty()) add(afterSlash)
    }

    private const val SERVICES_CATALOG_RESOURCE = "cc/noharry/agent/appserver/models/services.json"

    private fun loadCatalogIndex(): CatalogIndex {
        val byPair = LinkedHashMap<Pair<String, String>, Long>()
        val byModel = LinkedHashMap<String, Long>()
        val rawJson = runCatching {
            ModelProviderCatalog::class.java.classLoader
                ?.getResourceAsStream(SERVICES_CATALOG_RESOURCE)
                ?.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        }.getOrNull() ?: return CatalogIndex(emptyMap(), emptyMap())
        val root = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: return CatalogIndex(emptyMap(), emptyMap())
        val services = root["services"] as? JsonArray ?: return CatalogIndex(emptyMap(), emptyMap())
        for (srvEl in services) {
            val srv = srvEl as? JsonObject ?: continue
            val srvId = (srv["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val models = srv["models"] as? JsonArray ?: continue
            indexServiceModels(srvId, models, byPair, byModel)
        }
        return CatalogIndex(byPair, byModel)
    }

    private fun indexServiceModels(
        srvId: String,
        models: JsonArray,
        byPair: MutableMap<Pair<String, String>, Long>,
        byModel: MutableMap<String, Long>,
    ) {
        for (mEl in models) {
            val mObj = mEl as? JsonObject ?: continue
            val ctx = (mObj["contextWindow"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L } ?: continue
            val id = (mObj["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val aliases = (mObj["aliases"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
            }.orEmpty()
            for (name in (listOf(id) + aliases).filter { it.isNotEmpty() }) {
                if (srvId.isNotEmpty()) byPair.putIfAbsent(srvId to name, ctx)
                byModel.putIfAbsent(name, ctx)
            }
        }
    }
}
