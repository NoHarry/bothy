package cc.noharry.bothy.ui.threads

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.l10n.settingsUsageTitle
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/** Compact (phone) modal drawer hosting [ThreadDrawerContent]. */
@Composable
fun BothyModalDrawerSheet(
    state: BothyState,
    onNewChat: () -> Unit,
    onSelectThread: (String) -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenUsage: () -> Unit,
    onOpenSettings: () -> Unit,
    onCloseDrawer: () -> Unit,
    modifier: Modifier = Modifier,
    workspaceHeader: (@Composable () -> Unit)? = null,
) {
    val colors = LocalBothyColors.current
    ModalDrawerSheet(
        modifier = modifier,
        drawerContainerColor = colors.panel,
        drawerContentColor = colors.text,
        drawerTonalElevation = 0.dp,
    ) {
        ThreadDrawerContent(
            state = state,
            onNewChat = onNewChat,
            onSelectThread = onSelectThread,
            onDeleteThread = onDeleteThread,
            onOpenUsage = onOpenUsage,
            onOpenSettings = onOpenSettings,
            onCloseDrawer = onCloseDrawer,
            workspaceHeader = workspaceHeader,
        )
    }
}

/** Expanded (tablet/desktop) persistent navigation sidebar hosting [ThreadDrawerContent]. */
@Composable
fun BothyPersistentSidebar(
    state: BothyState,
    onNewChat: () -> Unit,
    onSelectThread: (String) -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenUsage: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 280.dp,
    workspaceHeader: (@Composable () -> Unit)? = null,
) {
    val colors = LocalBothyColors.current
    Row(modifier = modifier.width(width).fillMaxHeight()) {
        Surface(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            color = colors.panel,
            contentColor = colors.text,
            tonalElevation = 0.dp,
        ) {
            ThreadDrawerContent(
                state = state,
                onNewChat = onNewChat,
                onSelectThread = onSelectThread,
                onDeleteThread = onDeleteThread,
                onOpenUsage = onOpenUsage,
                onOpenSettings = onOpenSettings,
                workspaceHeader = workspaceHeader,
            )
        }
        VerticalDivider(thickness = 1.dp, color = colors.borderSubtle)
    }
}

/**
 * Reusable thread navigation content for both Compact [ModalDrawerSheet] and Expanded
 * persistent sidebars: optional Desktop workspace header, date-grouped threads with
 * running/approval dots, delete confirmation dialog, connection/model footer, and quick links.
 */
@Composable
fun ThreadDrawerContent(
    state: BothyState,
    onNewChat: () -> Unit,
    onSelectThread: (String) -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenUsage: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onCloseDrawer: (() -> Unit)? = null,
    workspaceHeader: (@Composable () -> Unit)? = null,
) {
    val strings = LocalAppStrings.current
    val groups = remember(state.sessions, strings.isZh) { groupThreadsByDate(state.sessions, strings) }
    var pendingDelete by remember { mutableStateOf<SessionSummaryDto?>(null) }

    Column(modifier = modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        workspaceHeader?.let {
            it()
            BothyDivider()
        }
        ThreadDrawerHeader(connected = state.connected, onNewChat = {
            onCloseDrawer?.invoke()
            onNewChat()
        })
        BothyDivider()
        ThreadListBody(
            state = state,
            groups = groups,
            onSelectThread = { id ->
                onCloseDrawer?.invoke()
                onSelectThread(id)
            },
            onRequestDelete = { pendingDelete = it },
            modifier = Modifier.weight(1f),
        )
        ThreadDrawerFooterBlock(state, onCloseDrawer, onOpenUsage, onOpenSettings)
    }

    pendingDelete?.let { target ->
        DeleteThreadConfirmDialog(
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                onDeleteThread(target.sessionId)
            },
        )
    }
}

@Composable
private fun ThreadDrawerFooterBlock(
    state: BothyState,
    onCloseDrawer: (() -> Unit)?,
    onOpenUsage: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    BothyDivider()
    ThreadConnectionModelFooter(state = state)
    BothyDivider()
    DrawerFooterActions(
        onOpenUsage = {
            onCloseDrawer?.invoke()
            onOpenUsage()
        },
        onOpenSettings = {
            onCloseDrawer?.invoke()
            onOpenSettings()
        },
    )
}

@Composable
private fun ThreadDrawerHeader(
    connected: Boolean,
    onNewChat: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 14.dp, end = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = strings.threadsTitle,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        FilledTonalButton(
            onClick = onNewChat,
            enabled = connected,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(text = strings.newChat, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun ThreadListBody(
    state: BothyState,
    groups: List<ThreadDateGroup>,
    onSelectThread: (String) -> Unit,
    onRequestDelete: (SessionSummaryDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    if (state.sessions.isEmpty()) {
        Box(modifier = modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
            Text(
                text = if (state.sessionsLoading) strings.loading else strings.noThreads,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.muted,
            )
        }
        return
    }
    LazyColumn(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
        groups.forEach { group ->
            item(key = "header:${group.key}") {
                Text(
                    text = group.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.muted,
                    modifier = Modifier.padding(start = 10.dp, top = 10.dp, end = 10.dp, bottom = 4.dp),
                )
            }
            items(items = group.threads, key = { it.sessionId }) { thread ->
                ThreadListRow(
                    thread = thread,
                    selected = thread.sessionId == state.focusedSessionId,
                    running = state.isThreadRunning(thread.sessionId),
                    hasApproval = state.threadHasPendingApproval(thread.sessionId),
                    onClick = { onSelectThread(thread.sessionId) },
                    onDeleteClick = { onRequestDelete(thread) },
                )
            }
        }
    }
}

@Composable
private fun ThreadListRow(
    thread: SessionSummaryDto,
    selected: Boolean,
    running: Boolean,
    hasApproval: Boolean,
    onClick: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(shape).clickable(onClick = onClick),
        color = if (selected) colors.accentSoft else Color.Transparent,
        shape = shape,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThreadStatusIcon(selected = selected, running = running, hasApproval = hasApproval)
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = displayThreadTitle(thread.title, strings),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                ),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDeleteClick, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = strings.delete, tint = colors.muted, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ThreadStatusIcon(
    selected: Boolean,
    running: Boolean,
    hasApproval: Boolean,
) {
    val colors = LocalBothyColors.current
    Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
        when {
            hasApproval -> Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(colors.activity),
            )
            running -> Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(colors.accent.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(colors.accent),
                )
            }
            else -> Icon(
                imageVector = Icons.Outlined.ChatBubbleOutline,
                contentDescription = null,
                tint = if (selected) colors.accent else colors.muted,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun ThreadConnectionModelFooter(state: BothyState) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val dotColor = when (state.connectionPhase) {
        ConnectionPhase.CONNECTED -> colors.success
        ConnectionPhase.CONNECTING -> colors.warning
        ConnectionPhase.DISCONNECTED, ConnectionPhase.ERROR -> colors.danger
    }
    val modelLabel = state.config.model.trim().ifEmpty { strings.notConfigured }
    val statusText = when (state.connectionPhase) {
        ConnectionPhase.CONNECTED -> state.providerLabel.ifBlank { state.serverInfo.name.ifBlank { strings.appTitle } }
        ConnectionPhase.CONNECTING -> strings.connectingServer
        ConnectionPhase.DISCONNECTED -> strings.disconnectedBanner
        ConnectionPhase.ERROR -> strings.connectionFailed
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = modelLabel,
                style = MaterialTheme.typography.labelLarge,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DrawerFooterActions(
    onOpenUsage: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        DrawerActionItem(
            icon = Icons.Rounded.BarChart,
            label = strings.settingsUsageTitle,
            onClick = onOpenUsage,
        )
        DrawerActionItem(
            icon = Icons.Outlined.Settings,
            label = strings.settings,
            onClick = onOpenSettings,
        )
    }
}

@Composable
private fun DrawerActionItem(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.muted,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(14.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DeleteThreadConfirmDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevated,
        titleContentColor = colors.text,
        textContentColor = colors.muted,
        title = { Text(text = strings.deleteThreadTitle, style = MaterialTheme.typography.titleMedium) },
        text = { Text(text = strings.deleteThreadBody, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.danger,
                    contentColor = if (colors.isDark) Color(0xFF410002) else Color.White,
                ),
            ) {
                Text(text = strings.delete)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = strings.cancel)
            }
        },
    )
}
