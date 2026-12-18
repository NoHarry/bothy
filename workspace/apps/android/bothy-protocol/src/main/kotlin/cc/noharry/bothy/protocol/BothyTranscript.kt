package cc.noharry.bothy.protocol

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.view.ShownPage
import cc.noharry.agent.appserver.protocol.view.shownPage as dtoShownPage
import cc.noharry.agent.appserver.protocol.view.toHtmlArtifactPreview as dtoToHtmlArtifactPreview
import cc.noharry.agent.appserver.protocol.ArtifactPreview
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Labels used on client-projected [ConversationItem.TurnHeader] rows. */
const val USER_TURN_LABEL = "You"
const val USER_STEERING_LABEL = "User steering"
const val DELEGATION_TURN_LABEL = "Delegation"

/** Client-projected message role derived from canonical Protocol v3 [SessionItemDto]. */
@Serializable
enum class TranscriptRole {
    ASSISTANT,
    THINKING,
    RUNTIME,
    STATUS,
    ERROR,
    NOTICE,
}

/** Client-projected tool call status derived from canonical Protocol v3 [SessionItemDto.status]. */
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
            "FAILED", "DECLINED", "CANCELLED" -> FAILED
            else -> UNKNOWN
        }
    }
}

/** Client-projected approval status derived from Protocol v3 approval events. */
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
            "FAILED", "CANCELLED" -> FAILED
            else -> PENDING
        }
    }
}

/**
 * Client-side conversation transcript row projected from canonical Protocol v3 [SessionItemDto].
 * Kept strictly in `bothy-protocol` (never sent as a v2 server snapshot).
 */
@Serializable
sealed interface ConversationItem {
    val id: Long
    val rawItemId: String
    val turnId: String?
    val at: Long?

    @Serializable
    @SerialName("userMessage")
    data class TurnHeader(
        override val id: Long,
        val label: String,
        val preview: String,
        val fullText: String,
        override val rawItemId: String = "",
        override val turnId: String? = null,
        override val at: Long? = null,
    ) : ConversationItem

    @Serializable
    @SerialName("message")
    data class MessageItem(
        override val id: Long,
        val role: TranscriptRole,
        val content: String,
        val final: Boolean = false,
        override val rawItemId: String = "",
        override val turnId: String? = null,
        override val at: Long? = null,
    ) : ConversationItem

    @Serializable
    @SerialName("toolCall")
    data class ToolCallItem(
        override val id: Long,
        val toolCallId: String = "",
        val toolName: String,
        val argumentsJson: String?,
        val resultJson: String?,
        val status: ToolCallStatus,
        val startedAt: Long = 0L,
        val finishedAt: Long? = null,
        override val rawItemId: String = "",
        override val turnId: String? = null,
        override val at: Long? = null,
    ) : ConversationItem {
        fun toSessionItemDto(): SessionItemDto = SessionItemDto(
            itemId = rawItemId.ifEmpty { id.toString() },
            turnId = turnId.orEmpty(),
            kind = "tool_call",
            status = when (status) {
                ToolCallStatus.RUNNING -> "IN_PROGRESS"
                ToolCallStatus.DONE -> "COMPLETED"
                ToolCallStatus.FAILED -> "FAILED"
                ToolCallStatus.UNKNOWN -> "UNKNOWN"
            },
            tool = toolName,
            argumentsJson = argumentsJson,
            output = resultJson,
        )
    }

    @Serializable
    @SerialName("approval")
    data class ApprovalItem(
        override val id: Long,
        val pendingId: String,
        val domain: String,
        val mode: ConfirmationMode,
        val status: ConfirmationStatus,
        val createdAt: Long = 0L,
        val resolvedAt: Long? = null,
        val alwaysAsk: Boolean = false,
        override val rawItemId: String = "",
        override val turnId: String? = null,
        override val at: Long? = null,
    ) : ConversationItem

    @Serializable
    @SerialName("phase")
    data class RuntimePhaseItem(
        override val id: Long,
        val title: String,
        val body: String,
        val markdown: Boolean = false,
        override val rawItemId: String = "",
        override val turnId: String? = null,
        override val at: Long? = null,
    ) : ConversationItem
}

/** Whether a transcript row starts folded in the console/phone transcript views. */
val ConversationItem.foldedByDefault: Boolean
    get() = when (this) {
        is ConversationItem.MessageItem ->
            role == TranscriptRole.THINKING || role == TranscriptRole.STATUS || role == TranscriptRole.RUNTIME
        is ConversationItem.ToolCallItem, is ConversationItem.RuntimePhaseItem -> true
        is ConversationItem.TurnHeader, is ConversationItem.ApprovalItem -> false
    }

/** Whether [ConversationItem] opens a new logical turn (steering stays within the current turn). */
val ConversationItem.isTurnStart: Boolean
    get() = this is ConversationItem.TurnHeader && label != USER_STEERING_LABEL

/** Convenience adapter forwarding [ConversationItem.ToolCallItem] to Protocol v3 [SessionItemDto.shownPage]. */
fun ConversationItem.ToolCallItem.shownPage(): ShownPage? = toSessionItemDto().dtoShownPage()

/** Convenience adapter forwarding [ConversationItem.ToolCallItem] to Protocol v3 [SessionItemDto.toHtmlArtifactPreview]. */
fun ConversationItem.ToolCallItem.toHtmlArtifactPreview(): ArtifactPreview? = toSessionItemDto().dtoToHtmlArtifactPreview()

/** Stable positive 63-bit ID derived from a Protocol v3 string `itemId`. */
fun stableItemId(rawId: String): Long {
    rawId.toLongOrNull()?.takeIf { it > 0L }?.let { return it }
    var hash = 1469598103934665603L
    for (ch in rawId) {
        hash = (hash xor ch.code.toLong()) * 1099511628211L
    }
    val positive = hash and Long.MAX_VALUE
    return if (positive == 0L) 1L else positive
}

/** Projects a canonical Protocol v3 [SessionItemDto] into a client [ConversationItem], or null for internal records. */
fun SessionItemDto.toConversationItem(nowMillis: Long? = null): ConversationItem? {
    val numericId = stableItemId(itemId)
    val tid = turnId.takeIf { it.isNotBlank() }
    val normalizedKind = kind.lowercase()
    return when (normalizedKind) {
        "user_message", "user_steer" -> projectUserItem(numericId, tid, normalizedKind, nowMillis)
        "agent_message" -> projectMessage(numericId, tid, TranscriptRole.ASSISTANT, text.orEmpty(), status.equals("COMPLETED", true), nowMillis)
        "reasoning" -> projectMessage(numericId, tid, TranscriptRole.THINKING, text.orEmpty(), status.equals("COMPLETED", true), nowMillis)
        "notice" -> projectMessage(numericId, tid, TranscriptRole.NOTICE, text.orEmpty(), true, nowMillis)
        "turn_failed" -> projectMessage(numericId, tid, TranscriptRole.ERROR, errorDisplayText(), true, nowMillis)
        "tool_call" -> projectToolCallItem(numericId, tid, nowMillis)
        "approval" -> projectApprovalItem(numericId, tid, nowMillis)
        "question" -> ConversationItem.RuntimePhaseItem(numericId, "Question", text.orEmpty(), rawItemId = itemId, turnId = tid, at = nowMillis)
        else -> null
    }
}

private fun SessionItemDto.errorDisplayText(): String =
    metadata["errorMessage"]?.takeIf { it.isNotBlank() } ?: text.orEmpty().ifBlank { errorCode.orEmpty() }

private fun SessionItemDto.projectMessage(
    numericId: Long,
    tid: String?,
    role: TranscriptRole,
    content: String,
    isFinal: Boolean,
    nowMillis: Long?,
): ConversationItem.MessageItem = ConversationItem.MessageItem(
    id = numericId,
    role = role,
    content = content,
    final = isFinal,
    rawItemId = itemId,
    turnId = tid,
    at = nowMillis,
)

private fun SessionItemDto.projectToolCallItem(
    numericId: Long,
    tid: String?,
    nowMillis: Long?,
): ConversationItem.ToolCallItem {
    val toolStatus = ToolCallStatus.fromWire(status)
    return ConversationItem.ToolCallItem(
        id = numericId,
        toolCallId = metadata["callId"] ?: itemId,
        toolName = tool.orEmpty(),
        argumentsJson = argumentsJson,
        resultJson = output,
        status = toolStatus,
        startedAt = nowMillis ?: 0L,
        finishedAt = if (toolStatus != ToolCallStatus.RUNNING) nowMillis else null,
        rawItemId = itemId,
        turnId = tid,
        at = nowMillis,
    )
}

private fun SessionItemDto.projectApprovalItem(
    numericId: Long,
    tid: String?,
    nowMillis: Long?,
): ConversationItem.ApprovalItem = ConversationItem.ApprovalItem(
    id = numericId,
    pendingId = metadata["approvalId"] ?: itemId,
    domain = metadata["domain"].orEmpty(),
    mode = ConfirmationMode.ASK_EVERY_TIME,
    status = ConfirmationStatus.fromWire(metadata["state"] ?: status),
    createdAt = nowMillis ?: 0L,
    alwaysAsk = metadata["alwaysAsk"].equals("true", ignoreCase = true),
    rawItemId = itemId,
    turnId = tid,
    at = nowMillis,
)

private fun SessionItemDto.projectUserItem(
    numericId: Long,
    tid: String?,
    normalizedKind: String,
    nowMillis: Long?,
): ConversationItem.TurnHeader {
    val label = when {
        normalizedKind == "user_steer" || metadata["origin"] == "STEERING" -> USER_STEERING_LABEL
        metadata["origin"] == "DELEGATION" -> DELEGATION_TURN_LABEL
        else -> USER_TURN_LABEL
    }
    val content = text.orEmpty()
    return ConversationItem.TurnHeader(
        id = numericId,
        label = label,
        preview = content.lineSequence().firstOrNull().orEmpty(),
        fullText = content,
        rawItemId = itemId,
        turnId = tid,
        at = nowMillis,
    )
}
