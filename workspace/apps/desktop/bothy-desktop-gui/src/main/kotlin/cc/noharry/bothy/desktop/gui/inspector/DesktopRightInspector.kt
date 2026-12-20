package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.refreshAcpAgents
import cc.noharry.bothy.client.state.refreshAcpRuns
import cc.noharry.bothy.client.state.refreshCheckpoints
import cc.noharry.bothy.client.state.refreshSwarmBoard
import cc.noharry.bothy.client.state.refreshSwarmStatus
import cc.noharry.bothy.client.state.refreshWorktrees
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import java.nio.file.Path
import kotlinx.coroutines.launch

/** Tabs displayed in the DSH / Codex-style Right Workbench Inspector. */
enum class InspectorTab {
    CHANGES,
    FILES,
    WORKTREES,
    CHECKPOINTS,
    SWARM,
    ACP,
}

/**
 * Right Workbench Inspector panel hosting Git Changes, Files tree/preview, Worktrees,
 * Checkpoints, and Swarm views with live count badges and refresh/close chrome.
 */
@Composable
fun DesktopRightInspector(
    workspaceRoot: Path,
    store: BothyStore,
    state: BothyState,
    gitSummary: GitWorkspaceSummary,
    activeTab: InspectorTab,
    selectedFilePath: String?,
    onSelectTab: (InspectorTab) -> Unit,
    onSelectFile: (String?) -> Unit,
    onRefreshGit: () -> Unit,
    onInsertFileMention: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var filesRefreshSignal by remember { mutableIntStateOf(0) }
    val onRefresh: () -> Unit = {
        refreshActiveInspectorTab(activeTab, store, scope, onRefreshGit) { filesRefreshSignal++ }
    }
    Column(modifier = modifier.fillMaxSize().background(LocalBothyColors.current.bg)) {
        InspectorTabStrip(activeTab, state, gitSummary, onSelectTab, onRefresh, onClose)
        BothyDivider()
        InspectorTabContent(
            workspaceRoot,
            store,
            state,
            gitSummary,
            activeTab,
            selectedFilePath,
            filesRefreshSignal,
            onSelectTab,
            onSelectFile,
            onRefreshGit,
            onInsertFileMention,
            Modifier.weight(1f),
        )
    }
}

private fun refreshActiveInspectorTab(
    activeTab: InspectorTab,
    store: BothyStore,
    scope: kotlinx.coroutines.CoroutineScope,
    onRefreshGit: () -> Unit,
    onBumpFiles: () -> Unit,
) {
    when (activeTab) {
        InspectorTab.CHANGES -> onRefreshGit()
        InspectorTab.FILES -> onBumpFiles()
        InspectorTab.WORKTREES -> scope.launch { store.refreshWorktrees() }
        InspectorTab.CHECKPOINTS -> scope.launch { store.refreshCheckpoints() }
        InspectorTab.SWARM -> scope.launch { store.refreshSwarmStatus(); store.refreshSwarmBoard() }
        InspectorTab.ACP -> scope.launch { store.refreshAcpAgents(); store.refreshAcpRuns() }
    }
}

@Composable
private fun InspectorTabStrip(
    activeTab: InspectorTab,
    state: BothyState,
    gitSummary: GitWorkspaceSummary,
    onSelectTab: (InspectorTab) -> Unit,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier.fillMaxWidth().height(40.dp).background(colors.panel).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            InspectorTab.entries.forEach { tab ->
                InspectorTabChip(
                    label = inspectorTabLabel(tab, strings.isZh),
                    selected = tab == activeTab,
                    badgeCount = tabBadgeCount(tab, state, gitSummary),
                    dotColor = inspectorTabDotColor(tab, state, colors),
                    onClick = { onSelectTab(tab) },
                )
            }
        }
        IconButton(onClick = onRefresh, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.Refresh, contentDescription = strings.refresh, tint = colors.muted, modifier = Modifier.size(16.dp))
        }
        IconButton(onClick = onClose, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = strings.close, tint = colors.muted, modifier = Modifier.size(16.dp))
        }
    }
}

private fun inspectorTabDotColor(
    tab: InspectorTab,
    state: BothyState,
    colors: cc.noharry.bothy.ui.design.BothyColors,
): Color? = when (tab) {
    InspectorTab.SWARM -> if (isSwarmActive(state.swarmStatus)) {
        if (state.swarmStatus?.stalled == true) colors.warning else colors.success
    } else null
    InspectorTab.ACP -> when {
        state.acpRuns.any { it.pendingPermission != null } -> colors.warning
        state.acpRuns.any { it.status == "RUNNING" } -> colors.success
        else -> null
    }
    else -> null
}

private fun tabBadgeCount(tab: InspectorTab, state: BothyState, gitSummary: GitWorkspaceSummary): Int = when (tab) {
    InspectorTab.CHANGES -> gitSummary.changes.size
    InspectorTab.WORKTREES -> state.worktrees.size
    InspectorTab.CHECKPOINTS -> state.checkpoints.count { !it.undone }
    InspectorTab.ACP -> state.acpRuns.count { it.status == "RUNNING" }
    else -> 0
}

@Composable
private fun InspectorTabChip(
    label: String,
    selected: Boolean,
    badgeCount: Int,
    dotColor: Color?,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val bg = if (selected) colors.elevated else Color.Transparent
    val fg = if (selected) colors.text else colors.muted
    val shape = RoundedCornerShape(7.dp)
    Surface(
        modifier = Modifier.clip(shape).clickable(onClick = onClick),
        shape = shape,
        color = bg,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (dotColor != null) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
            )
            if (badgeCount > 0) {
                Surface(shape = RoundedCornerShape(999.dp), color = if (selected) colors.accentSoft else colors.codeBg) {
                    Text(
                        text = badgeCount.toString(),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selected) colors.accent else colors.muted,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun InspectorTabContent(
    workspaceRoot: Path,
    store: BothyStore,
    state: BothyState,
    gitSummary: GitWorkspaceSummary,
    activeTab: InspectorTab,
    selectedFilePath: String?,
    filesRefreshSignal: Int,
    onSelectTab: (InspectorTab) -> Unit,
    onSelectFile: (String?) -> Unit,
    onRefreshGit: () -> Unit,
    onInsertFileMention: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (activeTab) {
        InspectorTab.CHANGES -> InspectorChangesTab(workspaceRoot, gitSummary, selectedFilePath, onSelectFile, onInsertFileMention, modifier)
        InspectorTab.FILES -> InspectorFilesTab(workspaceRoot, selectedFilePath, onSelectFile, onInsertFileMention, filesRefreshSignal, modifier)
        InspectorTab.WORKTREES -> InspectorWorktreesTab(store, state, onRefreshGit, modifier)
        InspectorTab.CHECKPOINTS -> InspectorCheckpointsTab(
            store = store,
            state = state,
            onOpenFile = { path -> onSelectFile(path); onSelectTab(InspectorTab.FILES) },
            onRefreshGit = onRefreshGit,
            modifier = modifier,
        )
        InspectorTab.SWARM -> InspectorSwarmTab(store, state, modifier)
        InspectorTab.ACP -> InspectorAcpTab(store, state, modifier)
    }
}

internal fun inspectorTabLabel(tab: InspectorTab, isZh: Boolean): String = when (tab) {
    InspectorTab.CHANGES -> if (isZh) "变更" else "Changes"
    InspectorTab.FILES -> if (isZh) "文件" else "Files"
    InspectorTab.WORKTREES -> if (isZh) "工作树" else "Worktrees"
    InspectorTab.CHECKPOINTS -> if (isZh) "检查点" else "Checkpoints"
    InspectorTab.SWARM -> if (isZh) "协作" else "Swarm"
    InspectorTab.ACP -> "ACP"
}
