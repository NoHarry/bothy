@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.core.OfficialProviderEndpoint
import cc.noharry.agent.appserver.models.CoreModelsPlugin
import cc.noharry.agent.model.WireModelClientFactory
import cc.noharry.agent.model.WireModelClientSpec
import cc.noharry.agent.models.ModelApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelClientException
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Bridges canonical [CoreModelsPlugin.clientFactory] with deterministic `mock` script playback and
 * graceful unconfigured-model errors for interactive desktop startup before `/connect`.
 */
internal class DesktopWireModelClientFactory(
    private val mockScript: List<DesktopMockRound> = emptyList(),
    private val allowUnconfiguredModel: Boolean = true,
    private val delegate: WireModelClientFactory = CoreModelsPlugin.clientFactory(),
) : WireModelClientFactory {
    private val mockClient = ScriptedDesktopModelClient(mockScript)

    override fun create(spec: WireModelClientSpec): ModelClient {
        val wire = spec.providerWireName.trim().lowercase()
        if (wire == "mock" || spec.baseUrl.endsWith("/mock")) return mockClient
        val isLocal = isLoopback(spec.baseUrl)
        if (!isLocal && spec.apiKeyProvider().isBlank()) {
            if (!allowUnconfiguredModel) {
                throw IllegalStateException("Missing API key for provider wire '${spec.providerWireName}' (${spec.baseUrl}).")
            }
            return UnconfiguredDesktopModelClient(
                "No API key configured for ${spec.model} (${spec.baseUrl}). Run /connect or set the provider API key.",
            )
        }
        return delegate.create(spec)
    }

    private fun isLoopback(url: String): Boolean {
        val lower = url.lowercase()
        return "://127.0.0.1" in lower || "://localhost" in lower || "://[::1]" in lower
    }

    companion object {
        fun officialEndpoints(): List<OfficialProviderEndpoint> =
            CoreModelsPlugin.officialEndpoints() + listOf(
                OfficialProviderEndpoint("deepseek", "https://api.deepseek.com/v1", ModelApi.OPENAI_COMPLETIONS),
                OfficialProviderEndpoint("ollama", "https://ollama.com/v1", ModelApi.OPENAI_COMPLETIONS),
                OfficialProviderEndpoint("ollama", "https://ollama.com", ModelApi.OPENAI_COMPLETIONS),
                OfficialProviderEndpoint("ollama_anthropic", "https://ollama.com/v1", ModelApi.ANTHROPIC_MESSAGES),
                OfficialProviderEndpoint("ollama_anthropic", "https://ollama.com", ModelApi.ANTHROPIC_MESSAGES),
                OfficialProviderEndpoint("ollama_responses", "https://ollama.com/v1", ModelApi.OPENAI_RESPONSES),
                OfficialProviderEndpoint("mock", "http://127.0.0.1/mock", "mock"),
            )

        suspend fun fetchRemoteModels(
            transport: HttpTransport,
            baseUrl: String,
            apiKey: String,
            headers: Map<String, String>,
        ): List<String> {
            val normalized = baseUrl.trimEnd('/')
            val urls = candidateModelUrls(normalized)
            val isGoogle = normalized.contains("generativelanguage.googleapis.com", ignoreCase = true)
            val isAnthropic = normalized.contains("api.anthropic.com", ignoreCase = true) ||
                normalized.endsWith("/anthropic", ignoreCase = true)
            val reqHeaders = buildModelFetchHeaders(apiKey, headers, isAnthropic, isGoogle)
            var lastStatus = 0
            var lastUrl = urls.first()
            for (url in urls) {
                lastUrl = url
                val resp = transport.execute(HttpRequest(method = "GET", url = url, headers = reqHeaders))
                lastStatus = resp.statusCode
                if (resp.statusCode in 200..299) return parseModelIds(resp.body.decodeToString(), stripModelsPrefix = isGoogle)
                if (resp.statusCode == 401 && !isAnthropic && !isGoogle && apiKey.isNotBlank() &&
                    reqHeaders.keys.none { it.equals("x-api-key", ignoreCase = true) }
                ) {
                    val alt = buildModelFetchHeaders(apiKey, headers, isAnthropic = true, isGoogle = false)
                    val retry = transport.execute(HttpRequest(method = "GET", url = url, headers = alt))
                    if (retry.statusCode in 200..299) return parseModelIds(retry.body.decodeToString(), stripModelsPrefix = false)
                }
                if (resp.statusCode !in setOf(404, 405)) break
            }
            throw IllegalStateException("GET $lastUrl failed with HTTP $lastStatus.")
        }

        private fun candidateModelUrls(normalizedBaseUrl: String): List<String> {
            val primary = "$normalizedBaseUrl/models"
            val hasVersion = Regex(".*/v\\d+(?:beta\\d*|alpha\\d*)?$", RegexOption.IGNORE_CASE).matches(normalizedBaseUrl)
            return if (hasVersion) listOf(primary) else listOf(primary, "$normalizedBaseUrl/v1/models")
        }

        private fun buildModelFetchHeaders(
            apiKey: String,
            headers: Map<String, String>,
            isAnthropic: Boolean,
            isGoogle: Boolean,
        ): Map<String, String> {
            val reqHeaders = LinkedHashMap<String, String>(headers)
            val hasAuth = reqHeaders.keys.any {
                it.equals("Authorization", ignoreCase = true) ||
                    it.equals("x-api-key", ignoreCase = true) ||
                    it.equals("x-goog-api-key", ignoreCase = true)
            }
            if (apiKey.isNotBlank() && !hasAuth) {
                when {
                    isGoogle -> reqHeaders["x-goog-api-key"] = apiKey
                    isAnthropic -> {
                        reqHeaders["x-api-key"] = apiKey
                        if (reqHeaders.keys.none { it.equals("anthropic-version", ignoreCase = true) }) {
                            reqHeaders["anthropic-version"] = "2023-06-01"
                        }
                    }
                    else -> reqHeaders["Authorization"] = "Bearer $apiKey"
                }
            }
            return reqHeaders
        }

        private fun parseModelIds(body: String, stripModelsPrefix: Boolean): List<String> {
            val parsed = Json.parseToJsonElement(body) as? JsonObject ?: return emptyList()
            val data = (parsed["data"] as? JsonArray) ?: (parsed["models"] as? JsonArray) ?: return emptyList()
            return data.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val raw = (o["id"] as? JsonPrimitive)?.contentOrNull ?: (o["name"] as? JsonPrimitive)?.contentOrNull
                raw?.let { if (stripModelsPrefix) it.removePrefix("models/") else it }
            }.distinct()
        }
    }
}

private class ScriptedDesktopModelClient(
    private val script: List<DesktopMockRound>,
) : ModelClient {
    private val index = AtomicInteger(0)
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(8)

    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        val i = index.getAndIncrement()
        val round = script.getOrNull(i) ?: DesktopMockRound(text = "Mock response.")
        round.thinking?.takeIf { it.isNotEmpty() }?.let { emit(ModelEvent.ThinkingDelta(it)) }
        if (round.textDeltas.isNotEmpty()) {
            round.textDeltas.forEach { emit(ModelEvent.TextDelta(it)) }
        } else if (round.text.isNotEmpty()) {
            emit(ModelEvent.TextDelta(round.text))
        }
        round.toolCalls.forEach { tc ->
            emit(ModelEvent.ToolCall(id = tc.id, name = tc.name, argumentsJson = tc.argumentsJson))
        }
        emit(
            ModelEvent.UsageDelta(
                inputTokens = round.inputTokens,
                outputTokens = round.outputTokens,
                cacheReadTokens = round.cacheReadTokens,
            ),
        )
        emit(ModelEvent.Completed)
    }
}

private class UnconfiguredDesktopModelClient(private val reason: String) : ModelClient {
    override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(4)
    override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
        throw ModelClientException(RuntimeErrorCode.MODEL_LOOP_FAILED, recoverable = false, message = reason)
    }
}
