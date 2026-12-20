package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Execution status of one live checklist item tracked in [BothyState.todos]. */
enum class TodoStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    ;

    companion object {
        fun fromWire(raw: String?): TodoStatus = when (raw?.trim()?.lowercase()) {
            "completed", "done", "cancelled", "canceled" -> COMPLETED
            "in_progress", "in-progress", "running", "active", "blocked" -> IN_PROGRESS
            else -> PENDING
        }
    }
}

/** One pinned checklist item parsed from `update_todo` tool calls or Swarm board tasks. */
data class TodoItem(
    val id: String,
    val content: String,
    val status: TodoStatus = TodoStatus.PENDING,
)

internal fun isUpdateTodoTool(toolName: String): Boolean =
    toolName.substringAfterLast("__").equals("update_todo", ignoreCase = true)

/**
 * Parses a `"todos"` JSON array payload into ordered [TodoItem] entries.
 * Returns `null` when [rawJson] is blank, invalid JSON, or does not contain a `"todos"` array.
 */
fun parseTodosFromJson(rawJson: String?): List<TodoItem>? {
    val trimmed = rawJson?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val obj = runCatching { ProtocolJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
        ?: return null
    val array = obj["todos"] as? JsonArray ?: return null
    return array.mapIndexedNotNull { idx, elem -> parseSingleTodoElement(idx, elem as? JsonObject) }
}

private fun parseSingleTodoElement(index: Int, item: JsonObject?): TodoItem? {
    if (item == null) return null
    val content = (item["content"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: return null
    val rawStatus = (item["status"] as? JsonPrimitive)?.contentOrNull
    val id = (item["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        ?: "t${index + 1}"
    return TodoItem(id = id, content = content, status = TodoStatus.fromWire(rawStatus))
}

internal fun parseTodosFromToolCall(item: ToolCallItem): List<TodoItem>? {
    if (!isUpdateTodoTool(item.toolName) || item.status != ToolCallStatus.DONE) return null
    return parseTodosFromJson(item.resultJson) ?: parseTodosFromJson(item.argumentsJson)
}

internal fun boardTasksToTodos(
    tasks: List<BoardTaskDto>,
    memberNamesById: Map<String, String> = emptyMap(),
): List<TodoItem> = tasks.map { task ->
    val rawOwner = task.ownerMemberId?.trim()?.takeIf { it.isNotEmpty() }
    val resolvedOwner = rawOwner?.let { id -> memberNamesById[id]?.takeIf { it.isNotBlank() } ?: id.removePrefix("m:") }
    val owner = resolvedOwner?.let { " (@$it)" }.orEmpty()
    TodoItem(
        id = task.taskId,
        content = "${task.title}$owner",
        status = TodoStatus.fromWire(task.status),
    )
}

/**
 * Derives the live pinned checklist from the latest completed `update_todo` tool call in [items],
 * falling back to active Swarm board tasks for [focusedSessionId] when no explicit todos exist.
 */
internal fun resolveLiveTodos(
    items: List<ConversationItem>,
    swarmStatus: SwarmStatusResult?,
    focusedSessionId: String,
): List<TodoItem> {
    for (index in items.indices.reversed()) {
        val tool = items[index] as? ToolCallItem ?: continue
        val parsed = parseTodosFromToolCall(tool) ?: continue
        if (parsed.isNotEmpty()) return parsed
        break
    }
    val status = swarmStatus ?: return emptyList()
    if (focusedSessionId.isNotEmpty() && status.sessionId != focusedSessionId) return emptyList()
    if (status.tasks.isEmpty()) return emptyList()
    val memberNames = status.members.associate { it.memberId to it.name }
    return boardTasksToTodos(status.tasks, memberNames)
}
