package cc.noharry.bothy.desktop.gui.shell

import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.file.Files
import java.nio.file.Path

/** Bridge connecting Window-level `onPreviewKeyEvent` to the active [DesktopWorkbenchApp] instance. */
class WorkbenchShortcutBridge {
    var handler: ((WorkbenchShortcutAction) -> Boolean)? = null

    fun dispatch(action: WorkbenchShortcutAction): Boolean = handler?.invoke(action) == true
}

/** Deterministic priority order when handling `Esc` in the desktop workbench. */
enum class EscapeResolution {
    CLOSE_COMMAND_PALETTE,
    CLOSE_SETTINGS_MODAL,
    CLOSE_ELICITATION_MODAL,
    INTERRUPT_TURN,
    PASS_THROUGH,
}

/** Resolves what `Esc` should close or interrupt, falling through to focused child widgets otherwise. */
fun resolveWorkbenchEscape(
    commandPaletteOpen: Boolean,
    settingsModalOpen: Boolean,
    elicitationModalOpen: Boolean,
    isRunning: Boolean,
): EscapeResolution = when {
    commandPaletteOpen -> EscapeResolution.CLOSE_COMMAND_PALETTE
    settingsModalOpen -> EscapeResolution.CLOSE_SETTINGS_MODAL
    elicitationModalOpen -> EscapeResolution.CLOSE_ELICITATION_MODAL
    isRunning -> EscapeResolution.INTERRUPT_TURN
    else -> EscapeResolution.PASS_THROUGH
}

/** Immutable transport endpoint key observed for automatic reconnects after Settings edits. */
internal data class DesktopTransportKey(
    val kind: TransportKind,
    val host: String,
    val port: Int,
)

/** Returns `true` only when transport settings changed after the initial applied key. */
internal fun shouldReconnectDesktopTransport(
    previous: DesktopTransportKey?,
    current: DesktopTransportKey,
): Boolean = previous != null && previous != current

/**
 * Resolves the initial workspace directory in priority order:
 * 1. Explicit CLI `--workspace` override
 * 2. Last persisted [AppPreferences] active workspace if it still exists on disk
 * 3. Current process working directory (`user.dir`)
 */
fun resolveInitialWorkspaceDir(
    overrides: DesktopConfigOverrides,
    preferences: AppPreferences,
    fallbackDir: Path = Path.of(System.getProperty("user.dir")),
): Path {
    overrides.workspaceDir?.let { return it.toAbsolutePath().normalize() }
    val saved = preferences.current.activeWorkspace.trim()
    if (saved.isNotEmpty()) {
        val candidate = runCatching { Path.of(saved).toAbsolutePath().normalize() }.getOrNull()
        if (candidate != null && Files.isDirectory(candidate)) return candidate
    }
    return fallbackDir.toAbsolutePath().normalize()
}

/** Validates and normalizes a workspace switch target, returning `null` if unchanged or invalid. */
fun resolveWorkspaceSwitchTarget(current: Path, requestedPath: String): Path? {
    val trimmed = requestedPath.trim()
    if (trimmed.isEmpty()) return null
    val candidate = runCatching { Path.of(trimmed).toAbsolutePath().normalize() }.getOrNull() ?: return null
    if (!Files.isDirectory(candidate)) return null
    return if (candidate == current.toAbsolutePath().normalize()) null else candidate
}

/** Formats an inspector file path as an `@path` mention snippet for the composer. */
fun formatFileMentionInsert(rawPath: String): String {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty()) return ""
    return if (trimmed.startsWith("@")) trimmed else "@$trimmed"
}

/** Formats the desktop window title for the active workspace folder name. */
fun formatWorkbenchWindowTitle(workspaceName: String): String {
    val trimmed = workspaceName.trim()
    return if (trimmed.isEmpty()) "Bothy" else "Bothy — $trimmed"
}
