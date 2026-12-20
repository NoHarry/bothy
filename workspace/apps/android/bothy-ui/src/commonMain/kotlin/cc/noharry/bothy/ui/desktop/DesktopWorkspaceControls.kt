package cc.noharry.bothy.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.bothy.client.l10n.reasoningEffortLabel
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.setApprovalMode
import cc.noharry.bothy.client.state.setReasoningEffort
import cc.noharry.bothy.client.state.undoTurn
import cc.noharry.bothy.client.protocol.TurnUndoParams
import cc.noharry.bothy.ui.design.BothyStatusPill
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * Compact Desktop workspace header for `ThreadDrawerContent(workspaceHeader = ...)`,
 * displaying workspace path, refresh action, and live worktree/swarm status pills.
 */
@Composable
fun DesktopWorkspaceHeader(
    state: BothyState,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val workspacePath = state.workspacePath?.trim()?.takeIf { it.isNotEmpty() }
        ?: state.serverCapabilities.workspaceRoot?.trim()?.takeIf { it.isNotEmpty() }
    val title = workspaceDisplayName(workspacePath).ifEmpty {
        state.serverInfo.name.ifBlank { strings.appTitle }
    }

    Column(modifier = modifier.fillMaxWidth().padding(start = 14.dp, top = 12.dp, end = 8.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Outlined.Folder, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.labelLarge, color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!workspacePath.isNullOrEmpty()) {
                    Text(text = workspacePath, style = MaterialTheme.typography.bodySmall, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = onRefresh, enabled = state.connected, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.Refresh, contentDescription = strings.refresh, tint = colors.muted, modifier = Modifier.size(17.dp))
            }
        }
        DesktopWorkspaceBadges(state = state)
    }
}

@Composable
private fun DesktopWorkspaceBadges(state: BothyState) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val worktrees = state.worktrees
    val swarm = state.swarmStatus
    if (worktrees.isEmpty() && swarm == null) return

    Row(
        modifier = Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (worktrees.isNotEmpty()) {
            val dirty = worktrees.any { it.dirty }
            val label = if (isZh) "${worktrees.size} 工作树" else "${worktrees.size} worktrees"
            BothyStatusPill(
                text = label,
                containerColor = if (dirty) colors.activitySoft else colors.accentSoft,
                contentColor = if (dirty) colors.activity else colors.accent,
                dotColor = if (dirty) colors.activity else colors.accent,
            )
        }
        if (swarm != null) {
            val count = swarm.members.size
            val label = if (isZh) "协作 $count" else "Swarm $count"
            BothyStatusPill(
                text = label,
                containerColor = if (swarm.stalled) colors.activitySoft else colors.codeBg,
                contentColor = if (swarm.stalled) colors.activity else colors.muted,
                dotColor = if (swarm.stalled) colors.activity else colors.success,
            )
        }
    }
}

/**
 * Horizontal Desktop control strip displayed above the composer with interactive selectors for
 * reasoning effort, approval mode, sandbox mode, turn undo, and workspace badge.
 * Unsupported capabilities are automatically hidden based on [BothyState.serverCapabilities].
 */
@Composable
fun DesktopControlBar(
    store: BothyStore,
    state: BothyState,
    modifier: Modifier = Modifier,
) {
    val visibility = remember(state) { computeDesktopControlVisibility(state) }
    if (!visibility.hasAnyControl) return
    val scope = rememberCoroutineScope()

    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (visibility.showReasoningEffort) {
            ReasoningEffortPill(current = state.reasoningEffort, enabled = !state.isRunning) { effort ->
                scope.launch { store.setReasoningEffort(effort) }
            }
        }
        if (visibility.showApprovalMode) {
            ApprovalModePill(current = state.approvalMode) { mode ->
                scope.launch { store.setApprovalMode(mode) }
            }
        }
        if (visibility.showSandboxMode) {
            SandboxPolicyBadge(mode = visibility.enforcedSandboxMode)
        }
        if (visibility.showUndoTurn) {
            UndoTurnControlPill(store = store, sessionId = state.focusedSessionId, enabled = visibility.canUndoTurn)
        }
        visibility.workspacePath?.let { path -> WorkspacePathPill(name = workspaceDisplayName(path)) }
    }
}

@Composable
private fun UndoTurnControlPill(
    store: BothyStore,
    sessionId: String,
    enabled: Boolean,
) {
    val scope = rememberCoroutineScope()
    val strings = LocalAppStrings.current
    var undoing by remember(sessionId) { mutableStateOf(false) }

    ControlActionPill(
        icon = Icons.AutoMirrored.Rounded.Undo,
        label = if (strings.isZh) "撤销上轮" else "Undo turn",
        enabled = enabled && !undoing,
        onClick = {
            if (undoing) return@ControlActionPill
            undoing = true
            scope.launch {
                val res = store.undoTurn(TurnUndoParams(sessionId = sessionId))
                if (res?.ok == true) store.refreshActiveThread()
                undoing = false
            }
        },
    )
}

@Composable
private fun ReasoningEffortPill(
    current: String?,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
) {
    val strings = LocalAppStrings.current
    ControlMenuPill(
        icon = Icons.Rounded.Psychology,
        label = strings.reasoningEffortLabel(current),
        enabled = enabled,
        options = DESKTOP_REASONING_EFFORT_OPTIONS,
        optionLabel = { strings.reasoningEffortLabel(it) },
        onSelect = onSelect,
    )
}

@Composable
private fun ApprovalModePill(
    current: ApprovalMode,
    onSelect: (ApprovalMode) -> Unit,
) {
    val strings = LocalAppStrings.current
    val colors = LocalBothyColors.current
    val accent = if (current == ApprovalMode.APPROVE_ALL) colors.warning else colors.muted
    ControlMenuPill(
        icon = Icons.Rounded.VerifiedUser,
        label = approvalModeShortLabel(current, strings),
        enabled = true,
        options = ApprovalMode.entries,
        optionLabel = { approvalModeShortLabel(it, strings) },
        tint = accent,
        onSelect = onSelect,
    )
}

@Composable
private fun SandboxPolicyBadge(mode: SandboxMode) {
    var showInfo by remember { mutableStateOf(false) }
    val strings = LocalAppStrings.current
    val colors = LocalBothyColors.current
    val tint = if (mode == SandboxMode.OFF) colors.warning else colors.muted
    val shape = RoundedCornerShape(999.dp)
    val prefix = if (strings.isZh) "沙箱" else "Sandbox"
    val label = "$prefix: ${sandboxModeShortLabel(mode, strings)}"

    Box {
        Surface(
            modifier = Modifier.clip(shape).clickable { showInfo = true },
            shape = shape,
            color = colors.codeBg,
            border = BorderStroke(1.dp, colors.borderSubtle),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Security, contentDescription = null, tint = tint, modifier = Modifier.size(13.dp))
                Spacer(modifier = Modifier.width(5.dp))
                Text(text = label, style = MaterialTheme.typography.labelSmall, color = colors.muted, maxLines = 1)
            }
        }
        DropdownMenu(expanded = showInfo, onDismissRequest = { showInfo = false }) {
            Text(
                text = sandboxStartupPolicyNotice(mode, strings),
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                modifier = Modifier.widthIn(max = 260.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun <T> ControlMenuPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    options: List<T>,
    optionLabel: (T) -> String,
    tint: Color = LocalBothyColors.current.muted,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = LocalBothyColors.current
    Box {
        ControlPillSurface(enabled = enabled, onClick = { if (enabled) expanded = true }) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(5.dp))
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = colors.text, maxLines = 1)
            Spacer(modifier = Modifier.width(2.dp))
            Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.dp))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(optionLabel(option), style = MaterialTheme.typography.bodySmall) },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
private fun ControlActionPill(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val fg = if (enabled) colors.text else colors.tertiary
    ControlPillSurface(enabled = enabled, onClick = onClick) {
        Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
        Spacer(modifier = Modifier.width(5.dp))
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1)
    }
}

@Composable
private fun WorkspacePathPill(name: String) {
    val colors = LocalBothyColors.current
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = colors.codeBg,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.AccountTree, contentDescription = null, tint = colors.muted, modifier = Modifier.size(13.dp))
            Spacer(modifier = Modifier.width(5.dp))
            Text(text = name, style = MaterialTheme.typography.labelSmall, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ControlPillSurface(
    enabled: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(999.dp)
    Surface(
        modifier = Modifier.clip(shape).clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = colors.panel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}
