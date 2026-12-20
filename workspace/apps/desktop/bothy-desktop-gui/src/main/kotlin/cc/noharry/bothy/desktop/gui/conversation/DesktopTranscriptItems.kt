package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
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
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.protocol.UnknownConversationItem
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.canonicalApprovalStatus
import cc.noharry.bothy.ui.chat.MarkdownMessage
import cc.noharry.bothy.ui.design.BothyBadge
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

private val COLLAPSE_SPACE_RE = Regex("\\s+")

/**
 * Renders one centered (`maxWidth = 820.dp`) developer-grade transcript row inside
 * [DesktopConversationPane].
 */
@Composable
fun DesktopTranscriptItemRow(
    store: BothyStore,
    state: BothyState,
    item: ConversationItem,
    onOpenFileInInspector: (String) -> Unit,
    onReopenApproval: (String, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val folded = state.isFolded(item)
    val onToggleFold = { store.toggleItemFold(item) }

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
            when (item) {
                is UserMessageItem -> DesktopUserMessageRow(item = item)
                is MessageItem -> DesktopMessageRow(
                    item = item,
                    folded = folded,
                    onToggleFold = onToggleFold,
                )
                is ToolCallItem -> DesktopToolCallRow(
                    store = store,
                    item = item,
                    folded = folded,
                    onToggleFold = onToggleFold,
                    onOpenFileInInspector = onOpenFileInInspector,
                )
                is ApprovalItem -> DesktopApprovalTranscriptRow(
                    state = state,
                    item = item,
                    onReopenApproval = onReopenApproval,
                )
                is RuntimePhaseItem -> DesktopRuntimePhaseRow(
                    item = item,
                    folded = folded,
                    onToggleFold = onToggleFold,
                )
                is UnknownConversationItem -> Unit
            }
        }
    }
}

@Composable
private fun DesktopUserMessageRow(item: UserMessageItem) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val text = item.fullText.ifEmpty { item.preview }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    Row(
        modifier = Modifier.fillMaxWidth().hoverable(interaction),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalAlignment = Alignment.Bottom,
    ) {
        if (hovered && text.isNotEmpty()) {
            QuietCopyIconButton(textToCopy = text)
        }
        Surface(
            modifier = Modifier.widthIn(max = 580.dp),
            shape = RoundedCornerShape(topStart = 14.dp, topEnd = 14.dp, bottomStart = 14.dp, bottomEnd = 4.dp),
            color = colors.userBubble,
            border = BorderStroke(1.dp, colors.borderSubtle),
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (item.isSteering) {
                    BothyBadge(
                        text = strings.userSteeringBadge,
                        containerColor = colors.accentSoft,
                        contentColor = colors.accent,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
                SelectionContainer {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = colors.text,
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopMessageRow(
    item: MessageItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    when (item.role) {
        TranscriptRole.ASSISTANT -> DesktopAssistantMessageRow(item = item)
        TranscriptRole.THINKING,
        TranscriptRole.RUNTIME,
        TranscriptRole.STATUS,
        -> {
            val isThinking = item.role == TranscriptRole.THINKING
            DesktopCollapsibleHairlineBlock(
                icon = if (isThinking) Icons.Outlined.Psychology else Icons.Outlined.Info,
                title = if (isThinking) strings.thinkingTitle else item.role.name.lowercase(),
                subtitle = if (folded) item.content.replace(COLLAPSE_SPACE_RE, " ").trim() else null,
                folded = folded,
                onToggle = onToggleFold,
            ) {
                SelectionContainer {
                    Text(
                        text = item.content,
                        style = MaterialTheme.typography.bodySmall.copy(color = colors.muted, lineHeight = 18.sp),
                    )
                }
            }
        }
        TranscriptRole.ERROR -> DesktopErrorMessageRow(content = item.content)
        TranscriptRole.NOTICE -> DesktopNoticeMessageRow(content = item.content)
    }
}

@Composable
private fun DesktopAssistantMessageRow(item: MessageItem) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val timeLabel = remember(item.at, isZh) { formatMessageFooterTime(item.at, isZh) }
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SelectionContainer {
            MarkdownMessage(
                data = item.content,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (item.content.isNotBlank() && item.isFinal) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuietCopyIconButton(textToCopy = item.content)
                if (timeLabel != null) {
                    Text(
                        text = timeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.tertiary,
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopApprovalTranscriptRow(
    state: BothyState,
    item: ApprovalItem,
    onReopenApproval: (String, String?) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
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
    val isActionable = state.isApprovalRowActionable(item)
    val pending = !isTerminal && effectiveStatus == ConfirmationStatus.PENDING && isActionable
    val statusLabel = if (isTerminal && effectiveStatus == ConfirmationStatus.PENDING) {
        strings.approvalResolved
    } else {
        strings.approvalStatusLabel(effectiveStatus)
    }
    val summary = listOf(statusLabel, item.domain).filter { it.isNotEmpty() }.joinToString(" · ")
    val reopenAction: () -> Unit = {
        val match = state.pendingApprovalById(item.pendingId, sessionId.ifEmpty { null })
        if (match != null) {
            onReopenApproval(match.pendingId, match.threadId.ifEmpty { sessionId.ifEmpty { null } })
        }
    }

    DesktopApprovalRowSurface(
        summary = summary,
        pending = pending,
        isActionable = isActionable,
        reviewLabel = strings.approvalReview,
        onReopen = reopenAction,
        colors = colors,
    )
}

@Composable
private fun DesktopApprovalRowSurface(
    summary: String,
    pending: Boolean,
    isActionable: Boolean,
    reviewLabel: String,
    onReopen: () -> Unit,
    colors: cc.noharry.bothy.ui.design.BothyColors,
) {
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(enabled = isActionable, onClick = onReopen),
        shape = shape,
        color = if (pending) colors.activitySoft.copy(alpha = 0.42f) else colors.panel.copy(alpha = 0.6f),
        border = BorderStroke(1.dp, if (pending) colors.activity.copy(alpha = 0.38f) else colors.borderSubtle),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (pending) Icons.Outlined.GppMaybe else Icons.Outlined.VerifiedUser,
                contentDescription = null,
                tint = if (pending) colors.activity else colors.muted,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall.copy(
                    color = if (pending) colors.text else colors.muted,
                    fontWeight = if (pending) FontWeight.SemiBold else FontWeight.Normal,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isActionable) {
                Text(
                    text = reviewLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.accent,
                )
            }
        }
    }
}

@Composable
private fun DesktopRuntimePhaseRow(
    item: RuntimePhaseItem,
    folded: Boolean,
    onToggleFold: () -> Unit,
) {
    DesktopCollapsibleHairlineBlock(
        icon = Icons.Outlined.Layers,
        title = item.title,
        subtitle = if (folded) item.body.replace(COLLAPSE_SPACE_RE, " ").trim() else null,
        folded = folded,
        onToggle = onToggleFold,
    ) {
        SelectionContainer {
            if (item.markdown) {
                MarkdownMessage(data = item.body, textStyle = MaterialTheme.typography.bodySmall)
            } else {
                Text(text = item.body, style = MaterialTheme.typography.bodySmall, color = LocalBothyColors.current.muted)
            }
        }
    }
}

@Composable
private fun DesktopCollapsibleHairlineBlock(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    folded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = LocalBothyColors.current
    if (folded) {
        WhisperCollapsedMetaLine(icon = icon, title = title, subtitle = subtitle, onExpand = onToggle)
        return
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.panel.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HairlineBlockHeader(icon = icon, title = title, subtitle = null, folded = false, onToggle = onToggle)
            BothyDivider()
            Box(modifier = Modifier.fillMaxWidth().padding(12.dp)) { content() }
        }
    }
}

@Composable
private fun WhisperCollapsedMetaLine(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    onExpand: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val display = if (subtitle.isNullOrBlank()) title else "$title · $subtitle"
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .hoverable(interactionSource)
            .background(if (hovered) colors.panel.copy(alpha = 0.65f) else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onExpand)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(13.dp))
        Text(
            text = display,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
            color = if (hovered) colors.text else colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = if (hovered) colors.muted else colors.tertiary,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
private fun HairlineBlockHeader(
    icon: ImageVector,
    title: String,
    subtitle: String?,
    folded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = colors.muted, modifier = Modifier.size(15.dp))
        Text(text = title, style = MaterialTheme.typography.labelMedium, color = colors.inkSoft, maxLines = 1)
        if (!subtitle.isNullOrEmpty()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }
        Icon(
            imageVector = if (folded) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            tint = colors.muted,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun DesktopErrorMessageRow(content: String) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.danger.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = colors.danger, modifier = Modifier.size(16.dp))
            SelectionContainer(modifier = Modifier.weight(1f)) {
                Text(text = content, style = MaterialTheme.typography.bodyMedium, color = colors.danger)
            }
        }
    }
}

@Composable
private fun DesktopNoticeMessageRow(content: String) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        SelectionContainer {
            Text(
                text = content,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun QuietCopyIconButton(textToCopy: String) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val copyToClipboard = rememberCopyToClipboard()
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var copied by remember(textToCopy) { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200L)
            copied = false
        }
    }

    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(RoundedCornerShape(6.dp))
            .hoverable(interactionSource)
            .background(if (hovered) colors.panel else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null) {
                copyToClipboard(textToCopy)
                copied = true
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            contentDescription = if (copied) strings.copied else strings.copy,
            tint = when {
                copied -> colors.success
                hovered -> colors.text
                else -> colors.tertiary
            },
            modifier = Modifier.size(14.dp),
        )
    }
}

private val TIME_ONLY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val ZH_WEEKDAY_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEEE HH:mm", Locale.SIMPLIFIED_CHINESE)
private val EN_WEEKDAY_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH)

internal fun formatMessageFooterTime(
    epochMillis: Long?,
    isZh: Boolean,
    zoneId: ZoneId = ZoneId.systemDefault(),
    nowMillis: Long = System.currentTimeMillis(),
): String? {
    if (epochMillis == null || epochMillis <= 0L) return null
    val msgTime = Instant.ofEpochMilli(epochMillis).atZone(zoneId)
    val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
    return if (msgTime.toLocalDate() == today) {
        msgTime.format(TIME_ONLY_FMT)
    } else {
        msgTime.format(if (isZh) ZH_WEEKDAY_TIME_FMT else EN_WEEKDAY_TIME_FMT)
    }
}
