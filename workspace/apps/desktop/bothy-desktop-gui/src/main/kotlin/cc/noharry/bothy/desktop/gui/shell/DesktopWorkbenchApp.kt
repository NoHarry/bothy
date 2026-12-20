package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.protocol.TurnUndoParams
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.forkThread
import cc.noharry.bothy.client.state.loadMoreSessions
import cc.noharry.bothy.client.state.loadSessionsForSearch
import cc.noharry.bothy.client.state.refreshAcpAgents
import cc.noharry.bothy.client.state.refreshAcpRuns
import cc.noharry.bothy.client.state.refreshCheckpoints
import cc.noharry.bothy.client.state.refreshSwarmBoard
import cc.noharry.bothy.client.state.refreshSwarmStatus
import cc.noharry.bothy.client.state.refreshWorkspaceStatus
import cc.noharry.bothy.client.state.refreshWorktrees
import cc.noharry.bothy.client.state.renameThread
import cc.noharry.bothy.client.state.reopenApprovalModal
import cc.noharry.bothy.client.state.reopenInteractionModal
import cc.noharry.bothy.client.state.respondInteraction
import cc.noharry.bothy.client.state.setPlanMode
import cc.noharry.bothy.client.state.undoTurn
import cc.noharry.bothy.desktop.gui.conversation.DesktopConversationPane
import cc.noharry.bothy.desktop.gui.inspector.DesktopRightInspector
import cc.noharry.bothy.desktop.gui.inspector.GitWorkspaceSummary
import cc.noharry.bothy.desktop.gui.inspector.InspectorTab
import cc.noharry.bothy.desktop.gui.inspector.pickWorkspaceDirectoryNativeAsync
import cc.noharry.bothy.desktop.gui.inspector.readGitSummary
import cc.noharry.bothy.desktop.gui.inspector.searchWorkspaceFiles
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.ui.design.BothyTheme
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.desktop.workspaceDisplayName
import cc.noharry.bothy.ui.interactions.ElicitationModalSheet
import cc.noharry.bothy.ui.platform.systemIsZhLocale
import cc.noharry.bothy.ui.settings.SettingsRoute
import cc.noharry.bothy.ui.threads.displayThreadTitle
import java.nio.file.Path
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Mutable Compose UI state holder for [DesktopWorkbenchApp]. */
internal class DesktopWorkbenchUiState {
    var splitLayout by mutableStateOf(SplitLayoutState())
    var activeInspectorTab by mutableStateOf(InspectorTab.CHANGES)
    var selectedInspectorFile by mutableStateOf<String?>(null)
    var pendingInsertText by mutableStateOf<String?>(null)
    var discoveredSkills by mutableStateOf<List<DesktopSkillItemDto>>(emptyList())
    var gitSummary by mutableStateOf(GitWorkspaceSummary(isGitRepo = false, branch = ""))
    var settingsRoute by mutableStateOf<SettingsRoute?>(null)
    var commandPaletteOpen by mutableStateOf(false)
    var elicitationModalOpen by mutableStateOf(false)
    var fontScaleFactor by mutableStateOf(1.0f)

    fun adjustFontScale(delta: Float) {
        fontScaleFactor = ((fontScaleFactor + delta) * 20f).roundToInt().coerceIn(17, 25) / 20f
    }

    fun resetFontScale() {
        fontScaleFactor = 1.0f
    }

    fun toggleLeftSidebar() {
        splitLayout = splitLayout.copy(leftOpen = !splitLayout.leftOpen)
    }

    fun toggleRightInspector() {
        splitLayout = splitLayout.copy(rightOpen = !splitLayout.rightOpen)
    }

    fun openInspectorTab(tab: InspectorTab, filePath: String? = null) {
        activeInspectorTab = tab
        if (filePath != null) selectedInspectorFile = filePath
        splitLayout = splitLayout.copy(rightOpen = true)
    }

    fun openSettings(route: SettingsRoute = SettingsRoute.Home) {
        commandPaletteOpen = false
        settingsRoute = route
    }

    fun toggleCommandPalette() {
        settingsRoute = null
        commandPaletteOpen = !commandPaletteOpen
    }
}

/**
 * Complete DSH / Codex-style 3-column resizable desktop workbench application shell:
 * Top Chrome + Resizable Split Frame (Left Sidebar | Center Conversation | Right Inspector)
 * + Settings Modal overlay + Command Palette (`⌘K`) + Elicitation modal + Git auto-refresh.
 */
@Composable
fun DesktopWorkbenchApp(
    store: BothyStore,
    preferences: AppPreferences,
    workspaceRoot: Path,
    onSwitchWorkspace: (Path) -> Unit,
    shortcutBridge: WorkbenchShortcutBridge? = null,
    onLoadSkills: suspend (refresh: Boolean) -> List<DesktopSkillItemDto> = { emptyList() },
    onPickWorkspaceDirectory: (suspend (Path) -> Path?)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val prefs by preferences.state.collectAsState()
    val strings = remember(prefs.language) { AppStrings.forLanguage(prefs.language, systemIsZhLocale()) }
    val ui = remember { DesktopWorkbenchUiState() }
    val scope = rememberCoroutineScope()
    val refreshGit: () -> Unit = {
        scope.launch { ui.gitSummary = withContext(Dispatchers.IO) { readGitSummary(workspaceRoot) } }
    }
    val refreshSkills: (Boolean) -> Unit = { refresh ->
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { onLoadSkills(refresh) } }
                .onSuccess { ui.discoveredSkills = it }
        }
    }
    val openFolderPicker: () -> Unit = {
        scope.launch {
            val title = if (strings.isZh) "选择工作区目录" else "Select Workspace Folder"
            val picked = onPickWorkspaceDirectory?.invoke(workspaceRoot)
                ?: pickWorkspaceDirectoryNativeAsync(workspaceRoot, title)
            if (picked != null) {
                preferences.addWorkspace(picked.toString())
                onSwitchWorkspace(picked)
            }
        }
    }

    WorkbenchLifecycleEffects(store, prefs.transportKind, prefs.tcpHost, prefs.tcpPort, workspaceRoot, state, ui, refreshGit, refreshSkills)
    WorkbenchShortcutBinding(shortcutBridge, store, state, ui, scope)

    DesktopScaledThemeHost(prefs.themeMode, strings, ui.fontScaleFactor, modifier) {
        WorkbenchScaffoldBox(
            store, preferences, state, workspaceRoot, ui, strings, scope, refreshGit, refreshSkills, openFolderPicker, onSwitchWorkspace,
        )
    }
}

@Composable
private fun DesktopScaledThemeHost(
    themeMode: cc.noharry.bothy.client.state.AppThemeMode,
    strings: AppStrings,
    fontScaleFactor: Float,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    val baseDensity = LocalDensity.current
    val scaledDensity = remember(baseDensity, fontScaleFactor) {
        Density(density = baseDensity.density, fontScale = baseDensity.fontScale * fontScaleFactor)
    }
    CompositionLocalProvider(LocalDensity provides scaledDensity) {
        BothyTheme(themeMode = themeMode, strings = strings, compactDesktop = true) {
            Surface(modifier = modifier.fillMaxSize(), color = LocalBothyColors.current.bg, content = content)
        }
    }
}

@Composable
private fun WorkbenchLifecycleEffects(
    store: BothyStore,
    transportKind: cc.noharry.bothy.client.state.TransportKind,
    tcpHost: String,
    tcpPort: Int,
    workspaceRoot: Path,
    state: BothyState,
    ui: DesktopWorkbenchUiState,
    refreshGit: () -> Unit,
    refreshSkills: (Boolean) -> Unit,
) {
    DesktopTransportReconnectEffect(store, transportKind, tcpHost, tcpPort)
    LaunchedEffect(workspaceRoot, store) {
        ui.selectedInspectorFile = null
        refreshGit()
        refreshSkills(false)
        refreshServerWorkspaceMetadata(store)
    }
    LaunchedEffect(state.focusedSessionId, state.connected) {
        if (state.connected && state.focusedSessionId.isNotEmpty()) {
            refreshSkills(false)
            store.refreshCheckpoints()
            store.refreshSwarmStatus()
            store.refreshSwarmBoard()
        }
    }
    var wasRunning by remember(store) { mutableStateOf(state.isRunning) }
    LaunchedEffect(state.isRunning) {
        if (shouldRefreshGitAfterRun(wasRunning, state.isRunning)) {
            refreshGit()
            refreshServerWorkspaceMetadata(store)
        }
        wasRunning = state.isRunning
    }
    LaunchedEffect(state.pendingInteractions.isEmpty()) {
        if (state.pendingInteractions.isEmpty()) ui.elicitationModalOpen = false
    }
}

private suspend fun refreshServerWorkspaceMetadata(store: BothyStore) {
    store.refreshWorkspaceStatus()
    store.refreshWorktrees()
    store.refreshCheckpoints()
    store.refreshSwarmStatus()
    store.refreshSwarmBoard()
}

@Composable
private fun DesktopTransportReconnectEffect(
    store: BothyStore,
    kind: cc.noharry.bothy.client.state.TransportKind,
    host: String,
    port: Int,
) {
    val currentKey = DesktopTransportKey(kind, host, port)
    var appliedKey by remember(store) { mutableStateOf<DesktopTransportKey?>(currentKey) }
    LaunchedEffect(currentKey) {
        if (shouldReconnectDesktopTransport(appliedKey, currentKey)) {
            appliedKey = currentKey
            store.connect()
        } else if (appliedKey == null) {
            appliedKey = currentKey
        }
    }
}

@Composable
private fun WorkbenchShortcutBinding(
    bridge: WorkbenchShortcutBridge?,
    store: BothyStore,
    state: BothyState,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
) {
    if (bridge == null) return
    DisposableEffect(bridge, store, state.isRunning, state.connected) {
        bridge.handler = { action -> handleWorkbenchShortcut(action, store, state, ui, scope) }
        onDispose { bridge.handler = null }
    }
}

private fun handleWorkbenchShortcut(
    action: WorkbenchShortcutAction,
    store: BothyStore,
    state: BothyState,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
): Boolean = when (action) {
    WorkbenchShortcutAction.NEW_THREAD -> {
        if (state.connected) scope.launch { store.startNewThread() }
        true
    }
    WorkbenchShortcutAction.TOGGLE_LEFT_SIDEBAR -> { ui.toggleLeftSidebar(); true }
    WorkbenchShortcutAction.TOGGLE_RIGHT_INSPECTOR -> { ui.toggleRightInspector(); true }
    WorkbenchShortcutAction.OPEN_SETTINGS -> {
        if (ui.settingsRoute != null) ui.settingsRoute = null else ui.openSettings(SettingsRoute.Home)
        true
    }
    WorkbenchShortcutAction.OPEN_COMMAND_PALETTE -> { ui.toggleCommandPalette(); true }
    WorkbenchShortcutAction.ZOOM_IN -> { ui.adjustFontScale(0.05f); true }
    WorkbenchShortcutAction.ZOOM_OUT -> { ui.adjustFontScale(-0.05f); true }
    WorkbenchShortcutAction.ZOOM_RESET -> { ui.resetFontScale(); true }
    WorkbenchShortcutAction.ESCAPE -> handleWorkbenchEscape(store, state, ui, scope)
}

private fun handleWorkbenchEscape(
    store: BothyStore,
    state: BothyState,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
): Boolean = when (
    resolveWorkbenchEscape(
        commandPaletteOpen = ui.commandPaletteOpen,
        settingsModalOpen = ui.settingsRoute != null,
        elicitationModalOpen = ui.elicitationModalOpen,
        isRunning = state.isRunning,
    )
) {
    EscapeResolution.CLOSE_COMMAND_PALETTE -> { ui.commandPaletteOpen = false; true }
    EscapeResolution.CLOSE_SETTINGS_MODAL -> { ui.settingsRoute = null; true }
    EscapeResolution.CLOSE_ELICITATION_MODAL -> { ui.elicitationModalOpen = false; true }
    EscapeResolution.INTERRUPT_TURN -> { scope.launch { store.interruptTurn() }; true }
    EscapeResolution.PASS_THROUGH -> false
}

@Composable
private fun WorkbenchScaffoldBox(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    workspaceRoot: Path,
    ui: DesktopWorkbenchUiState,
    strings: AppStrings,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    refreshSkills: (Boolean) -> Unit,
    openFolderPicker: () -> Unit,
    onSwitchWorkspace: (Path) -> Unit,
) {
    val prefs by preferences.state.collectAsState()
    val workspaceName = workspaceDisplayName(workspaceRoot.toString()).ifEmpty { workspaceRoot.toString() }
    val activeSession = state.sessions.firstOrNull { it.sessionId == state.focusedSessionId }
    val activeThreadTitle = activeSession?.let { displayThreadTitle(it.title, strings) }.orEmpty()

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            DesktopTopChrome(
                workspaceName = workspaceName,
                activeThreadTitle = activeThreadTitle,
                canRenameThread = state.connected && state.focusedSessionId.isNotEmpty(),
                leftSidebarOpen = ui.splitLayout.leftOpen,
                rightInspectorOpen = ui.splitLayout.rightOpen,
                changedFilesCount = ui.gitSummary.changes.size,
                onToggleLeftSidebar = ui::toggleLeftSidebar,
                onRenameActiveThread = { title ->
                    if (state.focusedSessionId.isNotEmpty()) scope.launch { store.renameThread(state.focusedSessionId, title) }
                },
                onOpenCommandPalette = ui::toggleCommandPalette,
                onToggleRightInspector = ui::toggleRightInspector,
            )
            WorkbenchColumnsBody(
                store, preferences, state, workspaceRoot, workspaceName,
                ui, scope, refreshGit, refreshSkills, openFolderPicker, onSwitchWorkspace,
                Modifier.weight(1f),
            )
        }
        WorkbenchOverlays(store, preferences, state, prefs.pinnedSessionIds, ui, scope, refreshGit, refreshSkills, openFolderPicker)
    }
}

@Composable
private fun WorkbenchColumnsBody(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    workspaceRoot: Path,
    workspaceName: String,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    refreshSkills: (Boolean) -> Unit,
    openFolderPicker: () -> Unit,
    onSwitchWorkspace: (Path) -> Unit,
    modifier: Modifier = Modifier,
) {
    val prefs by preferences.state.collectAsState()
    val sidebarCallbacks = buildSidebarCallbacks(
        store, preferences, workspaceRoot, ui, scope, refreshGit, openFolderPicker, onSwitchWorkspace,
    )
    DesktopSplitLayout(
        layoutState = ui.splitLayout,
        onLeftWidthChange = { ui.splitLayout = ui.splitLayout.copy(leftWidthDp = it) },
        onRightWidthChange = { ui.splitLayout = ui.splitLayout.copy(rightWidthDp = it) },
        leftPane = {
            DesktopLeftSidebar(
                state = state,
                workspaces = prefs.workspaces,
                activeWorkspacePath = workspaceRoot.toString(),
                pinnedSessionIds = prefs.pinnedSessionIds,
                changedFilesCount = ui.gitSummary.changes.size,
                transportKind = prefs.transportKind,
                callbacks = sidebarCallbacks,
            )
        },
        centerPane = {
            WorkbenchCenterConversation(store, state, prefs, workspaceRoot, workspaceName, ui, scope, refreshGit, refreshSkills)
        },
        rightPane = {
            WorkbenchRightInspector(store, state, workspaceRoot, ui, scope, refreshGit)
        },
        modifier = modifier,
    )
}

@Composable
private fun WorkbenchCenterConversation(
    store: BothyStore,
    state: BothyState,
    prefs: AppPreferencesSnapshot,
    workspaceRoot: Path,
    workspaceName: String,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    refreshSkills: (Boolean) -> Unit,
) {
    DesktopConversationPane(
        store = store,
        state = state,
        workspaceName = workspaceName,
        gitBranch = ui.gitSummary.branch,
        changedFilesCount = ui.gitSummary.changes.size,
        pendingInsertText = ui.pendingInsertText,
        onConsumePendingInsert = { ui.pendingInsertText = null },
        onSearchFiles = { query -> searchWorkspaceFiles(workspaceRoot, query) },
        onOpenFileInInspector = { path -> ui.openInspectorTab(InspectorTab.FILES, filePath = path) },
        onOpenChangesTab = { ui.openInspectorTab(InspectorTab.CHANGES); refreshGit() },
        onOpenModelSettings = { ui.openSettings(SettingsRoute.Models) },
        onSlashCommand = { cmd -> handleSlashCommand(cmd, store, state, ui, scope, refreshGit, refreshSkills) },
        onReopenApproval = { id, sid -> store.reopenApprovalModal(id, sid ?: state.focusedSessionId.ifEmpty { null }) },
        onOpenElicitationModal = { openElicitationOverlay(store, state, ui) },
        prefsSnapshot = prefs,
        availableSkills = ui.discoveredSkills,
    )
}

@Composable
private fun WorkbenchRightInspector(
    store: BothyStore,
    state: BothyState,
    workspaceRoot: Path,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
) {
    DesktopRightInspector(
        workspaceRoot = workspaceRoot,
        store = store,
        state = state,
        gitSummary = ui.gitSummary,
        activeTab = ui.activeInspectorTab,
        selectedFilePath = ui.selectedInspectorFile,
        onSelectTab = { tab -> selectInspectorTab(tab, store, ui, scope, refreshGit) },
        onSelectFile = { ui.selectedInspectorFile = it },
        onRefreshGit = refreshGit,
        onInsertFileMention = { raw -> ui.pendingInsertText = formatFileMentionInsert(raw) },
        onClose = { ui.splitLayout = ui.splitLayout.copy(rightOpen = false) },
    )
}

private fun buildSidebarCallbacks(
    store: BothyStore,
    preferences: AppPreferences,
    workspaceRoot: Path,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    openFolderPicker: () -> Unit,
    onSwitchWorkspace: (Path) -> Unit,
): DesktopSidebarCallbacks = DesktopSidebarCallbacks(
    onNewThread = { scope.launch { store.startNewThread() } },
    onOpenChanges = { ui.openInspectorTab(InspectorTab.CHANGES); refreshGit() },
    onOpenToolsSettings = { ui.openSettings(SettingsRoute.ToolsMcpSkills) },
    onAddWorkspace = openFolderPicker,
    onSwitchWorkspace = { path -> resolveWorkspaceSwitchTarget(workspaceRoot, path)?.let(onSwitchWorkspace) },
    onRemoveWorkspace = { path -> scope.launch { preferences.removeWorkspace(path) } },
    onSelectThread = { id -> scope.launch { store.selectThread(id) } },
    onTogglePin = { id -> scope.launch { preferences.togglePinnedSession(id) } },
    onRenameThread = { id, title -> scope.launch { store.renameThread(id, title) } },
    onForkThread = { id -> scope.launch { store.forkThread(id) } },
    onDeleteThread = { id -> scope.launch { store.deleteThread(id) } },
    onOpenSettings = { ui.openSettings(SettingsRoute.Home) },
    onSearchOlderSessions = { scope.launch { store.loadSessionsForSearch() } },
    onLoadMoreSessions = { scope.launch { store.loadMoreSessions() } },
)

private fun openElicitationOverlay(store: BothyStore, state: BothyState, ui: DesktopWorkbenchUiState) {
    val target = state.nextInteractionModal ?: state.pendingInteractions.firstOrNull() ?: return
    store.reopenInteractionModal(target.interactionId)
    ui.elicitationModalOpen = true
}

private fun selectInspectorTab(
    tab: InspectorTab,
    store: BothyStore,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
) {
    ui.activeInspectorTab = tab
    when (tab) {
        InspectorTab.CHANGES -> refreshGit()
        InspectorTab.FILES -> Unit
        InspectorTab.WORKTREES -> scope.launch { store.refreshWorktrees() }
        InspectorTab.CHECKPOINTS -> scope.launch { store.refreshCheckpoints() }
        InspectorTab.SWARM -> scope.launch { store.refreshSwarmStatus(); store.refreshSwarmBoard() }
        InspectorTab.ACP -> scope.launch { store.refreshAcpAgents(); store.refreshAcpRuns() }
    }
}

private fun handleSlashCommand(
    rawCommand: String,
    store: BothyStore,
    state: BothyState,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    refreshSkills: (Boolean) -> Unit,
) {
    when (rawCommand.trim().lowercase()) {
        "/new", "/clear" -> scope.launch { store.startNewThread() }
        "/models" -> ui.openSettings(SettingsRoute.Models)
        "/settings" -> ui.openSettings(SettingsRoute.Home)
        "/skills" -> { refreshSkills(false); ui.openSettings(SettingsRoute.ToolsMcpSkills) }
        "/reload-skills" -> refreshSkills(true)
        "/changes" -> { ui.openInspectorTab(InspectorTab.CHANGES); refreshGit() }
        "/files" -> ui.openInspectorTab(InspectorTab.FILES)
        "/worktrees" -> { ui.openInspectorTab(InspectorTab.WORKTREES); scope.launch { store.refreshWorktrees() } }
        "/checkpoints" -> { ui.openInspectorTab(InspectorTab.CHECKPOINTS); scope.launch { store.refreshCheckpoints() } }
        "/swarm" -> {
            ui.openInspectorTab(InspectorTab.SWARM)
            scope.launch { store.refreshSwarmStatus(); store.refreshSwarmBoard() }
        }
        "/plan" -> scope.launch { store.setPlanMode(!state.planMode) }
        "/acp" -> {
            ui.openInspectorTab(InspectorTab.ACP)
            scope.launch { store.refreshAcpAgents(); store.refreshAcpRuns() }
        }
        "/undo" -> triggerUndoLastTurn(store, state, scope, refreshGit)
    }
}

private fun triggerUndoLastTurn(
    store: BothyStore,
    state: BothyState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
) {
    val sid = state.focusedSessionId
    if (sid.isEmpty() || state.isRunning) return
    scope.launch {
        store.undoTurn(TurnUndoParams(sessionId = sid))
        refreshGit()
        store.refreshCheckpoints()
    }
}

@Composable
private fun WorkbenchOverlays(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    pinnedSessionIds: Set<String>,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    refreshSkills: (Boolean) -> Unit,
    openFolderPicker: () -> Unit,
) {
    ui.settingsRoute?.let { route ->
        DesktopSettingsModal(
            store = store, preferences = preferences, initialRoute = route,
            onClose = { ui.settingsRoute = null },
            discoveredSkills = ui.discoveredSkills, onReloadSkills = { refreshSkills(true) },
        )
    }
    if (ui.commandPaletteOpen) {
        DesktopCommandPalette(
            state = state, pinnedSessionIds = pinnedSessionIds,
            onSelectAction = { id -> executePaletteAction(id, store, state, ui, scope, refreshGit, openFolderPicker) },
            onSelectThread = { sid -> scope.launch { store.selectThread(sid) } },
            onClose = { ui.commandPaletteOpen = false },
        )
    }
    WorkbenchElicitationOverlay(store, state, ui)
}

@Composable
private fun WorkbenchElicitationOverlay(store: BothyStore, state: BothyState, ui: DesktopWorkbenchUiState) {
    if (!ui.elicitationModalOpen) return
    val request = state.nextInteractionModal ?: state.pendingInteractions.firstOrNull() ?: return
    ElicitationModalSheet(
        request = request, onRespond = { response -> store.respondInteraction(request.interactionId, response) },
        isExpanded = true, store = store, connectionGeneration = state.connectionGeneration,
        onDismiss = { ui.elicitationModalOpen = false },
    )
}

private fun executePaletteAction(
    id: CommandPaletteActionId,
    store: BothyStore,
    state: BothyState,
    ui: DesktopWorkbenchUiState,
    scope: CoroutineScope,
    refreshGit: () -> Unit,
    openFolderPicker: () -> Unit,
) {
    when (id) {
        CommandPaletteActionId.NEW_THREAD -> scope.launch { store.startNewThread() }
        CommandPaletteActionId.SWITCH_WORKSPACE -> openFolderPicker()
        CommandPaletteActionId.TOGGLE_LEFT_SIDEBAR -> ui.toggleLeftSidebar()
        CommandPaletteActionId.TOGGLE_RIGHT_INSPECTOR -> ui.toggleRightInspector()
        CommandPaletteActionId.OPEN_CHANGES -> { ui.openInspectorTab(InspectorTab.CHANGES); refreshGit() }
        CommandPaletteActionId.OPEN_FILES -> ui.openInspectorTab(InspectorTab.FILES)
        CommandPaletteActionId.OPEN_WORKTREES -> { ui.openInspectorTab(InspectorTab.WORKTREES); scope.launch { store.refreshWorktrees() } }
        CommandPaletteActionId.OPEN_CHECKPOINTS -> { ui.openInspectorTab(InspectorTab.CHECKPOINTS); scope.launch { store.refreshCheckpoints() } }
        CommandPaletteActionId.OPEN_SWARM -> {
            ui.openInspectorTab(InspectorTab.SWARM)
            scope.launch { store.refreshSwarmStatus(); store.refreshSwarmBoard() }
        }
        CommandPaletteActionId.OPEN_SETTINGS -> ui.openSettings(SettingsRoute.Home)
        CommandPaletteActionId.OPEN_MODEL_SETTINGS -> ui.openSettings(SettingsRoute.Models)
        CommandPaletteActionId.UNDO_LAST_TURN -> triggerUndoLastTurn(store, state, scope, refreshGit)
    }
}
