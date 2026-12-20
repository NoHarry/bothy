package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.ApprovalItem
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.RuntimePhaseItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.protocol.UnknownConversationItem
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.canonicalApprovalStatus
import cc.noharry.bothy.client.state.formatLosslessJson
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

private val WHITESPACE_RUN_RE = Regex("\\s+")

/** Renders one server-ordered [ConversationItem] inside the chat transcript timeline. */
@Composable
fun TranscriptItemTile(
    store: BothyStore,
    state: BothyState,
    item: ConversationItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
    onReviewApproval: (approvalId: String, sessionId: String?) -> Unit,
    modifier: Modifier = Modifier,
    canReviewApproval: Boolean? = null,
) {
    when (item) {
        is UserMessageItem -> UserMessageBubble(item = item, modifier = modifier)
        is MessageItem -> MessageItemRow(item = item, folded = folded, onToggleFold = onToggleFold, modifier = modifier)
        is ToolCallItem -> ToolCallRow(
            store = store,
            item = item,
            folded = folded,
            onToggleFold = onToggleFold,
            modifier = modifier,
        )
        is ApprovalItem -> ApprovalTranscriptRow(
            state = state,
            item = item,
            canReviewApproval = canReviewApproval,
            onReview = { onReviewApproval(item.pendingId, state.focusedSessionId.ifEmpty { null }) },
            modifier = modifier,
        )
        is RuntimePhaseItem -> RuntimePhaseRow(
            item = item,
            folded = folded,
            onToggleFold = onToggleFold,
            modifier = modifier,
        )
        is UnknownConversationItem -> Unit
    }
}

@Composable
private fun UserMessageBubble(
    item: UserMessageItem,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val text = item.fullText.ifEmpty { item.preview }
    val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 6.dp)

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 360.dp),
            shape = shape,
            color = colors.userBubble,
        ) {
            Column(modifier = Modifier.padding(horizontal = 15.dp, vertical = 11.dp)) {
                if (item.isSteering) {
                    Text(
                        text = strings.userSteeringBadge,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.accent,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                SelectionContainer {
                    Text(text = text, style = MaterialTheme.typography.bodyLarge, color = colors.text)
                }
            }
        }
    }
}

@Composable
private fun MessageItemRow(
    item: MessageItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    when (item.role) {
        TranscriptRole.ASSISTANT -> MarkdownMessage(
            data = item.content,
            modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
        )
        TranscriptRole.THINKING,
        TranscriptRole.RUNTIME,
        TranscriptRole.STATUS,
        -> {
            val isThinking = item.role == TranscriptRole.THINKING
            val title = if (isThinking) strings.thinkingTitle else item.role.name.lowercase()
            CollapsiblePill(
                icon = if (isThinking) Icons.Outlined.Psychology else Icons.Outlined.Info,
                title = title,
                subtitle = if (folded) previewLine(item.content) else null,
                folded = folded,
                onToggle = onToggleFold,
                modifier = modifier,
            ) {
                SelectionContainer {
                    Text(
                        text = item.content,
                        style = MaterialTheme.typography.bodySmall.copy(color = colors.muted, lineHeight = 18.sp),
                    )
                }
            }
        }
        TranscriptRole.ERROR -> ErrorMessageRow(content = item.content, modifier = modifier)
        TranscriptRole.NOTICE -> NoticeMessageRow(content = item.content, modifier = modifier)
    }
}

@Composable
private fun ErrorMessageRow(
    content: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.danger.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = colors.danger,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(
                    text = content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.danger,
                )
            }
        }
    }
}

@Composable
private fun NoticeMessageRow(
    content: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Text(
            text = content,
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun ToolCallRow(
    store: BothyStore,
    item: ToolCallItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val shownPage = remember(item.status, item.toolName, item.resultJson) { item.shownPage() }
    val statusColor = when (item.status) {
        ToolCallStatus.RUNNING -> colors.activity
        ToolCallStatus.DONE -> colors.success
        ToolCallStatus.FAILED -> colors.danger
        ToolCallStatus.UNKNOWN -> colors.muted
    }
    val statusIcon = when (item.status) {
        ToolCallStatus.RUNNING -> Icons.Rounded.Sync
        ToolCallStatus.DONE -> Icons.Rounded.CheckCircleOutline
        ToolCallStatus.FAILED -> Icons.Rounded.ErrorOutline
        ToolCallStatus.UNKNOWN -> Icons.Outlined.Build
    }
    val trailing = listOfNotNull(
        strings.toolStatusLabel(item.status),
        formatToolDuration(item.startedAt, item.finishedAt),
    ).joinToString(" · ")

    Column(modifier = modifier.fillMaxWidth()) {
        CollapsiblePill(
            icon = statusIcon,
            iconColor = statusColor,
            title = item.toolName,
            trailingText = trailing,
            folded = folded,
            onToggle = onToggleFold,
        ) {
            ToolCallDetailsBody(item = item)
        }
        if (shownPage != null) {
            Spacer(modifier = Modifier.height(8.dp))
            DrawnPageCard(store = store, page = shownPage)
        }
    }
}

@Composable
private fun ToolCallDetailsBody(item: ToolCallItem) {
    val strings = LocalAppStrings.current
    val args = item.argumentsJson
    if (!args.isNullOrEmpty()) {
        val formattedArgs = remember(args) { formatLosslessJson(args) }
        Text(text = strings.toolArguments, style = MaterialTheme.typography.labelSmall)
        Spacer(modifier = Modifier.height(4.dp))
        MonoBox(text = formattedArgs)
    }
    val result = item.resultJson
    if (!result.isNullOrEmpty()) {
        if (!args.isNullOrEmpty()) Spacer(modifier = Modifier.height(8.dp))
        val formattedResult = remember(result) { formatLosslessJson(result) }
        Text(text = strings.toolResult, style = MaterialTheme.typography.labelSmall)
        Spacer(modifier = Modifier.height(4.dp))
        MonoBox(text = formattedResult)
    }
}

private data class ApprovalRowPresentation(
    val pending: Boolean,
    val isActionable: Boolean,
    val summary: String,
)

private fun resolveApprovalRowPresentation(
    state: BothyState,
    item: ApprovalItem,
    canReviewApproval: Boolean?,
    resolvedLabel: String,
    statusFormatter: (ConfirmationStatus) -> String,
): ApprovalRowPresentation {
    val sessionId = state.focusedSessionId
    val evidence = if (sessionId.isNotEmpty()) {
        state.approvalEvidenceFor(sessionId, item.pendingId)
    } else {
        state.approvalEvidence[item.pendingId]
    }
    val effectiveStatus = canonicalApprovalStatus(item.status, evidence)
    val isTerminal = effectiveStatus != ConfirmationStatus.PENDING ||
        evidence?.terminal == true ||
        state.isApprovalTerminal(item.pendingId, sessionId.ifEmpty { null })
    val isActionable = (canReviewApproval ?: true) && state.isApprovalRowActionable(item)
    val pending = !isTerminal && effectiveStatus == ConfirmationStatus.PENDING && isActionable
    val statusLabel = if (isTerminal && effectiveStatus == ConfirmationStatus.PENDING) {
        resolvedLabel
    } else {
        statusFormatter(effectiveStatus)
    }
    val summary = listOf(statusLabel, item.domain).filter { it.isNotEmpty() }.joinToString(" · ")
    return ApprovalRowPresentation(pending = pending, isActionable = isActionable, summary = summary)
}

@Composable
private fun ApprovalTranscriptRow(
    state: BothyState,
    item: ApprovalItem,
    canReviewApproval: Boolean?,
    onReview: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val view = resolveApprovalRowPresentation(
        state = state,
        item = item,
        canReviewApproval = canReviewApproval,
        resolvedLabel = strings.approvalResolved,
        statusFormatter = strings::approvalStatusLabel,
    )

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = if (view.pending) colors.activitySoft else colors.panel,
        border = BorderStroke(1.dp, if (view.pending) colors.activity else colors.borderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (view.pending) Icons.Outlined.GppMaybe else Icons.Outlined.VerifiedUser,
                contentDescription = null,
                tint = if (view.pending) colors.activity else colors.muted,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = view.summary,
                style = MaterialTheme.typography.bodySmall.copy(
                    color = if (view.pending) colors.text else colors.muted,
                    fontWeight = if (view.pending) FontWeight.SemiBold else FontWeight.Normal,
                ),
                modifier = Modifier.weight(1f),
            )
            if (view.isActionable) {
                TextButton(onClick = onReview) { Text(strings.approvalReview) }
            }
        }
    }
}

@Composable
private fun RuntimePhaseRow(
    item: RuntimePhaseItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CollapsiblePill(
        icon = Icons.Outlined.Layers,
        title = item.title,
        folded = folded,
        onToggle = onToggleFold,
        modifier = modifier,
    ) {
        if (item.markdown) {
            MarkdownMessage(
                data = item.body,
                textStyle = MaterialTheme.typography.bodySmall,
            )
        } else {
            SelectionContainer {
                Text(text = item.body, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun CollapsiblePill(
    icon: ImageVector,
    title: String,
    folded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailingText: String? = null,
    iconColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            CollapsiblePillHeader(
                icon = icon,
                iconColor = iconColor ?: colors.muted,
                headerText = if (!subtitle.isNullOrEmpty()) "$title · $subtitle" else title,
                trailingText = trailingText,
                folded = folded,
                onToggle = onToggle,
            )
            if (!folded) {
                BothyDivider()
                Column(modifier = Modifier.padding(12.dp), content = content)
            }
        }
    }
}

@Composable
private fun CollapsiblePillHeader(
    icon: ImageVector,
    iconColor: Color,
    headerText: String,
    trailingText: String?,
    folded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = headerText,
            style = MaterialTheme.typography.labelMedium,
            color = colors.inkSoft,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!trailingText.isNullOrEmpty()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = trailingText, style = MaterialTheme.typography.labelSmall)
        }
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            imageVector = if (folded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
            contentDescription = null,
            tint = colors.muted,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun MonoBox(text: String) {
    val colors = LocalBothyColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.codeBg)
            .padding(10.dp),
    ) {
        SelectionContainer {
            Text(
                text = text,
                style = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = colors.text,
                ),
            )
        }
    }
}

private fun previewLine(content: String): String =
    content.replace(WHITESPACE_RUN_RE, " ").trim()

internal fun formatToolDuration(startedAt: Long, finishedAt: Long?): String? {
    if (startedAt <= 0L || finishedAt == null || finishedAt < startedAt) return null
    val ms = finishedAt - startedAt
    if (ms < 1_000L) return "${ms}ms"
    val tenths = (ms + 50L) / 100L
    return "${tenths / 10L}.${tenths % 10L}s"
}
