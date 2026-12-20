package cc.noharry.bothy.desktop.gui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.protocol.ClientInitPolicy
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.client.transport.BothyTransport
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.client.transport.InProcessJsonRpcTransport
import cc.noharry.bothy.client.transport.NoOpDeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.TcpLineTransport
import cc.noharry.bothy.desktop.gui.shell.DesktopWorkbenchApp
import cc.noharry.bothy.desktop.gui.shell.WorkbenchShortcutBridge
import cc.noharry.bothy.desktop.gui.shell.formatWorkbenchWindowTitle
import cc.noharry.bothy.desktop.gui.shell.resolveInitialWorkspaceDir
import cc.noharry.bothy.desktop.gui.shell.resolveWorkbenchShortcut
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.desktop.protocol.listDesktopSkills
import cc.noharry.bothy.desktop.server.DesktopLauncher
import cc.noharry.bothy.ui.design.BothyTheme
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.desktop.workspaceDisplayName
import cc.noharry.bothy.ui.platform.systemIsZhLocale
import java.awt.Dimension
import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val DEFAULT_WINDOW_WIDTH_DP: Int = 1360
private const val DEFAULT_WINDOW_HEIGHT_DP: Int = 860
private const val MIN_WINDOW_WIDTH_PX: Int = 900
private const val MIN_WINDOW_HEIGHT_PX: Int = 600

/** Active Desktop GUI session pairing a lazily-opened [DesktopLauncher] with a negotiated [BothyStore]. */
internal class DesktopGuiSession(
    val preferences: AppPreferences,
    val store: BothyStore,
    val workspaceDir: Path,
    val loadSkills: suspend (refresh: Boolean) -> List<DesktopSkillItemDto> = { emptyList() },
    private val closeLauncher: () -> Unit,
) : AutoCloseable {
    override fun close() {
        runCatching { store.dispose() }
        runCatching { closeLauncher() }
    }
}

internal suspend fun openDesktopGuiSession(
    overrides: DesktopConfigOverrides,
    sharedPreferences: AppPreferences? = null,
): DesktopGuiSession {
    val preferences = sharedPreferences ?: AppPreferences().apply { load() }
    val resolvedWorkspace = resolveInitialWorkspaceDir(overrides, preferences)
    val effectiveOverrides = overrides.copy(workspaceDir = resolvedWorkspace)
    val launcherMutex = Mutex()
    var embeddedLauncher: DesktopLauncher? = null

    suspend fun ensureLauncher(): DesktopLauncher = launcherMutex.withLock {
        embeddedLauncher ?: DesktopLauncher.open(
            overrides = effectiveOverrides,
            allowUnconfiguredModel = true,
        ).also { embeddedLauncher = it }
    }

    val store = BothyStore(
        transportFactory = { createDesktopTransport(preferences, ::ensureLauncher) },
        deviceBridge = desktopDeviceBridge(),
        preferences = preferences,
        initPolicy = ClientInitPolicy.DESKTOP,
        defaultScene = "desktop",
    )
    store.connect()
    val loadSkills: suspend (Boolean) -> List<DesktopSkillItemDto> = { refresh ->
        if (preferences.current.transportKind == TransportKind.TCP) emptyList()
        else queryDesktopSkills(ensureLauncher(), refresh)
    }
    return DesktopGuiSession(
        preferences = preferences,
        store = store,
        workspaceDir = resolvedWorkspace,
        loadSkills = loadSkills,
        closeLauncher = { embeddedLauncher?.close() },
    )
}

private suspend fun queryDesktopSkills(launcher: DesktopLauncher, refresh: Boolean): List<DesktopSkillItemDto> {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val client = launcher.openInProcessClient(scope)
    return try {
        client.initialize(InitializeParams("bothy-desktop-gui-skills", "1.0.0"))
        client.listDesktopSkills(refresh = refresh).skills
    } finally {
        runCatching { client.close() }
        scope.cancel()
    }
}

private fun desktopDeviceBridge(): NoOpDeviceCapabilitiesBridge = NoOpDeviceCapabilitiesBridge(
    defaultStatus = DeviceStatus(
        platform = "desktop",
        embeddedRuntime = true,
        androidUseSupported = false,
        deviceToolsSupported = false,
    ),
)

private fun createDesktopTransport(
    preferences: AppPreferences,
    ensureLauncher: suspend () -> DesktopLauncher,
): BothyTransport {
    val snapshot = preferences.current
    return if (snapshot.transportKind == TransportKind.TCP) {
        TcpLineTransport(host = snapshot.tcpHost, port = snapshot.tcpPort)
    } else {
        InProcessJsonRpcTransport.fromChannelFactory { ensureLauncher().openInProcessChannel() }
    }
}

/**
 * Compose Desktop JVM entry shell hosting the 3-column [DesktopWorkbenchApp] with dynamic
 * workspace switching, global keyboard shortcuts, and in-process/remote server support.
 */
fun main(args: Array<String>) {
    val overrides = parseDesktopOverrides(args)
    application {
        val preferences = remember { AppPreferences().apply { load() } }
        var activeWorkspace by remember { mutableStateOf(resolveInitialWorkspaceDir(overrides, preferences)) }
        var reloadNonce by remember { mutableIntStateOf(0) }
        var session by remember { mutableStateOf<DesktopGuiSession?>(null) }
        var startupError by remember { mutableStateOf<String?>(null) }
        val shortcutBridge = remember { WorkbenchShortcutBridge() }

        DesktopSessionLifecycleEffect(
            overrides = overrides,
            preferences = preferences,
            activeWorkspace = activeWorkspace,
            reloadNonce = reloadNonce,
            currentSession = { session },
            onSessionChange = { session = it },
            onErrorChange = { startupError = it },
        )

        val windowTitle = formatWorkbenchWindowTitle(workspaceDisplayName(activeWorkspace.toString()))
        Window(
            onCloseRequest = {
                runCatching { session?.close() }
                session = null
                exitApplication()
            },
            title = windowTitle,
            state = rememberWindowState(width = DEFAULT_WINDOW_WIDTH_DP.dp, height = DEFAULT_WINDOW_HEIGHT_DP.dp),
            onPreviewKeyEvent = { event ->
                resolveWorkbenchShortcut(event)?.let { shortcutBridge.dispatch(it) } == true
            },
        ) {
            LaunchedEffect(window) { window.minimumSize = Dimension(MIN_WINDOW_WIDTH_PX, MIN_WINDOW_HEIGHT_PX) }
            DesktopWindowContent(
                session = session,
                preferences = preferences,
                workspaceRoot = activeWorkspace,
                startupError = startupError,
                shortcutBridge = shortcutBridge,
                onSwitchWorkspace = { nextDir -> activeWorkspace = nextDir.toAbsolutePath().normalize() },
                onRetry = { reloadNonce += 1 },
            )
        }
    }
}

@Composable
private fun DesktopSessionLifecycleEffect(
    overrides: DesktopConfigOverrides,
    preferences: AppPreferences,
    activeWorkspace: Path,
    reloadNonce: Int,
    currentSession: () -> DesktopGuiSession?,
    onSessionChange: (DesktopGuiSession?) -> Unit,
    onErrorChange: (String?) -> Unit,
) {
    LaunchedEffect(overrides, activeWorkspace, reloadNonce) {
        onErrorChange(null)
        val previous = currentSession()
        onSessionChange(null)
        withContext(NonCancellable + Dispatchers.IO) { runCatching { previous?.close() } }
        try {
            preferences.setActiveWorkspace(activeWorkspace.toString())
            val opened = withContext(Dispatchers.IO) {
                openDesktopGuiSession(
                    overrides = overrides.copy(workspaceDir = activeWorkspace),
                    sharedPreferences = preferences,
                )
            }
            if (isActive) {
                onSessionChange(opened)
            } else {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { opened.close() } }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onErrorChange(error.message ?: error::class.simpleName)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { currentSession()?.close() }
            onSessionChange(null)
        }
    }
}

@Composable
private fun DesktopWindowContent(
    session: DesktopGuiSession?,
    preferences: AppPreferences,
    workspaceRoot: Path,
    startupError: String?,
    shortcutBridge: WorkbenchShortcutBridge,
    onSwitchWorkspace: (Path) -> Unit,
    onRetry: () -> Unit,
) {
    if (session == null) {
        DesktopStartupPlaceholder(
            preferences = preferences,
            workspaceRoot = workspaceRoot,
            startupError = startupError,
            onRetry = onRetry,
        )
        return
    }
    DesktopWorkbenchApp(
        store = session.store,
        preferences = session.preferences,
        workspaceRoot = session.workspaceDir,
        onSwitchWorkspace = onSwitchWorkspace,
        shortcutBridge = shortcutBridge,
        onLoadSkills = session.loadSkills,
    )
}

@Composable
private fun DesktopStartupPlaceholder(
    preferences: AppPreferences,
    workspaceRoot: Path,
    startupError: String?,
    onRetry: () -> Unit,
) {
    val prefs by preferences.state.collectAsState()
    val strings = remember(prefs.language) { AppStrings.forLanguage(prefs.language, systemIsZhLocale()) }
    val folderName = workspaceDisplayName(workspaceRoot.toString()).ifEmpty { workspaceRoot.toString() }
    BothyTheme(themeMode = prefs.themeMode, strings = strings) {
        val colors = LocalBothyColors.current
        Surface(modifier = Modifier.fillMaxSize(), color = colors.bg) {
            Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (startupError == null) {
                        CircularProgressIndicator(color = colors.accent)
                        Text(
                            text = if (strings.isZh) "正在打开工作区 $folderName…" else "Opening workspace $folderName…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.muted,
                        )
                    } else {
                        Text(text = "Runtime startup error: $startupError", style = MaterialTheme.typography.bodyMedium, color = colors.danger)
                        Button(onClick = onRetry) { Text(text = strings.retry) }
                    }
                }
            }
        }
    }
}

internal fun parseDesktopOverrides(args: Array<String>): DesktopConfigOverrides {
    var workspaceDir: String? = null
    var index = 0
    while (index < args.size) {
        when (args[index]) {
            "--workspace", "-w" -> {
                if (index + 1 < args.size) {
                    workspaceDir = args[index + 1]
                    index += 2
                } else {
                    index += 1
                }
            }
            else -> index += 1
        }
    }
    return DesktopConfigOverrides(workspaceDir = workspaceDir?.let { Path.of(it) })
}
