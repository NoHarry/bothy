@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.kit.web.NetworkToolBackend
import cc.noharry.agent.kit.web.NetworkToolConfirmationPolicy
import cc.noharry.agent.kit.web.NetworkToolPolicyDecision
import cc.noharry.agent.kit.web.WebSearchProvider
import cc.noharry.agent.kit.web.WebSearchResult
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpTransport
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * First-party Desktop web tool provider wrapping `:agent-kit`'s SSRF-guarded [NetworkToolBackend]
 * (`web_fetch` always, plus `web_search` when a [WebSearchProvider] is configured).
 */
internal class DesktopWebToolProvider(
    private val backend: NetworkToolBackend,
    internal val webSearchEnabled: Boolean,
) : ToolProvider {
    override val providerId: String = PROVIDER_ID
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(8)

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> =
        if (webSearchEnabled) listOf(WEB_FETCH_DESCRIPTOR, WEB_SEARCH_DESCRIPTOR) else listOf(WEB_FETCH_DESCRIPTOR)

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != NetworkToolBackend.WEB_FETCH_TOOL_NAME && toolName != NetworkToolBackend.WEB_SEARCH_TOOL_NAME) {
            return fail("UNKNOWN_TOOL", "Unknown web tool '$toolName'.")
        }
        if (toolName == NetworkToolBackend.WEB_SEARCH_TOOL_NAME && !webSearchEnabled) {
            return fail("WEB_SEARCH_UNCONFIGURED", "web_search is not configured. Set TAVILY_API_KEY or BRAVE_API_KEY.")
        }
        when (val decision = backend.authorize(context.sessionId, toolName, argumentsJson)) {
            is NetworkToolPolicyDecision.Denied ->
                return ToolCallResult(success = false, resultJson = decision.errorJson, outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED)
            is NetworkToolPolicyDecision.RequiresConfirmation,
            NetworkToolPolicyDecision.Allowed -> Unit
        }
        val raw = backend.execute(toolName, argumentsJson)
        val ok = isOkPayload(raw)
        return ToolCallResult(
            success = ok,
            resultJson = raw,
            outcomeKind = if (ok) ToolOutcomeKind.COMPLETED else ToolOutcomeKind.DOMAIN_REJECTED,
        )
    }

    private fun isOkPayload(rawJson: String): Boolean {
        val obj = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return false
        return (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
    }

    private fun fail(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    companion object {
        const val PROVIDER_ID: String = "desktop_web"

        fun create(
            envLookup: (String) -> String? = { System.getenv(it) },
            httpTransport: HttpTransport? = null,
            explicitSearchProvider: WebSearchProvider? = null,
            explicitBackend: NetworkToolBackend? = null,
        ): DesktopWebToolProvider {
            val searchProvider = explicitSearchProvider ?: resolveEnvSearchProvider(envLookup, httpTransport)
            val backend = explicitBackend ?: NetworkToolBackend(
                confirmationPolicy = NetworkToolConfirmationPolicy.ALLOW_ALL_HOSTS,
                searchProvider = searchProvider,
            )
            return DesktopWebToolProvider(backend = backend, webSearchEnabled = searchProvider != null)
        }

        internal fun resolveEnvSearchProvider(
            envLookup: (String) -> String?,
            httpTransport: HttpTransport?,
        ): WebSearchProvider? {
            if (httpTransport == null) return null
            val tavily = envLookup("TAVILY_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }
            if (tavily != null) return TavilyWebSearchProvider(tavily, httpTransport)
            val brave = envLookup("BRAVE_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }
            if (brave != null) return BraveWebSearchProvider(brave, httpTransport)
            return null
        }

        private val WEB_FETCH_DESCRIPTOR = ToolDescriptor(
            name = NetworkToolBackend.WEB_FETCH_TOOL_NAME,
            description = "Fetch a public HTTP/HTTPS URL with SSRF protection and extract readable text from HTML or plain responses.",
            inputSchemaJson = """{"type":"object","properties":{"url":{"type":"string","description":"Absolute http or https URL to fetch."},"max_bytes":{"type":"integer","minimum":1,"maximum":131072,"description":"Maximum UTF-8 bytes returned (default 32768)."}},"required":["url"],"additionalProperties":false}""",
            effectKind = "READ_ONLY",
        )

        private val WEB_SEARCH_DESCRIPTOR = ToolDescriptor(
            name = NetworkToolBackend.WEB_SEARCH_TOOL_NAME,
            description = "Search the public web for up-to-date documentation, issues, or references and return structured results.",
            inputSchemaJson = """{"type":"object","properties":{"query":{"type":"string","minLength":1,"maxLength":512},"count":{"type":"integer","minimum":1,"maximum":10}},"required":["query"],"additionalProperties":false}""",
            effectKind = "READ_ONLY",
        )
    }
}

private class TavilyWebSearchProvider(
    private val apiKey: String,
    private val transport: HttpTransport,
) : WebSearchProvider {
    override val label: String = "api.tavily.com"

    override suspend fun search(query: String, count: Int): List<WebSearchResult> {
        val body = buildJsonObject {
            put("api_key", apiKey)
            put("query", query)
            put("max_results", count.coerceIn(1, 10))
            put("search_depth", "basic")
        }.toString().toByteArray(StandardCharsets.UTF_8)
        val resp = transport.execute(
            HttpRequest(
                method = "POST",
                url = "https://api.tavily.com/search",
                headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                body = body,
            ),
        )
        check(resp.statusCode in 200..299) { "Tavily search HTTP ${resp.statusCode}" }
        val root = Json.parseToJsonElement(resp.body.decodeToString()).jsonObject
        val arr = root["results"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val url = (o["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (url.isEmpty()) return@mapNotNull null
            WebSearchResult(
                title = (o["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { url },
                url = url,
                summary = (o["content"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                date = (o["published_date"] as? JsonPrimitive)?.contentOrNull?.trim(),
            )
        }
    }
}

private class BraveWebSearchProvider(
    private val apiKey: String,
    private val transport: HttpTransport,
) : WebSearchProvider {
    override val label: String = "api.search.brave.com"

    override suspend fun search(query: String, count: Int): List<WebSearchResult> {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8)
        val url = "https://api.search.brave.com/res/v1/web/search?q=$encoded&count=${count.coerceIn(1, 10)}"
        val resp = transport.execute(
            HttpRequest(
                method = "GET",
                url = url,
                headers = mapOf("Accept" to "application/json", "X-Subscription-Token" to apiKey),
            ),
        )
        check(resp.statusCode in 200..299) { "Brave search HTTP ${resp.statusCode}" }
        val root = Json.parseToJsonElement(resp.body.decodeToString()).jsonObject
        val arr = (root["web"] as? JsonObject)?.get("results") as? JsonArray ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val hitUrl = (o["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (hitUrl.isEmpty()) return@mapNotNull null
            WebSearchResult(
                title = (o["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty().ifBlank { hitUrl },
                url = hitUrl,
                summary = (o["description"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty(),
                date = (o["age"] as? JsonPrimitive)?.contentOrNull?.trim(),
            )
        }
    }
}
