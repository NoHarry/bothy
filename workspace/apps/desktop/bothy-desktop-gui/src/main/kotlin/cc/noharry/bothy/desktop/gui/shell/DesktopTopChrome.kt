package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ViewSidebar
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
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
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/**
 * Whisper-quiet `42.dp` desktop top chrome bar matching modern frontier-agent shells:
 * left sidebar toggle (`⌘B`), calm `workspace / thread` title (click title to rename),
 * and subtle right-hand Command Palette (`⌘K`) and Inspector (`⌘\`) toggles with zero
 * duplicate Settings controls or loud colored badges.
 */
@Composable
fun DesktopTopChrome(
    workspaceName: String,
    activeThreadTitle: String,
    canRenameThread: Boolean,
    leftSidebarOpen: Boolean,
    rightInspectorOpen: Boolean,
    changedFilesCount: Int,
    onToggleLeftSidebar: () -> Unit,
    onRenameActiveThread: (String) -> Unit,
    onOpenCommandPalette: () -> Unit,
    onToggleRightInspector: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    var showRenameDialog by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth().background(colors.bg)) {
        Row(
            modifier = Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TopChromeIconButton(
                icon = Icons.Outlined.ViewSidebar,
                contentDescription = "Sidebar (${shortcutHint("B")})",
                active = leftSidebarOpen,
                mirrorHorizontal = true,
                onClick = onToggleLeftSidebar,
            )
            TopChromeTitleBreadcrumb(workspaceName, activeThreadTitle, canRenameThread, { showRenameDialog = true }, Modifier.weight(1f))
            TopChromeRightCluster(rightInspectorOpen, changedFilesCount, onOpenCommandPalette, onToggleRightInspector)
        }
        BothyDivider()
    }
    if (showRenameDialog) {
        RenameThreadDialog(activeThreadTitle, { showRenameDialog = false }, { showRenameDialog = false; onRenameActiveThread(it) })
    }
}

@Composable
private fun TopChromeTitleBreadcrumb(
    workspaceName: String,
    activeThreadTitle: String,
    canRenameThread: Boolean,
    onClickTitle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val resolvedWorkspace = workspaceName.ifBlank { "Bothy" }
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (activeThreadTitle.isBlank()) {
            Text(
                text = resolvedWorkspace,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(
                text = resolvedWorkspace,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
            Text(text = "/", style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp), color = colors.tertiary)
            TopChromeThreadTitle(
                title = activeThreadTitle,
                canRename = canRenameThread,
                onClick = onClickTitle,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}

@Composable
private fun TopChromeThreadTitle(
    title: String,
    canRename: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(6.dp)
    val hoverBg = if (colors.isDark) colors.elevated.copy(alpha = 0.7f) else colors.panel

    Row(
        modifier = modifier
            .clip(shape)
            .hoverable(interaction)
            .background(if (hovered && canRename) hoverBg else Color.Transparent)
            .clickable(enabled = canRename, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (canRename && hovered) {
            Icon(Icons.Outlined.Edit, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(13.dp))
        }
    }
}

@Composable
private fun TopChromeRightCluster(
    rightInspectorOpen: Boolean,
    changedFilesCount: Int,
    onOpenCommandPalette: () -> Unit,
    onToggleRightInspector: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TopChromeIconButton(
            icon = Icons.Rounded.Search,
            contentDescription = "Command Palette (${shortcutHint("K")})",
            active = false,
            onClick = onOpenCommandPalette,
        )
        InspectorToggleButton(
            open = rightInspectorOpen,
            changedFilesCount = changedFilesCount,
            onClick = onToggleRightInspector,
        )
    }
}

@Composable
private fun InspectorToggleButton(
    open: Boolean,
    changedFilesCount: Int,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(7.dp)
    val badge = formatCompactBadgeCount(changedFilesCount)
    val activeFill = if (colors.isDark) colors.elevated else colors.panel
    val bg = when {
        open -> activeFill
        hovered -> activeFill.copy(alpha = 0.7f)
        else -> Color.Transparent
    }

    Row(
        modifier = Modifier
            .height(28.dp)
            .clip(shape)
            .hoverable(interaction)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (badge.isNotEmpty()) {
            Surface(shape = RoundedCornerShape(999.dp), color = colors.panel) {
                Text(
                    text = badge,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    color = colors.muted,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }
        Icon(
            imageVector = Icons.Outlined.ViewSidebar,
            contentDescription = "Inspector (${shortcutHint("\\")})",
            tint = if (open || hovered) colors.text else colors.muted,
            modifier = Modifier.size(17.dp),
        )
    }
}

@Composable
private fun TopChromeIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit,
    mirrorHorizontal: Boolean = false,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(7.dp)
    val hoverBg = if (colors.isDark) colors.elevated else colors.panel
    val bg = when {
        hovered -> hoverBg
        active -> hoverBg.copy(alpha = 0.65f)
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(shape)
            .hoverable(interaction)
            .background(bg)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (hovered || active) colors.text else colors.muted,
            modifier = Modifier
                .size(17.dp)
                .graphicsLayer { if (mirrorHorizontal) scaleX = -1f },
        )
    }
}

/** Compact monospace keyboard shortcut keycap pill (e.g. `⌘K`, `⌘N`, `⌘,`). */
@Composable
internal fun ShortcutKeycap(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(5.dp),
        color = colors.codeBg,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = colors.muted,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

/** Reusable dialog for renaming a thread from Top Chrome or the Left Sidebar overflow menu. */
@Composable
internal fun RenameThreadDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    var draft by remember(initialTitle) { mutableStateOf(initialTitle) }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val submitIfValid = {
        val trimmed = draft.trim()
        if (trimmed.isNotEmpty()) onConfirm(trimmed)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevated,
        titleContentColor = colors.text,
        textContentColor = colors.text,
        title = { Text(text = if (strings.isZh) "重命名对话" else "Rename thread", style = MaterialTheme.typography.titleMedium) },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                placeholder = { Text(text = if (strings.isZh) "输入对话标题" else "Thread title") },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                            submitIfValid()
                            true
                        } else {
                            false
                        }
                    },
            )
        },
        confirmButton = {
            Button(onClick = submitIfValid, enabled = draft.trim().isNotEmpty()) {
                Text(text = strings.save)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(text = strings.cancel) }
        },
    )
}
