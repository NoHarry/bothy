package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** One normalized checklist item tracked per mobile session by [MobileTodoToolProvider]. */
data class MobileTodoItem(
    val id: String,
    val content: String,
    val status: String,
)

/**
 * Pure-KMP session-scoped task checklist tool (`update_todo`) matching Desktop's `update_todo`
 * contract so `bothy-client`'s `BothyReducer` renders mobile checklists identically across Android & iOS.
 */
class MobileTodoToolProvider : ToolProvider {
    override val providerId: String = PROVIDER_ID
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(32)

    private val mutex = Mutex()
    private val todosBySession = LinkedHashMap<String, List<MobileTodoItem>>()

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = listOf(DESCRIPTOR)

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != TOOL_UPDATE_TODO) {
            return fail("UNKNOWN_TOOL", "Unknown todo tool '$toolName'.")
        }
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return fail("INVALID_ARGUMENTS", "Arguments must be a JSON object.")
        val rawList = (obj["todos"] as? JsonArray) ?: (obj["items"] as? JsonArray)
            ?: return fail("MISSING_TODOS", "'todos' array is required.")
        val parsed = parseTodoArray(rawList)
        mutex.withLock { todosBySession[context.sessionId] = parsed }
        return ToolCallResult(
            success = true,
            resultJson = encodeTodoResponse(parsed),
            outcomeKind = ToolOutcomeKind.COMPLETED,
        )
    }

    suspend fun snapshot(sessionId: String): List<MobileTodoItem> =
        mutex.withLock { todosBySession[sessionId].orEmpty() }

    suspend fun deleteSession(sessionId: String) {
        mutex.withLock { todosBySession.remove(sessionId) }
    }

    suspend fun clearAll() {
        mutex.withLock { todosBySession.clear() }
    }

    fun asContextContributor(): ContextContributor = ContextContributor { request ->
        val items = snapshot(request.sessionId.value)
        if (items.isEmpty() || items.all { it.status == STATUS_COMPLETED }) return@ContextContributor null
        val text = formatChecklistContext(items).take(request.maxChars)
        if (text.isBlank()) null else ContextContribution(namespace = CONTEXT_NAMESPACE, systemBlocks = listOf(text))
    }

    fun asTurnLifecycleHook(): HostTurnLifecycleHook = object : HostTurnLifecycleHook {
        override suspend fun beforeSessionDelete(sessionId: SessionId) {
            deleteSession(sessionId.value)
        }
    }

    private fun formatChecklistContext(items: List<MobileTodoItem>): String = buildString {
        appendLine("## Active Task Checklist")
        for (item in items) {
            val mark = when (item.status) {
                STATUS_COMPLETED -> "x"
                STATUS_IN_PROGRESS -> ">"
                else -> " "
            }
            append("- [").append(mark).append("] ").append(item.id).append(": ").appendLine(item.content)
        }
    }

    private fun parseTodoArray(arr: JsonArray): List<MobileTodoItem> {
        var seenInProgress = false
        return arr.mapIndexedNotNull { idx, elem ->
            val item = elem as? JsonObject ?: return@mapIndexedNotNull null
            val content = (item["content"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapIndexedNotNull null
            val rawStatus = (item["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val status = normalizeStatus(rawStatus, seenInProgress).also {
                if (it == STATUS_IN_PROGRESS) seenInProgress = true
            }
            val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: "t${idx + 1}"
            MobileTodoItem(id = id, content = content, status = status)
        }
    }

    private fun normalizeStatus(rawStatus: String, seenInProgress: Boolean): String = when (rawStatus) {
        "completed", "done" -> STATUS_COMPLETED
        "in_progress", "in-progress", "active", "running" -> if (!seenInProgress) STATUS_IN_PROGRESS else STATUS_PENDING
        else -> STATUS_PENDING
    }

    private fun encodeTodoArray(items: List<MobileTodoItem>): JsonArray = buildJsonArray {
        items.forEach { t ->
            add(
                buildJsonObject {
                    put("id", t.id)
                    put("content", t.content)
                    put("status", t.status)
                },
            )
        }
    }

    private fun encodeTodoResponse(items: List<MobileTodoItem>): String = buildJsonObject {
        put("ok", true)
        put("total", items.size)
        put("completed", items.count { it.status == STATUS_COMPLETED })
        put("in_progress", items.count { it.status == STATUS_IN_PROGRESS })
        put("pending", items.count { it.status == STATUS_PENDING })
        put("todos", encodeTodoArray(items))
    }.toString()

    private fun fail(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
        }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    companion object {
        const val PROVIDER_ID: String = "mobile_todo"
        const val TOOL_UPDATE_TODO: String = "update_todo"
        const val CONTEXT_NAMESPACE: String = "mobile-todo"
        const val STATUS_PENDING: String = "pending"
        const val STATUS_IN_PROGRESS: String = "in_progress"
        const val STATUS_COMPLETED: String = "completed"

        private val DESCRIPTOR = ToolDescriptor(
            name = TOOL_UPDATE_TODO,
            description = "Update the live task checklist pinned above the chat. Always pass the full ordered todos array (keep at most one item in_progress; mark finished items completed). Use proactively for multi-step tasks (3+ steps).",
            inputSchemaJson = """{"type":"object","properties":{"todos":{"type":"array","items":{"type":"object","properties":{"id":{"type":"string"},"content":{"type":"string"},"status":{"type":"string","enum":["pending","in_progress","completed"]}},"required":["content","status"]}}},"required":["todos"]}""",
            effectKind = "READ_ONLY",
        )
    }
}
