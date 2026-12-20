package cc.noharry.bothy.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.PendingApproval
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.client.state.reopenApprovalModal
import cc.noharry.bothy.client.state.reopenInteractionModal
import cc.noharry.bothy.client.state.respondInteraction
import cc.noharry.bothy.ui.chat.ChatScreen
import cc.noharry.bothy.ui.design.BothyExpandedBreakpoint
import cc.noharry.bothy.ui.design.BothyTheme
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.interactions.ApprovalModalSheet
import cc.noharry.bothy.ui.interactions.ElicitationModalSheet
import cc.noharry.bothy.ui.platform.systemIsZhLocale
import cc.noharry.bothy.ui.settings.SettingsFlowHost
import cc.noharry.bothy.ui.settings.SettingsRoute
import cc.noharry.bothy.ui.threads.BothyModalDrawerSheet
import cc.noharry.bothy.ui.threads.BothyPersistentSidebar
import kotlinx.coroutines.launch

/** Top-level navigation destination inside [BothyApp]. */
sealed interface BothyShellDestination {
    data object Chat : BothyShellDestination
    data class Settings(val initialRoute: SettingsRoute = SettingsRoute.Home) : BothyShellDestination
}

/** Active blocking modal overlay with approval taking priority over elicitation. */
sealed interface BothyActiveOverlay {
    data object None : BothyActiveOverlay
    data class Approval(val pending: PendingApproval) : BothyActiveOverlay
    data class Elicitation(val request: InteractionRequest) : BothyActiveOverlay
}

/** Resolves the highest-priority pending modal overlay for [state] (approvals precede elicitations). */
fun resolveActiveOverlay(state: BothyState): BothyActiveOverlay {
    state.nextApprovalModal?.let { return BothyActiveOverlay.Approval(it) }
    state.nextInteractionModal?.let { return BothyActiveOverlay.Elicitation(it) }
    return BothyActiveOverlay.None
}

/** Immutable transport endpoint key observed by [BothyApp] for single-owner reconnects. */
internal data class TransportReconnectKey(
    val kind: TransportKind,
    val host: String,
    val port: Int,
)

/** Returns `true` only when transport configuration changed after initial composition. */
internal fun shouldTriggerTransportReconnect(
    previous: TransportReconnectKey?,
    current: TransportReconnectKey,
): Boolean = previous != null && previous != current

/**
 * Production adaptive root Compose Multiplatform application shell for Bothy across Android, iOS,
 * and Desktop. Automatically adapts between Compact (`ModalNavigationDrawer` + drill-down Settings)
 * and Expanded (`BothyPersistentSidebar` + split-pane Settings) layouts at [BothyExpandedBreakpoint].
 */
@Composable
fun BothyApp(
    store: BothyStore,
    preferences: AppPreferences,
    modifier: Modifier = Modifier,
    onReconnectTransport: (suspend () -> Unit)? = null,
    workspaceHeader: (@Composable () -> Unit)? = null,
    desktopControlBar: (@Composable () -> Unit)? = null,
) {
    val state by store.state.collectAsState()
    val prefs by preferences.state.collectAsState()
    val strings = remember(prefs.language) { AppStrings.forLanguage(prefs.language, systemIsZhLocale()) }
    var destination by remember { mutableStateOf<BothyShellDestination>(BothyShellDestination.Chat) }

    TransportReconnectEffect(store, prefs.transportKind, prefs.tcpHost, prefs.tcpPort, onReconnectTransport)

    BothyTheme(themeMode = prefs.themeMode, strings = strings) {
        Surface(modifier = modifier.fillMaxSize(), color = LocalBothyColors.current.bg) {
            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                val isExpanded = maxWidth >= BothyExpandedBreakpoint
                BothyAdaptiveLayout(
                    store = store,
                    preferences = preferences,
                    state = state,
                    isExpanded = isExpanded,
                    destination = destination,
                    onDestinationChange = { destination = it },
                    workspaceHeader = workspaceHeader,
                    desktopControlBar = desktopControlBar,
                )
                BothyInteractionOverlays(store = store, state = state, isExpanded = isExpanded)
            }
        }
    }
}

@Composable
private fun TransportReconnectEffect(
    store: BothyStore,
    kind: TransportKind,
    host: String,
    port: Int,
    onReconnectTransport: (suspend () -> Unit)?,
) {
    val currentKey = TransportReconnectKey(kind, host, port)
    val latestReconnect by rememberUpdatedState(onReconnectTransport)
    var appliedKey by remember { mutableStateOf<TransportReconnectKey?>(currentKey) }
    LaunchedEffect(currentKey) {
        if (shouldTriggerTransportReconnect(appliedKey, currentKey)) {
            appliedKey = currentKey
            val custom = latestReconnect
            if (custom != null) custom() else store.connect()
        } else if (appliedKey == null) {
            appliedKey = currentKey
        }
    }
}

@Composable
private fun BothyAdaptiveLayout(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    isExpanded: Boolean,
    destination: BothyShellDestination,
    onDestinationChange: (BothyShellDestination) -> Unit,
    workspaceHeader: (@Composable () -> Unit)?,
    desktopControlBar: (@Composable () -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val onNewChat: () -> Unit = {
        onDestinationChange(BothyShellDestination.Chat)
        scope.launch { store.startNewThread() }
    }
    val onSelectThread: (String) -> Unit = { id ->
        onDestinationChange(BothyShellDestination.Chat)
        scope.launch { store.selectThread(id) }
    }
    val onDeleteThread: (String) -> Unit = { id -> scope.launch { store.deleteThread(id) } }
    val onOpenUsage: () -> Unit = { onDestinationChange(BothyShellDestination.Settings(SettingsRoute.UsageData)) }
    val onOpenSettings: () -> Unit = { onDestinationChange(BothyShellDestination.Settings(SettingsRoute.Home)) }

    if (isExpanded) {
        Row(modifier = Modifier.fillMaxSize()) {
            BothyPersistentSidebar(
                state = state,
                onNewChat = onNewChat,
                onSelectThread = onSelectThread,
                onDeleteThread = onDeleteThread,
                onOpenUsage = onOpenUsage,
                onOpenSettings = onOpenSettings,
                workspaceHeader = workspaceHeader,
            )
            Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                BothyMainPane(store, preferences, state, isExpanded = true, destination, onDestinationChange, {}, desktopControlBar)
            }
        }
    } else {
        BothyCompactLayout(
            store, preferences, state, destination, onDestinationChange,
            onNewChat, onSelectThread, onDeleteThread, onOpenUsage, onOpenSettings,
            workspaceHeader, desktopControlBar,
        )
    }
}

@Composable
private fun BothyCompactLayout(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    destination: BothyShellDestination,
    onDestinationChange: (BothyShellDestination) -> Unit,
    onNewChat: () -> Unit,
    onSelectThread: (String) -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenUsage: () -> Unit,
    onOpenSettings: () -> Unit,
    workspaceHeader: (@Composable () -> Unit)?,
    desktopControlBar: (@Composable () -> Unit)?,
) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = destination is BothyShellDestination.Chat,
        drawerContent = {
            BothyModalDrawerSheet(
                state = state,
                onNewChat = onNewChat,
                onSelectThread = onSelectThread,
                onDeleteThread = onDeleteThread,
                onOpenUsage = onOpenUsage,
                onOpenSettings = onOpenSettings,
                onCloseDrawer = { scope.launch { drawerState.close() } },
                workspaceHeader = workspaceHeader,
            )
        },
    ) {
        BothyMainPane(
            store = store,
            preferences = preferences,
            state = state,
            isExpanded = false,
            destination = destination,
            onDestinationChange = onDestinationChange,
            onOpenDrawer = { scope.launch { drawerState.open() } },
            desktopControlBar = desktopControlBar,
        )
    }
}

@Composable
private fun BothyMainPane(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    isExpanded: Boolean,
    destination: BothyShellDestination,
    onDestinationChange: (BothyShellDestination) -> Unit,
    onOpenDrawer: () -> Unit,
    desktopControlBar: (@Composable () -> Unit)?,
) {
    when (destination) {
        BothyShellDestination.Chat -> ChatScreen(
            store = store,
            isExpanded = isExpanded,
            onOpenDrawer = onOpenDrawer,
            onOpenSettings = { onDestinationChange(BothyShellDestination.Settings(SettingsRoute.Home)) },
            onOpenModelSettings = { onDestinationChange(BothyShellDestination.Settings(SettingsRoute.Models)) },
            onOpenAppearance = { onDestinationChange(BothyShellDestination.Settings(SettingsRoute.AppearanceLanguage)) },
            onReopenApproval = { approvalId, sessionId ->
                store.reopenApprovalModal(approvalId, sessionId ?: state.focusedSessionId.ifEmpty { null })
            },
            onReopenInteraction = { id -> store.reopenInteractionModal(id) },
            desktopControlBar = desktopControlBar,
        )
        is BothyShellDestination.Settings -> SettingsFlowHost(
            store = store,
            preferences = preferences,
            isExpanded = isExpanded,
            initialRoute = destination.initialRoute,
            onClose = { onDestinationChange(BothyShellDestination.Chat) },
        )
    }
}

@Composable
private fun BothyInteractionOverlays(
    store: BothyStore,
    state: BothyState,
    isExpanded: Boolean,
) {
    when (val overlay = resolveActiveOverlay(state)) {
        BothyActiveOverlay.None -> Unit
        is BothyActiveOverlay.Approval -> ApprovalModalSheet(
            store = store,
            connectionGeneration = state.connectionGeneration,
            pendingId = overlay.pending.pendingId,
            sessionId = overlay.pending.threadId.ifEmpty { null },
            isExpanded = isExpanded,
        )
        is BothyActiveOverlay.Elicitation -> ElicitationModalSheet(
            request = overlay.request,
            onRespond = { response -> store.respondInteraction(overlay.request.interactionId, response) },
            isExpanded = isExpanded,
            store = store,
            connectionGeneration = state.connectionGeneration,
        )
    }
}
