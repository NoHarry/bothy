@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class DesktopTodoItem(val id: String, val content: String, val status: String)

/**
 * First-party session-scoped checklist tool (`update_todo`) powering pinned Todo cards in TUI &
 * Desktop UI with strict at-most-one `in_progress` invariant and durable `storageDir/todos/` persistence.
 */
internal class DesktopTodoToolProvider(
    private val storageDir: Path? = null,
) : ToolProvider {
    override val providerId: String = PROVIDER_ID
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(32)

    private val todosBySession = ConcurrentHashMap<String, List<DesktopTodoItem>>()
    private val todosDir: Path? = storageDir?.resolve("todos")?.normalize()

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = listOf(DESCRIPTOR)

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != TOOL_UPDATE_TODO) {
            return fail("UNKNOWN_TOOL", "Unknown todo tool '$toolName'.")
        }
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return fail("INVALID_ARGUMENTS", "Arguments must be a JSON object.")
        val rawList = obj["todos"] as? JsonArray
            ?: return fail("MISSING_TODOS", "'todos' array is required.")
        val parsed = parseTodoArray(rawList)
        todosBySession[context.sessionId] = parsed
        persistSession(context.sessionId, parsed)
        return ToolCallResult(success = true, resultJson = encodeTodoResponse(parsed))
    }

    internal fun snapshot(sessionId: String): List<DesktopTodoItem> {
        todosBySession[sessionId]?.let { return it }
        val loaded = loadPersistedSession(sessionId) ?: return emptyList()
        todosBySession[sessionId] = loaded
        return loaded
    }

    internal fun asContextContributor(): ContextContributor = ContextContributor { request ->
        val items = snapshot(request.sessionId.value)
        if (items.isEmpty() || items.all { it.status == "completed" }) return@ContextContributor null
        val text = buildString {
            appendLine("## Active Task Checklist")
            for (item in items) {
                val mark = when (item.status) {
                    "completed" -> "x"
                    "in_progress" -> ">"
                    else -> " "
                }
                append("- [").append(mark).append("] ").append(item.id).append(": ").appendLine(item.content)
            }
        }.take(request.maxChars)
        if (text.isBlank()) null else ContextContribution(namespace = "desktop-todo", systemBlocks = listOf(text))
    }

    internal fun deleteSession(sessionId: String) {
        todosBySession.remove(sessionId)
        val file = todoFileFor(sessionId) ?: return
        runCatching { Files.deleteIfExists(file) }
    }

    internal fun clearAll() {
        todosBySession.clear()
        val dir = todosDir ?: return
        if (!Files.isDirectory(dir)) return
        runCatching {
            Files.list(dir).use { stream -> stream.forEach { runCatching { Files.deleteIfExists(it) } } }
        }
    }

    private fun parseTodoArray(arr: JsonArray): List<DesktopTodoItem> {
        var seenInProgress = false
        return arr.mapIndexedNotNull { idx, elem ->
            val item = elem as? JsonObject ?: return@mapIndexedNotNull null
            val content = (item["content"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: return@mapIndexedNotNull null
            val rawStatus = (item["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
            val status = when (rawStatus) {
                "completed", "done" -> "completed"
                "in_progress", "active", "running" -> if (!seenInProgress) {
                    seenInProgress = true
                    "in_progress"
                } else {
                    "pending"
                }
                else -> "pending"
            }
            val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: "t${idx + 1}"
            DesktopTodoItem(id = id, content = content, status = status)
        }
    }

    private fun persistSession(sessionId: String, items: List<DesktopTodoItem>) {
        val target = todoFileFor(sessionId) ?: return
        runCatching {
            Files.createDirectories(target.parent)
            val tmp = target.resolveSibling(".tmp-${target.fileName}-${ProcessHandle.current().pid()}")
            val payload = encodeTodoArray(items).toString()
            Files.writeString(tmp, payload, StandardCharsets.UTF_8)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun loadPersistedSession(sessionId: String): List<DesktopTodoItem>? {
        val file = todoFileFor(sessionId) ?: return null
        if (!Files.isRegularFile(file)) return null
        val raw = runCatching { Files.readString(file, StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val arr = runCatching { Json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return null
        return parseTodoArray(arr)
    }

    private fun todoFileFor(sessionId: String): Path? {
        val dir = todosDir ?: return null
        return dir.resolve("${DesktopWorktreeManager.sanitizeId(sessionId)}.json")
    }

    private fun encodeTodoArray(items: List<DesktopTodoItem>): JsonArray = buildJsonArray {
        items.forEach { t ->
            add(buildJsonObject {
                put("id", t.id)
                put("content", t.content)
                put("status", t.status)
            })
        }
    }

    private fun encodeTodoResponse(items: List<DesktopTodoItem>): String = buildJsonObject {
        put("ok", true)
        put("total", items.size)
        put("completed", items.count { it.status == "completed" })
        put("in_progress", items.count { it.status == "in_progress" })
        put("pending", items.count { it.status == "pending" })
        put("todos", encodeTodoArray(items))
    }.toString()

    private fun fail(code: String, message: String): ToolCallResult =
        ToolCallResult(false, buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString())

    companion object {
        const val PROVIDER_ID: String = "desktop_todo"
        const val TOOL_UPDATE_TODO: String = "update_todo"

        private val DESCRIPTOR = ToolDescriptor(
            name = TOOL_UPDATE_TODO,
            description = "Update the live task checklist pinned at the top of the TUI. Always pass the full ordered todos array (keep at most one item in_progress; mark finished items completed). Use proactively for multi-step tasks (3+ steps).",
            inputSchemaJson = """{"type":"object","properties":{"todos":{"type":"array","items":{"type":"object","properties":{"id":{"type":"string"},"content":{"type":"string"},"status":{"type":"string","enum":["pending","in_progress","completed"]}},"required":["content","status"]}}},"required":["todos"]}""",
            effectKind = "READ_ONLY",
        )
    }
}
