package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.desktop.workspaceDisplayName
import cc.noharry.bothy.ui.threads.displayThreadTitle
import kotlinx.coroutines.delay

/** Callbacks for [DesktopLeftSidebar] navigation, project, thread, and Settings actions. */
data class DesktopSidebarCallbacks(
    val onNewThread: () -> Unit,
    val onOpenChanges: () -> Unit = {},
    val onOpenToolsSettings: () -> Unit = {},
    val onAddWorkspace: () -> Unit,
    val onSwitchWorkspace: (String) -> Unit,
    val onRemoveWorkspace: (String) -> Unit,
    val onSelectThread: (String) -> Unit,
    val onTogglePin: (String) -> Unit,
    val onRenameThread: (String, String) -> Unit,
    val onForkThread: (String) -> Unit,
    val onDeleteThread: (String) -> Unit,
    val onOpenSettings: () -> Unit,
    val onSearchOlderSessions: () -> Unit = {},
    val onLoadMoreSessions: () -> Unit = {},
)

private data class SidebarTreeViewState(
    val partition: SidebarWorkspacePartition,
    val pinnedSessionIds: Set<String>,
    val visibleThreads: SidebarVisibleThreads,
    val showAllThreads: Boolean,
    val activeProjectExpanded: Boolean,
    val searchQuery: String,
    val changedFilesCount: Int,
) {
    val totalFilteredCount: Int get() = visibleThreads.threads.size + visibleThreads.hiddenCount
}

private data class SidebarTreeActions(
    val onToggleProjectExpanded: () -> Unit,
    val onToggleShowAllThreads: () -> Unit,
    val onRequestRename: (SessionSummaryDto) -> Unit,
    val onRequestDelete: (SessionSummaryDto) -> Unit,
)

/**
 * Ultra-clean, borderless Antigravity / Codex-style desktop left sidebar:
 * quiet `Bothy` header with collapsible search toggle, flat primary nav rows,
 * unified `Projects` tree with threads indented directly under the active project
 * (icon-less rows, compact relative age or status dot, `Show more` toggle),
 * native desktop scrollbar, and the single Settings entry at bottom-left.
 */
@Composable
fun DesktopLeftSidebar(
    state: BothyState,
    workspaces: List<String>,
    activeWorkspacePath: String,
    pinnedSessionIds: Set<String>,
    changedFilesCount: Int,
    transportKind: TransportKind,
    callbacks: DesktopSidebarCallbacks,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showAllThreads by remember { mutableStateOf(false) }
    var activeProjectExpanded by remember { mutableStateOf(true) }
    var pendingRename by remember { mutableStateOf<SessionSummaryDto?>(null) }
    var pendingDelete by remember { mutableStateOf<SessionSummaryDto?>(null) }
    val partition = remember(workspaces, activeWorkspacePath) { partitionSidebarWorkspaces(workspaces, activeWorkspacePath) }
    val visibleThreads = remember(state.sessions, pinnedSessionIds, searchQuery, strings.isZh, showAllThreads) {
        buildSidebarFlatThreads(state.sessions, pinnedSessionIds, searchQuery, strings, expanded = showAllThreads)
    }
    val treeState = SidebarTreeViewState(
        partition, pinnedSessionIds, visibleThreads, showAllThreads, activeProjectExpanded, searchQuery, changedFilesCount,
    )
    val treeActions = SidebarTreeActions(
        onToggleProjectExpanded = { activeProjectExpanded = !activeProjectExpanded },
        onToggleShowAllThreads = { showAllThreads = !showAllThreads },
        onRequestRename = { pendingRename = it },
        onRequestDelete = { pendingDelete = it },
    )
    LaunchedEffect(searchQuery, state.connected, state.hasMoreSessions) {
        if (shouldFetchMoreSessionsForSearch(searchQuery, state.connected, state.hasMoreSessions, state.sessionsLoading)) {
            delay(120L)
            callbacks.onSearchOlderSessions()
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.panel)) {
        SidebarBrandHeader(searchOpen) { searchOpen = !searchOpen; if (!searchOpen) searchQuery = "" }
        if (searchOpen) SidebarSearchField(searchQuery, { searchQuery = it }, { searchOpen = false; searchQuery = "" })
        SidebarScrollableBody(state, treeState, callbacks, treeActions, Modifier.weight(1f))
        SidebarSettingsFooter(state.connectionPhase, transportKind, callbacks.onOpenSettings)
    }
    SidebarModalDialogs(pendingRename, pendingDelete, { pendingRename = null }, { t, title ->
        pendingRename = null; callbacks.onRenameThread(t.sessionId, title)
    }, { pendingDelete = null }, { t ->
        pendingDelete = null; callbacks.onDeleteThread(t.sessionId)
    })
}

private fun sidebarSelectedFill(colors: BothyColors): Color =
    if (colors.isDark) colors.elevated else colors.borderSubtle.copy(alpha = 0.80f)

private fun sidebarHoverFill(colors: BothyColors): Color =
    if (colors.isDark) colors.elevated.copy(alpha = 0.55f) else colors.borderSubtle.copy(alpha = 0.45f)

@Composable
private fun SidebarBrandHeader(
    searchOpen: Boolean,
    onToggleSearch: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val buttonBg = when {
        searchOpen -> sidebarSelectedFill(colors)
        hovered -> sidebarHoverFill(colors)
        else -> Color.Transparent
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 10.dp, top = 10.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = strings.appTitle,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(RoundedCornerShape(6.dp))
                .hoverable(interaction)
                .background(buttonBg)
                .clickable(onClick = onToggleSearch),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = if (strings.isZh) "搜索对话" else "Search threads",
                tint = if (searchOpen || hovered) colors.text else colors.muted,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun SidebarSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val fieldState = rememberTextFieldState(initialText = query)
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { next -> onQueryChange(next) }
    }

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.bg,
        border = BorderStroke(1.dp, colors.borderSubtle),
        modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 6.dp).height(30.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(14.dp))
            SidebarSearchTextInput(fieldState, focusRequester, onClose, Modifier.weight(1f))
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = strings.close,
                tint = colors.muted,
                modifier = Modifier.size(14.dp).clickable {
                    if (fieldState.text.isNotEmpty()) fieldState.clearText() else onClose()
                },
            )
        }
    }
}

@Composable
private fun SidebarSearchTextInput(
    fieldState: androidx.compose.foundation.text.input.TextFieldState,
    focusRequester: FocusRequester,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Box(modifier = modifier, contentAlignment = Alignment.CenterStart) {
        if (fieldState.text.isEmpty()) {
            Text(
                text = if (strings.isZh) "筛选对话…" else "Filter threads…",
                style = MaterialTheme.typography.bodySmall,
                color = colors.tertiary,
                maxLines = 1,
            )
        }
        BasicTextField(
            state = fieldState,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.text),
            cursorBrush = SolidColor(colors.accent),
            modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onClose(); true
                } else {
                    false
                }
            },
        )
    }
}

@Composable
private fun SidebarScrollableBody(
    state: BothyState,
    tree: SidebarTreeViewState,
    callbacks: DesktopSidebarCallbacks,
    actions: SidebarTreeActions,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val listState = rememberLazyListState()

    Box(modifier = modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().padding(end = 6.dp),
            contentPadding = PaddingValues(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 12.dp),
        ) {
            sidebarPrimaryNavItems(state.connected, tree.changedFilesCount, isZh, callbacks)
            item(key = "nav-projects-gap") { Spacer(modifier = Modifier.height(14.dp)) }
            projectsTreeItems(state, tree, isZh, callbacks, actions)
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            style = desktopScrollbarStyle(colors),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp, horizontal = 2.dp),
        )
    }
}

private fun LazyListScope.sidebarPrimaryNavItems(
    connected: Boolean,
    @Suppress("UNUSED_PARAMETER") changedFilesCount: Int,
    isZh: Boolean,
    callbacks: DesktopSidebarCallbacks,
) {
    item(key = "nav:new-chat") {
        SidebarFlatNavRow(
            icon = Icons.Outlined.EditNote,
            label = if (isZh) "新对话" else "New Conversation",
            enabled = connected,
            trailingHint = null,
            onClick = callbacks.onNewThread,
        )
    }
    item(key = "nav:tools") {
        SidebarFlatNavRow(
            icon = Icons.Outlined.Extension,
            label = if (isZh) "工具与插件" else "Tools & Plugins",
            enabled = true,
            trailingHint = null,
            onClick = callbacks.onOpenToolsSettings,
        )
    }
}

@Composable
private fun SidebarFlatNavRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    trailingHint: String?,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(7.dp)
    val contentAlpha = if (enabled) 1f else 0.45f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
            .clip(shape)
            .hoverable(interaction)
            .background(if (hovered && enabled) sidebarHoverFill(colors) else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.muted.copy(alpha = contentAlpha), modifier = Modifier.size(15.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Normal),
            color = colors.text.copy(alpha = contentAlpha),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!trailingHint.isNullOrEmpty()) {
            Text(
                text = trailingHint,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                color = colors.tertiary,
            )
        }
    }
}

private fun LazyListScope.projectsTreeItems(
    state: BothyState,
    tree: SidebarTreeViewState,
    isZh: Boolean,
    callbacks: DesktopSidebarCallbacks,
    actions: SidebarTreeActions,
) {
    item(key = "projects-header") {
        SidebarSectionTitleRow(
            title = if (isZh) "项目" else "Projects",
            onTrailingAdd = callbacks.onAddWorkspace,
            addContentDescription = if (isZh) "添加项目目录" else "Add project folder",
        )
    }
    if (tree.partition.activeWorkspace.isNotEmpty()) {
        item(key = "ws-active:${tree.partition.activeWorkspace}") {
            ActiveProjectRow(tree.partition.activeWorkspace, state.connected, actions.onToggleProjectExpanded, callbacks.onNewThread)
        }
    }
    if (tree.activeProjectExpanded) {
        activeProjectThreadItems(state, tree, isZh, callbacks, actions)
    }
    if (tree.partition.otherWorkspaces.isNotEmpty()) {
        item(key = "ws-others-gap") { Spacer(modifier = Modifier.height(6.dp)) }
        items(items = tree.partition.otherWorkspaces, key = { "ws:$it" }) { workspacePath ->
            InactiveProjectRow(
                path = workspacePath,
                onSelect = { callbacks.onSwitchWorkspace(workspacePath) },
                onRemove = { callbacks.onRemoveWorkspace(workspacePath) },
            )
        }
    }
}

private fun LazyListScope.activeProjectThreadItems(
    state: BothyState,
    tree: SidebarTreeViewState,
    isZh: Boolean,
    callbacks: DesktopSidebarCallbacks,
    actions: SidebarTreeActions,
) {
    if (tree.visibleThreads.isEmpty) {
        item(key = "threads-empty") {
            SidebarEmptyThreadsPlaceholder(loading = state.sessionsLoading, hasFilter = tree.searchQuery.isNotBlank())
        }
        return
    }
    items(items = tree.visibleThreads.threads, key = { "thread:${it.sessionId}" }) { thread ->
        DesktopThreadRow(
            thread = thread,
            selected = thread.sessionId == state.focusedSessionId,
            pinned = thread.sessionId in tree.pinnedSessionIds,
            running = state.isThreadRunning(thread.sessionId),
            hasApproval = state.threadHasPendingApproval(thread.sessionId),
            onSelect = { callbacks.onSelectThread(thread.sessionId) },
            onTogglePin = { callbacks.onTogglePin(thread.sessionId) },
            onRename = { actions.onRequestRename(thread) },
            onFork = { callbacks.onForkThread(thread.sessionId) },
            onDelete = { actions.onRequestDelete(thread) },
        )
    }
    val canToggleMore = tree.searchQuery.isBlank() &&
        (tree.visibleThreads.hiddenCount > 0 || (tree.showAllThreads && tree.totalFilteredCount > DEFAULT_SIDEBAR_VISIBLE_THREADS))
    if (canToggleMore) {
        item(key = "threads-toggle-more") {
            SidebarShowMoreThreadsRow(expanded = tree.showAllThreads, isZh = isZh, onClick = actions.onToggleShowAllThreads)
        }
    }
    if (tree.searchQuery.isBlank() && tree.showAllThreads && state.hasMoreSessions && !state.sessionsLoading) {
        item(key = "threads-load-older-pages") {
            SidebarLoadMorePagesRow(isZh = isZh, onClick = callbacks.onLoadMoreSessions)
        }
    }
    if (tree.searchQuery.isNotBlank() && state.sessionsLoading) {
        item(key = "threads-searching-more") {
            SidebarEmptyThreadsPlaceholder(loading = true, hasFilter = true)
        }
    }
}

@Composable
private fun SidebarSectionTitleRow(
    title: String,
    onTrailingAdd: () -> Unit,
    addContentDescription: String,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 2.dp, top = 2.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = colors.tertiary,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .hoverable(interaction)
                .background(if (hovered) sidebarHoverFill(colors) else Color.Transparent)
                .clickable(onClick = onTrailingAdd),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = addContentDescription,
                tint = if (hovered) colors.text else colors.tertiary,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

@Composable
private fun ActiveProjectRow(
    path: String,
    connected: Boolean,
    onToggleExpand: () -> Unit,
    onQuickNewThread: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val folderName = workspaceDisplayName(path).ifEmpty { path }
    val shape = RoundedCornerShape(8.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
            .clip(shape)
            .hoverable(interaction)
            .background(if (hovered) sidebarHoverFill(colors) else Color.Transparent)
            .clickable(onClick = onToggleExpand)
            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.5.dp))
        Text(
            text = folderName,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (hovered && connected) {
            Box(
                modifier = Modifier.size(20.dp).clip(RoundedCornerShape(5.dp)).clickable(onClick = onQuickNewThread),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = strings.newChat, tint = colors.muted, modifier = Modifier.size(14.dp))
            }
        }
    }
}

@Composable
private fun InactiveProjectRow(
    path: String,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val folderName = workspaceDisplayName(path).ifEmpty { path }
    val shape = RoundedCornerShape(8.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
            .clip(shape)
            .hoverable(interaction)
            .background(if (hovered) sidebarHoverFill(colors) else Color.Transparent)
            .clickable(onClick = onSelect)
            .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(Icons.Outlined.Folder, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.5.dp))
        Text(
            text = folderName,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Normal),
            color = if (hovered) colors.text else colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (hovered) {
            Box(
                modifier = Modifier.size(20.dp).clip(RoundedCornerShape(5.dp)).clickable(onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Close, contentDescription = strings.delete, tint = colors.tertiary, modifier = Modifier.size(13.dp))
            }
        }
    }
}

@Composable
private fun DesktopThreadRow(
    thread: SessionSummaryDto,
    selected: Boolean,
    pinned: Boolean,
    running: Boolean,
    hasApproval: Boolean,
    onSelect: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onFork: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var menuExpanded by remember { mutableStateOf(false) }
    val rowBg = when {
        selected -> sidebarSelectedFill(colors)
        hovered || menuExpanded -> sidebarHoverFill(colors)
        else -> Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 1.dp, bottom = 1.dp)
            .clip(RoundedCornerShape(7.dp))
            .hoverable(interaction)
            .background(rowBg)
            .clickable(onClick = onSelect)
            .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        ThreadRowTitle(title = thread.title, selected = selected, pinned = pinned, modifier = Modifier.weight(1f))
        ThreadRowTrailingSlot(
            hovered || menuExpanded, menuExpanded, pinned, running, hasApproval,
            thread.updatedAtEpochMillis, { menuExpanded = it }, onTogglePin, onRename, onFork, onDelete,
        )
    }
}

@Composable
private fun ThreadRowTitle(
    title: String?,
    selected: Boolean,
    pinned: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (pinned) {
            Icon(Icons.Rounded.PushPin, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(11.dp))
        }
        Text(
            text = displayThreadTitle(title, strings),
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = if (selected) colors.text else colors.inkSoft,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ThreadRowTrailingSlot(
    showMenuTrigger: Boolean,
    menuExpanded: Boolean,
    pinned: Boolean,
    running: Boolean,
    hasApproval: Boolean,
    updatedAtMillis: Long,
    onMenuExpandedChange: (Boolean) -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onFork: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Box(contentAlignment = Alignment.CenterEnd) {
        if (showMenuTrigger) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .clickable { onMenuExpandedChange(true) },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.MoreHoriz, contentDescription = null, tint = colors.muted, modifier = Modifier.size(15.dp))
            }
        } else {
            ThreadQuietStatusIndicator(running = running, hasApproval = hasApproval, updatedAtMillis = updatedAtMillis)
        }
        ThreadOverflowMenu(
            expanded = menuExpanded,
            pinned = pinned,
            onDismiss = { onMenuExpandedChange(false) },
            onTogglePin = { onMenuExpandedChange(false); onTogglePin() },
            onRename = { onMenuExpandedChange(false); onRename() },
            onFork = { onMenuExpandedChange(false); onFork() },
            onDelete = { onMenuExpandedChange(false); onDelete() },
        )
    }
}

@Composable
private fun ThreadQuietStatusIndicator(
    running: Boolean,
    hasApproval: Boolean,
    updatedAtMillis: Long,
) {
    val colors = LocalBothyColors.current
    when {
        hasApproval -> Box(modifier = Modifier.padding(end = 3.dp).size(6.dp).clip(CircleShape).background(colors.warning))
        running -> Box(modifier = Modifier.padding(end = 3.dp).size(6.dp).clip(CircleShape).background(colors.accent))
        else -> {
            val age = formatCompactRelativeTime(updatedAtMillis)
            if (age.isNotEmpty()) {
                Text(
                    text = age,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = colors.tertiary,
                )
            }
        }
    }
}

@Composable
private fun SidebarShowMoreThreadsRow(
    expanded: Boolean,
    isZh: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val label = when {
        expanded && isZh -> "收起"
        expanded -> "Show less"
        isZh -> "展开显示"
        else -> "Show more"
    }
    Text(
        text = label,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
        color = if (hovered) colors.muted else colors.tertiary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, top = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .hoverable(interaction)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun SidebarLoadMorePagesRow(isZh: Boolean, onClick: () -> Unit) {
    val colors = LocalBothyColors.current
    Text(
        text = if (isZh) "加载更早对话…" else "Load older threads…",
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
        color = colors.accent,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, top = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun ThreadOverflowMenu(
    expanded: Boolean,
    pinned: Boolean,
    onDismiss: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onFork: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val pinLabel = when {
        pinned && strings.isZh -> "取消置顶"
        pinned -> "Unpin"
        strings.isZh -> "置顶"
        else -> "Pin"
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, containerColor = colors.elevated) {
        DropdownMenuItem(
            text = { Text(pinLabel, style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null, modifier = Modifier.size(16.dp)) },
            onClick = onTogglePin,
        )
        DropdownMenuItem(
            text = { Text(if (strings.isZh) "重命名" else "Rename", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(16.dp)) },
            onClick = onRename,
        )
        DropdownMenuItem(
            text = { Text(if (strings.isZh) "分支对话" else "Fork", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.CallSplit, contentDescription = null, modifier = Modifier.size(16.dp)) },
            onClick = onFork,
        )
        DropdownMenuItem(
            text = { Text(strings.delete, style = MaterialTheme.typography.bodySmall, color = colors.danger) },
            leadingIcon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null, tint = colors.danger, modifier = Modifier.size(16.dp)) },
            onClick = onDelete,
        )
    }
}

@Composable
private fun SidebarEmptyThreadsPlaceholder(loading: Boolean, hasFilter: Boolean) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val text = when {
        loading -> strings.loading
        hasFilter -> if (strings.isZh) "没有匹配的对话" else "No matching threads"
        else -> strings.noThreads
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
        color = colors.tertiary,
        modifier = Modifier.fillMaxWidth().padding(start = 26.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
    )
}

@Composable
private fun SidebarSettingsFooter(
    connectionPhase: ConnectionPhase,
    transportKind: TransportKind,
    onOpenSettings: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val dotColor = when (connectionPhase) {
        ConnectionPhase.CONNECTED -> colors.success
        ConnectionPhase.CONNECTING -> colors.warning
        ConnectionPhase.DISCONNECTED, ConnectionPhase.ERROR -> colors.danger
    }
    val statusShort = formatSidebarFooterStatus(connectionPhase, transportKind, strings)

    Column(modifier = Modifier.fillMaxWidth()) {
        BothyDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(8.dp))
                .hoverable(interaction)
                .background(if (hovered) sidebarHoverFill(colors) else Color.Transparent)
                .clickable(onClick = onOpenSettings)
                .padding(horizontal = 8.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.Settings, contentDescription = null, tint = colors.muted, modifier = Modifier.size(16.dp))
            Text(
                text = strings.settings,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium),
                color = colors.text,
                modifier = Modifier.weight(1f),
            )
            Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
            Text(text = statusShort, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp), color = colors.tertiary)
            Text(
                text = shortcutHint(","),
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontFamily = FontFamily.Monospace),
                color = colors.tertiary,
            )
        }
    }
}

@Composable
private fun SidebarModalDialogs(
    pendingRename: SessionSummaryDto?,
    pendingDelete: SessionSummaryDto?,
    onDismissRename: () -> Unit,
    onConfirmRename: (SessionSummaryDto, String) -> Unit,
    onDismissDelete: () -> Unit,
    onConfirmDelete: (SessionSummaryDto) -> Unit,
) {
    val strings = LocalAppStrings.current
    pendingRename?.let { target ->
        RenameThreadDialog(
            initialTitle = displayThreadTitle(target.title, strings),
            onDismiss = onDismissRename,
            onConfirm = { newTitle -> onConfirmRename(target, newTitle) },
        )
    }
    pendingDelete?.let { target ->
        SidebarDeleteConfirmDialog(
            onDismiss = onDismissDelete,
            onConfirm = { onConfirmDelete(target) },
        )
    }
}

@Composable
private fun SidebarDeleteConfirmDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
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
            TextButton(onClick = onDismiss) { Text(text = strings.cancel) }
        },
    )
}
