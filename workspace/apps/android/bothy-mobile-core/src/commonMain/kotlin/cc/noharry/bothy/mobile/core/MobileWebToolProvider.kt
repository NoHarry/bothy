package cc.noharry.bothy.mobile.core

import cc.noharry.agent.kit.web.extractHtmlText
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.spi.reliability.RuntimeErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/**
 * Pure-KMP read-only `web_fetch` provider with SSRF host/IP protection, redirect policy checks
 * (no HTTPS->HTTP downgrade, no cross-host redirect), and `:agent-kit` HTML text extraction.
 */
class MobileWebToolProvider(
    private val transport: MobileWebFetchTransport = createDefaultMobileWebFetchTransport(),
    private val fetchDeadlineMillis: Long = DEFAULT_DEADLINE_MILLIS,
) : ToolProvider {
    override val providerId: String = PROVIDER_ID
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(8)

    init {
        require(fetchDeadlineMillis > 0L) { "fetchDeadlineMillis must be positive." }
    }

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = listOf(DESCRIPTOR)

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != TOOL_WEB_FETCH) {
            return rejected(errorJson("UNKNOWN_TOOL", "Unknown web tool '$toolName'."))
        }
        val target = parseTarget(argumentsJson)
        if (target.errorJson != null) return rejected(target.errorJson)
        val url = requireNotNull(target.url)
        val payload = fetchWithDeadline(url, target.maxBytes)
        val ok = isSuccessPayload(payload)
        return ToolCallResult(
            success = ok,
            resultJson = payload,
            outcomeKind = if (ok) ToolOutcomeKind.COMPLETED else ToolOutcomeKind.DOMAIN_REJECTED,
        )
    }

    private suspend fun fetchWithDeadline(url: ParsedMobileUrl, maxBytes: Int): String = try {
        withTimeoutOrNull(fetchDeadlineMillis) { fetchFollowingRedirects(url, maxBytes) }
            ?: errorJson(RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode, "Web fetch deadline exceeded.", retryable = true)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        if (error.hasDeniedAddressCause()) {
            privateAddressDeniedJson()
        } else {
            errorJson(
                RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode,
                error.message ?: "Network fetch failed.",
                retryable = true,
            )
        }
    }

    private suspend fun fetchFollowingRedirects(initialUrl: ParsedMobileUrl, maxBytes: Int): String {
        var current = initialUrl
        var redirects = 0
        while (true) {
            if (isDeniedMobileHost(current.host)) return privateAddressDeniedJson()
            val response = transport.fetch(
                MobileWebFetchRequest(
                    url = current.toNormalizedString(),
                    host = current.host,
                    headers = REQUEST_HEADERS,
                    maxTransferBytes = MAX_TRANSFER_BYTES,
                ),
            )
            val location = response.redirectLocation()
            if (response.statusCode !in REDIRECT_STATUS_CODES || location == null) {
                return buildSuccessJson(response, maxBytes)
            }
            if (redirects >= MAX_REDIRECTS) return policyErrorJson("Redirect limit exceeded.")
            val next = current.resolveRedirect(location)
                ?: return errorJson(
                    RuntimeErrorCode.NETWORK_URL_INVALID.wireCode,
                    "Redirect URL must be absolute or relative http/https.",
                )
            redirectPolicyError(current, next)?.let { return it }
            current = next
            redirects += 1
        }
    }

    private fun redirectPolicyError(current: ParsedMobileUrl, next: ParsedMobileUrl): String? = when {
        isDeniedMobileHost(next.host) -> privateAddressDeniedJson()
        current.isHttps && !next.isHttps -> policyErrorJson("HTTPS to HTTP redirects are denied.")
        current.host != next.host -> policyErrorJson(
            "Cross-host redirect to ${next.host} is denied; call web_fetch for that host explicitly.",
        )
        else -> null
    }

    private fun buildSuccessJson(response: MobileWebFetchResponse, maxBytes: Int): String {
        val contentType = response.contentType()
        val textExtracted = contentType.contains("text/html", ignoreCase = true)
        val (decoded, droppedTail) = decodeCompleteUtf8Prefix(response.body)
        val text = if (textExtracted) extractHtmlText(decoded) else decoded
        val bounded = boundUtf8Text(text, maxBytes)
        return buildJsonObject {
            put("ok", true)
            put("statusCode", response.statusCode)
            put("contentType", contentType)
            put("bytesRead", bounded.bytes)
            put("truncated", response.transferTruncated || droppedTail || bounded.truncated)
            put("textExtracted", textExtracted)
            put("body", bounded.text)
        }.toString()
    }

    private fun parseTarget(argumentsJson: String): FetchTarget {
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return FetchTarget(
                errorJson = errorJson(RuntimeErrorCode.NETWORK_URL_INVALID.wireCode, "web_fetch arguments must be a JSON object."),
            )
        val rawUrl = (obj["url"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val maxBytes = (obj["max_bytes"] as? JsonPrimitive)?.intOrNull ?: DEFAULT_MAX_BYTES
        if (maxBytes !in 1..MAX_OUTPUT_BYTES) {
            return FetchTarget(
                errorJson = errorJson(RuntimeErrorCode.READ_BUDGET_EXCEEDED.wireCode, "max_bytes out of range."),
            )
        }
        val parsed = parseMobileHttpUrl(rawUrl)
            ?: return FetchTarget(
                errorJson = errorJson(RuntimeErrorCode.NETWORK_URL_INVALID.wireCode, "URL must be absolute http or https."),
            )
        if (isDeniedMobileHost(parsed.host)) {
            return FetchTarget(errorJson = privateAddressDeniedJson())
        }
        return FetchTarget(url = parsed, maxBytes = maxBytes)
    }

    private fun isSuccessPayload(payload: String): Boolean {
        val obj = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return false
        return (obj["ok"] as? JsonPrimitive)?.contentOrNull == "true"
    }

    private fun rejected(json: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = json,
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    private fun privateAddressDeniedJson(): String = errorJson(
        RuntimeErrorCode.NETWORK_PRIVATE_ADDRESS_DENIED.wireCode,
        "Private, local, or non-routable network targets are denied.",
    )

    private fun policyErrorJson(message: String): String =
        errorJson(RuntimeErrorCode.NETWORK_FETCH_FAILED.wireCode, message, refusedByPolicy = true)

    private fun errorJson(
        code: String,
        message: String,
        retryable: Boolean = false,
        refusedByPolicy: Boolean = false,
    ): String = buildJsonObject {
        put("ok", false)
        put("code", code)
        put("message", message)
        put("retryable", retryable)
        if (refusedByPolicy) put("refusedByPolicy", true)
    }.toString()

    private data class FetchTarget(
        val url: ParsedMobileUrl? = null,
        val maxBytes: Int = DEFAULT_MAX_BYTES,
        val errorJson: String? = null,
    )

    private data class BoundedText(
        val text: String,
        val bytes: Int,
        val truncated: Boolean,
    )

    private fun decodeCompleteUtf8Prefix(bytes: ByteArray): Pair<String, Boolean> {
        var index = 0
        var complete = 0
        while (index < bytes.size) {
            val seq = utf8SequenceLength(bytes[index])
            if (seq <= 1) {
                index += 1
                complete = index
            } else if (index + seq > bytes.size) {
                break
            } else if ((1 until seq).any { off -> (bytes[index + off].toInt() and 0xC0) != 0x80 }) {
                index += 1
                complete = index
            } else {
                index += seq
                complete = index
            }
        }
        return bytes.copyOf(complete).decodeToString() to (complete < bytes.size)
    }

    private fun utf8SequenceLength(byte: Byte): Int = when (byte.toInt() and 0xFF) {
        in 0x00..0x7F -> 1
        in 0xC2..0xDF -> 2
        in 0xE0..0xEF -> 3
        in 0xF0..0xF4 -> 4
        else -> 0
    }

    private fun boundUtf8Text(source: String, maxBytes: Int): BoundedText {
        val out = StringBuilder()
        var totalBytes = 0
        var idx = 0
        while (idx < source.length) {
            val step = if (source[idx].isHighSurrogate() && idx + 1 < source.length && source[idx + 1].isLowSurrogate()) 2 else 1
            val chunk = source.substring(idx, idx + step)
            val chunkBytes = chunk.encodeToByteArray().size
            if (totalBytes + chunkBytes > maxBytes) return BoundedText(out.toString(), totalBytes, truncated = true)
            out.append(chunk)
            totalBytes += chunkBytes
            idx += step
        }
        return BoundedText(out.toString(), totalBytes, truncated = false)
    }

    private fun Throwable.hasDeniedAddressCause(): Boolean {
        var cur: Throwable? = this
        while (cur != null) {
            if (cur is MobileNetworkAddressDeniedException) return true
            cur = cur.cause
        }
        return false
    }

    private fun MobileWebFetchResponse.contentType(): String =
        headers.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value?.firstOrNull().orEmpty()

    private fun MobileWebFetchResponse.redirectLocation(): String? =
        headers.entries.firstOrNull { it.key.equals("location", ignoreCase = true) }
            ?.value?.firstOrNull()?.takeIf { it.isNotBlank() }

    companion object {
        const val PROVIDER_ID: String = "mobile_web"
        const val TOOL_WEB_FETCH: String = "web_fetch"
        private const val DEFAULT_MAX_BYTES: Int = 32 * 1024
        private const val MAX_OUTPUT_BYTES: Int = 128 * 1024
        private const val MAX_TRANSFER_BYTES: Int = 512 * 1024
        private const val MAX_REDIRECTS: Int = 5
        private const val DEFAULT_DEADLINE_MILLIS: Long = 30_000L
        private val REDIRECT_STATUS_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val REQUEST_HEADERS: Map<String, String> = mapOf(
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en,zh;q=0.9",
        )

        private val DESCRIPTOR = ToolDescriptor(
            name = TOOL_WEB_FETCH,
            description = "Fetch a public HTTP/HTTPS URL with SSRF protection and extract readable text from HTML or plain responses.",
            inputSchemaJson = """{"type":"object","properties":{"url":{"type":"string","description":"Absolute http or https URL to fetch."},"max_bytes":{"type":"integer","minimum":1,"maximum":131072,"description":"Maximum UTF-8 bytes returned (default 32768)."}},"required":["url"],"additionalProperties":false}""",
            effectKind = "READ_ONLY",
        )
    }
}
