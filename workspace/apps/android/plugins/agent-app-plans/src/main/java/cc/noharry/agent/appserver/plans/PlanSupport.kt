package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanAction
import cc.noharry.agent.appserver.protocol.PlanFiring
import cc.noharry.agent.appserver.protocol.PlanNoticeEntry
import cc.noharry.agent.appserver.protocol.SubscriptionState
import cc.noharry.agent.spi.ToolDescriptor
import java.io.File
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
data class PlansReadResult(
    val plans: List<Plan> = emptyList(),
    val history: List<PlanFiring> = emptyList(),
    val feeds: Map<String, SubscriptionState> = emptyMap(),
)

/** One MCP resource exposed to plans for signal discovery and watching. */
data class PlanMcpResource(
    val server: String,
    val uri: String,
    val name: String,
    val description: String = "",
)

/** Host-supplied MCP bridge allowing plans to inspect resources, poll conditions, and run approved actions. */
interface PlanMcpBridge {
    suspend fun resources(): List<PlanMcpResource> = emptyList()
    suspend fun readings(server: String, uri: String): List<JsonObject>? = null
    suspend fun toolReading(server: String, tool: String, arguments: JsonObject): JsonObject? = null
    suspend fun tools(server: String): List<ToolDescriptor> = emptyList()
    fun serverId(raw: String): String = raw
    fun isLoopback(server: String): Boolean = false
    suspend fun callAction(action: PlanAction): Finding? = null

    companion object {
        val EMPTY: PlanMcpBridge = object : PlanMcpBridge {}
    }
}

/** Host-supplied delivery and UI notification sink when a plan comes due. */
interface PlanDeliverySink {
    suspend fun deliver(display: String, reply: String, modelText: String?, firingKey: String) {}
    fun onNotice(entry: PlanNoticeEntry) {}
    fun onActionsRan(planId: String, outcome: Finding) {}
    fun onFailure(what: String, error: Throwable) {}

    companion object {
        val NOOP: PlanDeliverySink = object : PlanDeliverySink {}
    }
}

internal var planModelLanguageOverride: String? = null

internal fun modelText(zh: String, en: String): String {
    val lang = planModelLanguageOverride ?: Locale.getDefault().language
    return if (lang.startsWith("zh", ignoreCase = true)) zh else en
}

internal fun singleLine(raw: String): String = raw.replace(Regex("\\s+"), " ").trim()

internal fun sensitiveIn(text: String): Boolean = SENSITIVE_TOKEN.containsMatchIn(text)

private val SENSITIVE_TOKEN = Regex("(?:sk-|Bearer\\s+|AIza|ghp_|xox[baprs]-)\\S{8,}", RegexOption.IGNORE_CASE)

internal fun isTransaction(toolName: String): Boolean {
    val lower = toolName.lowercase(Locale.ROOT)
    return TRANSACTION_KEYWORDS.any { it in lower }
}

private val TRANSACTION_KEYWORDS = listOf("pay", "order", "purchase", "checkout", "book", "transfer", "buy", "charge", "delete", "remove")

internal fun validateSimpleSchema(schemaJson: String, argumentsJson: String): String? {
    val schema = runCatching { Json.parseToJsonElement(schemaJson) as? JsonObject }.getOrNull() ?: return null
    val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
        ?: return "Arguments must be a JSON object."
    val required = (schema["required"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    for (req in required) {
        if (req !in args || args[req] == null) return "Missing required field '$req'."
    }
    val props = schema["properties"] as? JsonObject ?: return null
    for ((key, value) in args) {
        val expected = ((props[key] as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull ?: continue
        val ok = when (expected) {
            "string" -> value is JsonPrimitive && value.isString
            "boolean" -> value is JsonPrimitive && !value.isString && (value.content == "true" || value.content == "false")
            "integer" -> value is JsonPrimitive && !value.isString && value.content.toLongOrNull() != null
            "number" -> value is JsonPrimitive && !value.isString && value.content.toDoubleOrNull() != null
            "object" -> value is JsonObject
            "array" -> value is JsonArray
            else -> true
        }
        if (!ok) return "Field '$key' must be $expected."
    }
    return null
}

internal fun savePlanFileAtomically(file: File, content: String) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, ".${file.name}.tmp")
    tmp.writeText(content, Charsets.UTF_8)
    if (!tmp.renameTo(file)) {
        file.writeText(content, Charsets.UTF_8)
        tmp.delete()
    }
}
