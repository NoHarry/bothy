package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

/** Global desktop workbench keyboard shortcut actions handled at the window level. */
enum class WorkbenchShortcutAction {
    NEW_THREAD,
    TOGGLE_LEFT_SIDEBAR,
    TOGGLE_RIGHT_INSPECTOR,
    OPEN_SETTINGS,
    OPEN_COMMAND_PALETTE,
    ZOOM_IN,
    ZOOM_OUT,
    ZOOM_RESET,
    ESCAPE,
}

/** Returns `true` when running on macOS (`os.name` contains `mac`). */
fun isMacOsHost(osName: String = System.getProperty("os.name").orEmpty()): Boolean =
    osName.contains("mac", ignoreCase = true)

/** Formats a platform-appropriate shortcut hint such as `⌘K` (macOS) or `Ctrl+K` (other OS). */
fun shortcutHint(keyLabel: String, isMac: Boolean = isMacOsHost()): String =
    if (isMac) "⌘$keyLabel" else "Ctrl+$keyLabel"

/**
 * Pure key-chord classifier for desktop workbench shortcuts:
 * - `⌘/Ctrl+N` New Thread
 * - `⌘/Ctrl+B` Toggle Left Sidebar
 * - `⌘/Ctrl+\` Toggle Right Inspector
 * - `⌘/Ctrl+,` Settings Modal
 * - `⌘/Ctrl+K` Command Palette
 * - `Esc` Close modal/palette or interrupt active turn
 */
fun resolveWorkbenchShortcut(
    key: Key,
    isKeyDown: Boolean,
    hasPrimaryModifier: Boolean,
    hasShift: Boolean = false,
    hasAlt: Boolean = false,
): WorkbenchShortcutAction? {
    if (!isKeyDown || hasAlt) return null
    if (key == Key.Escape && !hasPrimaryModifier) return WorkbenchShortcutAction.ESCAPE
    if (!hasPrimaryModifier) return null
    if (hasShift) {
        return if (key == Key.Equals || key == Key.Plus) WorkbenchShortcutAction.ZOOM_IN else null
    }
    return when (key) {
        Key.N -> WorkbenchShortcutAction.NEW_THREAD
        Key.B -> WorkbenchShortcutAction.TOGGLE_LEFT_SIDEBAR
        Key.Backslash -> WorkbenchShortcutAction.TOGGLE_RIGHT_INSPECTOR
        Key.Comma -> WorkbenchShortcutAction.OPEN_SETTINGS
        Key.K -> WorkbenchShortcutAction.OPEN_COMMAND_PALETTE
        Key.Equals, Key.Plus, Key.NumPadAdd -> WorkbenchShortcutAction.ZOOM_IN
        Key.Minus, Key.NumPadSubtract -> WorkbenchShortcutAction.ZOOM_OUT
        Key.Zero, Key.NumPad0 -> WorkbenchShortcutAction.ZOOM_RESET
        else -> null
    }
}

/** Classifies a Compose [KeyEvent] using macOS `Meta` (`⌘`) or non-macOS `Ctrl`. */
fun resolveWorkbenchShortcut(
    event: KeyEvent,
    isMac: Boolean = isMacOsHost(),
): WorkbenchShortcutAction? {
    val hasPrimary = if (isMac) {
        event.isMetaPressed && !event.isCtrlPressed
    } else {
        event.isCtrlPressed && !event.isMetaPressed
    }
    return resolveWorkbenchShortcut(
        key = event.key,
        isKeyDown = event.type == KeyEventType.KeyDown,
        hasPrimaryModifier = hasPrimary,
        hasShift = event.isShiftPressed,
        hasAlt = event.isAltPressed,
    )
}
