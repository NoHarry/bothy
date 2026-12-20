package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.view.Control
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.ReplyWords
import cc.noharry.agent.appserver.protocol.view.SHOW_HTML_TOOL
import cc.noharry.agent.appserver.protocol.view.ShownPage
import cc.noharry.agent.appserver.protocol.view.panelReply
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

const val BOTHY_CLIENT_VERSION: String = "1.0.0"
const val USER_TURN_LABEL: String = "You"
const val USER_STEERING_LABEL: String = "User steering"
const val DELEGATION_TURN_LABEL: String = "Delegation"
const val SERVER_FEATURE_MODELS: String = "models"
const val SERVER_FEATURE_MOBILE: String = "mobile"

/** Device MCP tool server IDs published by `agent-device-capabilities`. */
object DeviceToolServerIds {
    const val CALENDAR: String = "device_calendar"
    const val NOTIFICATIONS: String = "device_notification"
    const val MEDIA: String = "device_media"
    val ALL: Set<String> = setOf(CALENDAR, NOTIFICATIONS, MEDIA)
}

private val DRAWN_PAGE_PATTERN = Regex("^drawn-pages/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+\\.html$")

/** Stable positive 63-bit integer ID derived from a Protocol v3 string `itemId`. */
fun stableItemId(rawId: String): Long {
    rawId.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
    var hash = 1469598103934665603L
    for (ch in rawId) {
        hash = (hash xor ch.code.toLong()) * 1099511628211L
    }
    val positive = hash and Long.MAX_VALUE
    return if (positive == 0L) 1L else positive
}

/** Wire enum (UPPERCASE): `ASSISTANT` | `THINKING` | `RUNTIME` | `STATUS` | `ERROR` | `NOTICE`. */
@Serializable
enum class TranscriptRole {
    ASSISTANT,
    THINKING,
    RUNTIME,
    STATUS,
    ERROR,
    NOTICE,
    ;

    companion object {
        fun fromWire(value: String?): TranscriptRole =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ASSISTANT
    }
}

/** Wire enum (UPPERCASE): `RUNNING` | `DONE` | `FAILED` | `UNKNOWN`. */
@Serializable
enum class ToolCallStatus {
    RUNNING,
    DONE,
    FAILED,
    UNKNOWN,
    ;

    companion object {
        fun fromWire(value: String?): ToolCallStatus = when (value?.uppercase()) {
            "RUNNING", "IN_PROGRESS", "PENDING" -> RUNNING
            "DONE", "COMPLETED" -> DONE
            "FAILED", "DECLINED", "CANCELLED", "CANCELED" -> FAILED
            else -> UNKNOWN
        }
    }
}

/** Confirmation item status (`PENDING` | `APPROVED` | `DENIED` | ...). */
@Serializable
enum class ConfirmationStatus {
    PENDING,
    APPROVED,
    DENIED,
    AUTO_APPROVED,
    AUTO_DENIED,
    CONSUMED,
    EXPIRED,
    FAILED,
    ;

    companion object {
        fun fromWire(value: String?): ConfirmationStatus = when (value?.uppercase()) {
            "APPROVED", "APPROVE_ONCE", "APPROVE_SESSION", "COMPLETED" -> APPROVED
            "DENIED", "DENY", "DECLINED" -> DENIED
            "AUTO_APPROVED" -> AUTO_APPROVED
            "AUTO_DENIED" -> AUTO_DENIED
            "CONSUMED" -> CONSUMED
            "EXPIRED" -> EXPIRED
            "FAILED", "CANCELLED", "CANCELED" -> FAILED
            else -> PENDING
        }
    }
}

/** One server-ordered row in a session transcript decoded from Protocol v3 [SessionItemDto]. */
sealed interface ConversationItem {
    val id: Long
    val rawItemId: String
    val turnId: String?
    val at: Long?

    val foldedByDefault: Boolean
        get() = when (this) {
            is MessageItem ->
                role == TranscriptRole.THINKING || role == TranscriptRole.STATUS || role == TranscriptRole.RUNTIME
            is ToolCallItem, is RuntimePhaseItem -> true
            is UserMessageItem, is ApprovalItem, is UnknownConversationItem -> false
        }

    companion object {
        /** Projects a raw Protocol v3 `SessionItemDto` JSON object into a [ConversationItem]. */
        fun fromJson(json: JsonObject): ConversationItem {
            val rawId = json.stringOrEmpty("itemId")
            val id = if (rawId.isNotEmpty()) stableItemId(rawId) else (json.longOrNull("id") ?: 0L)
            val kind = json.stringOrEmpty("kind").uppercase()
            val turnId = json.stringOrNull("turnId")
            val meta = json["metadata"] as? JsonObject ?: JsonObject(emptyMap())
            return when (kind) {
                "USER_MESSAGE", "USER_STEER" -> userMessageFromJson(id, rawId, kind, json, meta, turnId)
                "TURN_FAILED", "AGENT_MESSAGE", "REASONING", "NOTICE" ->
                    messageFromJson(id, rawId, kind, json, meta, turnId)
                "TOOL_CALL" -> toolCallFromJson(id, rawId, json, meta, turnId)
                "APPROVAL" -> approvalFromJson(id, rawId, json, meta, turnId)
                "QUESTION" -> RuntimePhaseItem(
                    id = id,
                    rawItemId = rawId,
                    title = "Question",
                    body = json.stringOrEmpty("text"),
                    turnId = turnId,
                )
                else -> UnknownConversationItem(id = id, rawItemId = rawId, type = kind, raw = json, turnId = turnId)
            }
        }
    }
}

data class UserMessageItem(
    override val id: Long,
    override val rawItemId: String = "",
    val label: String,
    val preview: String,
    val fullText: String,
    override val turnId: String? = null,
    override val at: Long? = null,
) : ConversationItem {
    val isSteering: Boolean get() = label == USER_STEERING_LABEL
    val isTurnStart: Boolean get() = !isSteering
}

data class MessageItem(
    override val id: Long,
    override val rawItemId: String = "",
    val role: TranscriptRole,
    val content: String,
    val isFinal: Boolean = false,
    override val turnId: String? = null,
    override val at: Long? = null,
) : ConversationItem {
    fun appendDelta(delta: String): MessageItem = copy(content = content + delta)
}

data class ToolCallItem(
    override val id: Long,
    override val rawItemId: String = "",
    val toolCallId: String = "",
    val toolName: String,
    val rawStatus: String = "",
    val argumentsJson: String? = null,
    val resultJson: String? = null,
    val status: ToolCallStatus,
    val startedAt: Long = 0L,
    val finishedAt: Long? = null,
    override val turnId: String? = null,
    override val at: Long? = null,
) : ConversationItem {
    val isShowHtml: Boolean
        get() = toolName == SHOW_HTML_TOOL || toolName.endsWith("__$SHOW_HTML_TOOL")

    /** Extracts a safe `drawn-pages/...` reference from a completed `show_html` call. */
    fun shownPage(): ShownPage? {
        if (status != ToolCallStatus.DONE || !isShowHtml) return null
        val raw = resultJson?.takeIf { it.isNotEmpty() } ?: return null
        val payload = tryParseJsonObject(raw) ?: tryParseResultLine(raw) ?: return null
        val reference = payload.stringOrNull("page") ?: return null
        if (!DRAWN_PAGE_PATTERN.matches(reference)) return null
        return ShownPage(reference = reference, title = payload.stringOrEmpty("title"))
    }
}

data class ApprovalItem(
    override val id: Long,
    override val rawItemId: String = "",
    val pendingId: String,
    val domain: String = "",
    val mode: ConfirmationMode = ConfirmationMode.ASK_EVERY_TIME,
    val status: ConfirmationStatus = ConfirmationStatus.PENDING,
    val createdAt: Long = 0L,
    val resolvedAt: Long? = null,
    val alwaysAsk: Boolean = false,
    override val turnId: String? = null,
    override val at: Long? = null,
) : ConversationItem

data class RuntimePhaseItem(
    override val id: Long,
    override val rawItemId: String = "",
    val title: String,
    val body: String,
    val markdown: Boolean = false,
    override val turnId: String? = null,
    override val at: Long? = null,
) : ConversationItem

data class UnknownConversationItem(
    override val id: Long,
    override val rawItemId: String = "",
    val type: String,
    val raw: JsonObject,
    override val turnId: String? = null,
    override val at: Long? = null,
) : ConversationItem

data class ThreadSnapshot(
    val threadId: String = "",
    val items: List<ConversationItem> = emptyList(),
    val hasOlder: Boolean = false,
)

/** Projects a canonical Protocol v3 [SessionItemDto] into a client [ConversationItem]. */
fun SessionItemDto.toConversationItem(nowMillis: Long? = null): ConversationItem {
    val id = stableItemId(itemId)
    val tid = turnId.takeIf { it.isNotBlank() }
    val upperKind = kind.uppercase()
    return when (upperKind) {
        "USER_MESSAGE", "USER_STEER" -> projectUserDto(id, tid, upperKind, nowMillis)
        "TURN_FAILED", "AGENT_MESSAGE", "REASONING", "NOTICE" -> projectMessageDto(id, tid, upperKind, nowMillis)
        "TOOL_CALL" -> projectToolCallDto(id, tid, nowMillis)
        "APPROVAL" -> projectApprovalDto(id, tid, nowMillis)
        "QUESTION" -> RuntimePhaseItem(id, itemId, "Question", text.orEmpty(), turnId = tid, at = nowMillis)
        else -> UnknownConversationItem(
            id = id,
            rawItemId = itemId,
            type = upperKind,
            raw = ProtocolJson.encodeToJsonElement(SessionItemDto.serializer(), this).jsonObject,
            turnId = tid,
            at = nowMillis,
        )
    }
}

private fun SessionItemDto.projectUserDto(
    id: Long,
    tid: String?,
    upperKind: String,
    nowMillis: Long?,
): UserMessageItem {
    val label = when {
        upperKind == "USER_STEER" || metadata["origin"] == "STEERING" -> USER_STEERING_LABEL
        metadata["origin"] == "DELEGATION" -> DELEGATION_TURN_LABEL
        else -> USER_TURN_LABEL
    }
    val content = text.orEmpty()
    return UserMessageItem(id, itemId, label, content, content, turnId = tid, at = nowMillis)
}

private fun SessionItemDto.projectMessageDto(
    id: Long,
    tid: String?,
    upperKind: String,
    nowMillis: Long?,
): MessageItem {
    val completed = status.equals("COMPLETED", ignoreCase = true)
    val (role, content, isFinal) = when (upperKind) {
        "TURN_FAILED" -> Triple(
            TranscriptRole.ERROR,
            metadata["errorMessage"]?.takeIf { it.isNotBlank() } ?: text.orEmpty().ifBlank { errorCode.orEmpty() },
            true,
        )
        "AGENT_MESSAGE" -> Triple(TranscriptRole.ASSISTANT, text.orEmpty(), completed)
        "REASONING" -> Triple(TranscriptRole.THINKING, text.orEmpty(), completed)
        else -> Triple(TranscriptRole.NOTICE, text.orEmpty(), true)
    }
    return MessageItem(id, itemId, role, content, isFinal, turnId = tid, at = nowMillis)
}

private fun SessionItemDto.projectToolCallDto(
    id: Long,
    tid: String?,
    nowMillis: Long?,
): ToolCallItem {
    val parsed = ToolCallStatus.fromWire(status)
    return ToolCallItem(
        id = id,
        rawItemId = itemId,
        toolCallId = metadata["callId"] ?: itemId,
        toolName = tool.orEmpty(),
        rawStatus = status,
        argumentsJson = argumentsJson,
        resultJson = output,
        status = parsed,
        startedAt = nowMillis ?: 0L,
        finishedAt = if (parsed == ToolCallStatus.DONE || parsed == ToolCallStatus.FAILED) nowMillis else null,
        turnId = tid,
        at = nowMillis,
    )
}

private fun SessionItemDto.projectApprovalDto(
    id: Long,
    tid: String?,
    nowMillis: Long?,
): ApprovalItem = ApprovalItem(
    id = id,
    rawItemId = itemId,
    pendingId = metadata["approvalId"] ?: itemId,
    domain = metadata["domain"].orEmpty(),
    mode = ConfirmationMode.ASK_EVERY_TIME,
    status = ConfirmationStatus.fromWire(metadata["state"] ?: status),
    createdAt = nowMillis ?: 0L,
    alwaysAsk = metadata["alwaysAsk"].equals("true", ignoreCase = true),
    turnId = tid,
    at = nowMillis,
)

private fun userMessageFromJson(
    id: Long,
    rawId: String,
    kind: String,
    json: JsonObject,
    meta: JsonObject,
    turnId: String?,
): UserMessageItem {
    val text = json.stringOrEmpty("text")
    val isSteering = kind == "USER_STEER" || meta.stringOrNull("origin") == "STEERING"
    val label = when {
        isSteering -> USER_STEERING_LABEL
        meta.stringOrNull("origin") == "DELEGATION" -> DELEGATION_TURN_LABEL
        else -> USER_TURN_LABEL
    }
    return UserMessageItem(id, rawId, label, text, text, turnId = turnId)
}

private fun messageFromJson(
    id: Long,
    rawId: String,
    kind: String,
    json: JsonObject,
    meta: JsonObject,
    turnId: String?,
): MessageItem {
    val completed = json.stringOrEmpty("status").equals("COMPLETED", ignoreCase = true)
    val (role, content, isFinal) = when (kind) {
        "TURN_FAILED" -> Triple(
            TranscriptRole.ERROR,
            meta.stringOrNull("errorMessage") ?: json.stringOrEmpty("text"),
            true,
        )
        "AGENT_MESSAGE" -> Triple(TranscriptRole.ASSISTANT, json.stringOrEmpty("text"), completed)
        "REASONING" -> Triple(TranscriptRole.THINKING, json.stringOrEmpty("text"), completed)
        else -> Triple(TranscriptRole.NOTICE, json.stringOrEmpty("text"), true)
    }
    return MessageItem(id, rawId, role, content, isFinal, turnId = turnId)
}

private fun toolCallFromJson(
    id: Long,
    rawId: String,
    json: JsonObject,
    meta: JsonObject,
    turnId: String?,
): ToolCallItem = ToolCallItem(
    id = id,
    rawItemId = rawId,
    toolCallId = meta.stringOrNull("callId") ?: rawId,
    toolName = json.stringOrEmpty("tool"),
    rawStatus = json.stringOrEmpty("status"),
    argumentsJson = json.stringOrNull("argumentsJson"),
    resultJson = json.stringOrNull("output"),
    status = ToolCallStatus.fromWire(json.stringOrNull("status")),
    startedAt = 0L,
    turnId = turnId,
)

private fun approvalFromJson(
    id: Long,
    rawId: String,
    json: JsonObject,
    meta: JsonObject,
    turnId: String?,
): ApprovalItem = ApprovalItem(
    id = id,
    rawItemId = rawId,
    pendingId = meta.stringOrNull("approvalId") ?: rawId,
    domain = meta.stringOrEmpty("domain"),
    mode = ConfirmationMode.ASK_EVERY_TIME,
    status = ConfirmationStatus.fromWire(meta.stringOrNull("state") ?: json.stringOrNull("status")),
    createdAt = 0L,
    alwaysAsk = meta.stringOrNull("alwaysAsk").equals("true", ignoreCase = true),
    turnId = turnId,
)

private fun tryParseJsonObject(raw: String): JsonObject? =
    runCatching { ProtocolJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()

private fun tryParseResultLine(raw: String): JsonObject? {
    for (line in raw.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.startsWith("result=")) {
            return tryParseJsonObject(trimmed.substring("result=".length).trim())
        }
    }
    return null
}

internal fun JsonObject.stringOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.stringOrEmpty(key: String): String =
    stringOrNull(key).orEmpty()

internal fun JsonObject.longOrNull(key: String): Long? =
    (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }

/** Maps Protocol v3 [ApprovalMode] to UI [ConfirmationMode]. */
fun ApprovalMode.toConfirmationMode(): ConfirmationMode = when (this) {
    ApprovalMode.DENY_ALL -> ConfirmationMode.DENY_ALL
    ApprovalMode.ASK -> ConfirmationMode.ASK_EVERY_TIME
    ApprovalMode.APPROVE_ALL -> ConfirmationMode.ALLOW_ALL_SESSION
}

/** Maps UI [ConfirmationMode] to Protocol v3 [ApprovalMode]. */
fun ConfirmationMode.toApprovalMode(): ApprovalMode = when (this) {
    ConfirmationMode.DENY_ALL -> ApprovalMode.DENY_ALL
    ConfirmationMode.ALLOW_ALL_SESSION -> ApprovalMode.APPROVE_ALL
    ConfirmationMode.ASK_EVERY_TIME, ConfirmationMode.ALLOW_CONFIRMED_DOMAINS -> ApprovalMode.ASK
}

/** True when [ApprovalDecision] grants execution (`APPROVE_ONCE` or `APPROVE_SESSION`). */
val ApprovalDecision.isApprove: Boolean
    get() = this == ApprovalDecision.APPROVE_ONCE || this == ApprovalDecision.APPROVE_SESSION

/** True when [SessionSummaryDto] is currently running a turn. */
val SessionSummaryDto.isRunning: Boolean
    get() = status == SessionStatus.RUNNING

/** Projects Protocol v3 [ConfigSnapshotDto] into UI [ProviderEditState]. */
fun ConfigSnapshotDto.toProviderEditState(): ProviderEditState {
    val normalizedWire = wire.lowercase()
    val isAnthropic = "anthropic" in normalizedWire ||
        normalizedWire == "messages" ||
        providerId.equals("anthropic", ignoreCase = true)
    val provider = if (isAnthropic) ModelProvider.ANTHROPIC else ModelProvider.OPENAI
    val endpoint = when {
        isAnthropic -> ProviderEndpoint.MESSAGES
        "responses" in normalizedWire -> ProviderEndpoint.RESPONSES
        else -> ProviderEndpoint.CHAT_COMPLETIONS
    }
    return ProviderEditState(
        model = model,
        variant = reasoningEffort.orEmpty(),
        baseUrl = baseUrl,
        profileId = providerId,
        profileLabel = providerId.ifEmpty { provider.label },
        provider = provider,
        endpoint = endpoint,
        hasApiKey = hasApiKey,
        service = providerId,
    )
}

/** Formats a [Finding] into a concise human-readable fallback description. */
fun Finding.describe(): String {
    if (code == "TEXT" && args.isNotEmpty()) return args.joinToString(" ")
    val parts = buildList {
        if (code.isNotEmpty() && code !in setOf("PARTS", "LIST", "LINES")) add(code)
        addAll(args)
        more.map(Finding::describe).filter(String::isNotEmpty).forEach(::add)
    }
    return parts.joinToString(" · ")
}

val ModelUsage.totalTokens: Long get() = inputTokens + outputTokens

val ModelUsage.cacheHitPercent: Int?
    get() {
        if (inputTokens <= 0L || (cacheReadTokens <= 0L && cacheWriteTokens <= 0L)) return null
        return ((cacheReadTokens.toDouble() / inputTokens.toDouble()) * 100.0).coerceIn(0.0, 100.0).roundToInt()
    }

val Offer.isEmpty: Boolean get() = options.isEmpty() && controls.isEmpty() && cards.isEmpty()

/** Formats confirmation text for an offered option or control panel matching SDK `ReplyWords`. */
object OfferReplyFormatter {
    fun pickOption(ordinal: Int, chinese: Boolean): String =
        if (chinese) "第${ordinal}个" else "Option $ordinal"

    fun formatControlPanel(
        controls: List<Control>,
        values: List<Any>,
        chinese: Boolean,
    ): String = panelReply(controls, values, if (chinese) ReplyWords.CHINESE else ReplyWords.ENGLISH)
}
