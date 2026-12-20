package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.SwarmMemberDto
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.postSwarmMessage
import cc.noharry.bothy.client.state.refreshSwarmBoard
import cc.noharry.bothy.client.state.refreshSwarmStatus
import cc.noharry.bothy.ui.design.BothyBadge
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

private val SWARM_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/** Swarm inspector tab showing live member roster, shared message board, and quick post input. */
@Composable
fun InspectorSwarmTab(
    store: BothyStore,
    state: BothyState,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val isZh = LocalAppStrings.current.isZh
    var posting by remember { mutableStateOf(false) }

    LaunchedEffect(state.connected, state.focusedSessionId) {
        if (state.connected && state.focusedSessionId.isNotEmpty()) {
            store.refreshSwarmStatus()
            store.refreshSwarmBoard()
        }
    }

    val swarm = state.swarmStatus
    val messages = state.swarmBoardMessages
    if (swarm == null && messages.isEmpty()) {
        InspectorEmptyState(
            title = if (isZh) "当前会话未启动 Swarm 协作" else "No active swarm",
            subtitle = if (isZh) "多代理协作启动后可在此查看成员与留言板" else "Active worker roster and board messages appear here",
            modifier = modifier,
        )
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (swarm != null) {
            SwarmRosterSection(swarm = swarm)
            BothyDivider()
        }
        SwarmBoardFeed(messages = messages, modifier = Modifier.weight(1f))
        if (swarm != null && state.connected) {
            BothyDivider()
            SwarmQuickPostBar(
                posting = posting,
                onSend = { text, onSent ->
                    posting = true
                    scope.launch {
                        val ok = store.postSwarmMessage(text)
                        posting = false
                        if (ok) onSent()
                    }
                },
            )
        }
    }
}

@Composable
private fun SwarmRosterSection(swarm: SwarmStatusResult) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Column(
        modifier = Modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = if (isZh) "成员 (${swarm.members.size})" else "Roster (${swarm.members.size})",
                style = MaterialTheme.typography.labelMedium,
                color = colors.muted,
                modifier = Modifier.weight(1f),
            )
            if (swarm.stalled) {
                BothyBadge(
                    text = if (isZh) "已停滞" else "Stalled",
                    containerColor = colors.activitySoft,
                    contentColor = colors.activity,
                )
            }
            Text(
                text = "#${swarm.boardHeadSeq}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = colors.tertiary,
            )
        }
        swarm.members.forEach { member -> SwarmMemberRow(member = member) }
    }
}

@Composable
private fun SwarmMemberRow(member: SwarmMemberDto) {
    val colors = LocalBothyColors.current
    val dotColor = swarmStateDotColor(member.state, colors)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(dotColor))
        Text(
            text = member.name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = member.preset,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            color = colors.tertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BothyBadge(
            text = member.state.name.lowercase(),
            containerColor = dotColor.copy(alpha = 0.14f),
            contentColor = dotColor,
        )
    }
}

@Composable
private fun SwarmBoardFeed(
    messages: List<BoardMessageDto>,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    if (messages.isEmpty()) {
        InspectorEmptyState(
            title = if (isZh) "留言板暂无消息" else "No board messages yet",
            modifier = modifier,
        )
        return
    }
    SelectionContainer(modifier = modifier.fillMaxSize()) {
        InspectorScrollableList(
            contentPadding = PaddingValues(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(messages, key = { it.seq }) { msg ->
                SwarmBoardMessageCard(message = msg)
            }
        }
    }
}

@Composable
private fun SwarmBoardMessageCard(message: BoardMessageDto) {
    val colors = LocalBothyColors.current
    val sender = message.fromName.ifBlank { message.fromMemberId }
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = colors.elevated,
        border = BorderStroke(1.dp, colors.borderSubtle),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text = "#${message.seq}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.tertiary)
                Text(
                    text = sender,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!message.directedTo.isNullOrBlank()) {
                    BothyBadge(text = "@${message.directedTo}", containerColor = colors.accentSoft, contentColor = colors.accent)
                } else if (message.broadcastAll) {
                    BothyBadge(text = "@all", containerColor = colors.activitySoft, contentColor = colors.activity)
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(text = formatSwarmTime(message.createdAtEpochMillis), style = MaterialTheme.typography.labelSmall, color = colors.tertiary)
            }
            Text(text = message.body, style = MaterialTheme.typography.bodySmall, color = colors.text)
        }
    }
}

@Composable
private fun SwarmQuickPostBar(
    posting: Boolean,
    onSend: (String, onSent: () -> Unit) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val fieldState = rememberTextFieldState()
    val placeholder = if (isZh) "向协作面板发消息…" else "Post to swarm board…"
    val trimmed = fieldState.text.toString().trim()
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.elevated,
            border = BorderStroke(1.dp, colors.border),
            modifier = Modifier.weight(1f),
        ) {
            Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                if (fieldState.text.isEmpty()) {
                    Text(text = placeholder, style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
                }
                BasicTextField(
                    state = fieldState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    onKeyboardAction = {
                        val text = fieldState.text.toString().trim()
                        if (text.isNotEmpty() && !posting) onSend(text) { fieldState.clearText() }
                    },
                    cursorBrush = SolidColor(colors.accent),
                    textStyle = TextStyle(fontSize = 12.sp, color = colors.text),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        IconButton(
            enabled = trimmed.isNotEmpty() && !posting,
            onClick = { onSend(trimmed) { fieldState.clearText() } },
            modifier = Modifier.size(30.dp),
        ) {
            val tint = if (trimmed.isNotEmpty() && !posting) colors.accent else colors.tertiary
            Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        }
    }
}

internal fun isSwarmActive(swarm: SwarmStatusResult?): Boolean {
    if (swarm == null || swarm.members.isEmpty()) return false
    return swarm.members.any { it.state != SwarmMemberStateDto.CLOSED }
}

private fun swarmStateDotColor(state: SwarmMemberStateDto, colors: BothyColors): Color = when (state) {
    SwarmMemberStateDto.RUNNING, SwarmMemberStateDto.READY -> colors.success
    SwarmMemberStateDto.FAILED -> colors.danger
    SwarmMemberStateDto.BLOCKED, SwarmMemberStateDto.PARKING -> colors.warning
    else -> colors.tertiary
}

private fun formatSwarmTime(epochMillis: Long): String {
    if (epochMillis <= 0L) return ""
    return runCatching {
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(SWARM_TIME_FORMATTER)
    }.getOrDefault("")
}
