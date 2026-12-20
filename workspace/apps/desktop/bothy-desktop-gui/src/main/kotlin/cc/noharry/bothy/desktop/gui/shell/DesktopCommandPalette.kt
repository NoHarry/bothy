package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VerticalSplit
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/**
 * Centered `560.dp` Command Palette (`⌘K`) modal with instant tokenized filtering over workbench
 * actions and recent threads, arrow-key navigation, `Enter` execution, and `Esc`/backdrop dismiss.
 */
@Composable
fun DesktopCommandPalette(
    state: BothyState,
    pinnedSessionIds: Set<String>,
    onSelectAction: (CommandPaletteActionId) -> Unit,
    onSelectThread: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    var query by remember { mutableStateOf("") }
    var selectedIndex by remember { mutableIntStateOf(0) }
    val actions = remember(strings.isZh) { defaultCommandPaletteActions(strings) }
    val items = remember(query, actions, state.sessions, pinnedSessionIds, state.runningThreads, strings.isZh) {
        filterCommandPaletteItems(query, actions, state.sessions, pinnedSessionIds, state.runningThreads.keys, strings)
    }
    LaunchedEffect(items.size) { selectedIndex = if (items.isEmpty()) 0 else selectedIndex.coerceIn(0, items.lastIndex) }

    val executeItem: (CommandPaletteItem) -> Unit = { item ->
        onClose()
        when (item) {
            is CommandPaletteItem.Action -> onSelectAction(item.id)
            is CommandPaletteItem.Thread -> onSelectThread(item.sessionId)
        }
    }

    CommandPaletteOverlayContainer(
        onClose = onClose,
        modifier = modifier,
    ) {
        CommandPaletteSearchHeader(
            query = query,
            onQueryChange = { query = it; selectedIndex = 0 },
            onKeyEvent = { event ->
                handlePaletteKeyEvent(
                    event = event,
                    itemCount = items.size,
                    selectedIndex = selectedIndex,
                    onMove = { selectedIndex = it },
                    onConfirm = { items.getOrNull(selectedIndex)?.let(executeItem) },
                    onClose = onClose,
                )
            },
        )
        BothyDivider()
        CommandPaletteResultList(items = items, selectedIndex = selectedIndex, onSelect = executeItem)
    }
}

private fun handlePaletteKeyEvent(
    event: KeyEvent,
    itemCount: Int,
    selectedIndex: Int,
    onMove: (Int) -> Unit,
    onConfirm: () -> Unit,
    onClose: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    return when (event.key) {
        Key.Escape -> { onClose(); true }
        Key.DirectionDown -> {
            if (itemCount > 0) onMove((selectedIndex + 1) % itemCount)
            true
        }
        Key.DirectionUp -> {
            if (itemCount > 0) onMove((selectedIndex - 1 + itemCount) % itemCount)
            true
        }
        Key.Enter -> { onConfirm(); true }
        else -> false
    }
}

@Composable
private fun CommandPaletteOverlayContainer(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val colors = LocalBothyColors.current
    val backdropInteraction = remember { MutableInteractionSource() }
    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.40f))
            .clickable(interactionSource = backdropInteraction, indication = null, onClick = onClose)
            .padding(top = 68.dp, start = 16.dp, end = 16.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .heightIn(max = 480.dp)
                .clickable(interactionSource = cardInteraction, indication = null, onClick = {}),
            shape = RoundedCornerShape(16.dp),
            color = colors.elevated,
            border = BorderStroke(1.dp, colors.border),
            shadowElevation = 22.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) { content() }
        }
    }
}

@Composable
private fun CommandPaletteSearchHeader(
    query: String,
    onQueryChange: (String) -> Unit,
    onKeyEvent: (KeyEvent) -> Boolean,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val focusRequester = remember { FocusRequester() }
    val fieldState = rememberTextFieldState(initialText = query)
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(fieldState) {
        snapshotFlow { fieldState.text.toString() }.collect { next -> onQueryChange(next) }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.muted, modifier = Modifier.size(18.dp))
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (fieldState.text.isEmpty()) {
                Text(
                    text = if (strings.isZh) "输入命令或搜索对话…" else "Type a command or search threads…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.tertiary,
                )
            }
            BasicTextField(
                state = fieldState,
                lineLimits = TextFieldLineLimits.SingleLine,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester).onPreviewKeyEvent(onKeyEvent),
            )
        }
        ShortcutKeycap(text = "Esc")
    }
}

@Composable
private fun CommandPaletteResultList(
    items: List<CommandPaletteItem>,
    selectedIndex: Int,
    onSelect: (CommandPaletteItem) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    if (items.isEmpty()) {
        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp), contentAlignment = Alignment.Center) {
            Text(
                text = if (strings.isZh) "没有匹配的命令或对话" else "No matching commands or threads",
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
            )
        }
        return
    }
    val listState = rememberLazyListState()
    LaunchedEffect(selectedIndex) {
        if (selectedIndex in items.indices) listState.animateScrollToItem(selectedIndex)
    }
    Box(modifier = Modifier.fillMaxWidth().heightIn(max = 412.dp)) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().padding(end = 8.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        ) {
            itemsIndexed(items = items, key = { _, item -> item.key }) { index, item ->
                val showHeader = index == 0 || items[index - 1]::class != item::class
                if (showHeader) {
                    PaletteSectionHeader(isThread = item is CommandPaletteItem.Thread)
                }
                CommandPaletteRow(
                    item = item,
                    selected = index == selectedIndex,
                    onClick = { onSelect(item) },
                )
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            style = desktopScrollbarStyle(colors),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp, horizontal = 2.dp),
        )
    }
}

@Composable
private fun PaletteSectionHeader(isThread: Boolean) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val label = when {
        isThread && strings.isZh -> "最近对话"
        isThread -> "Recent Threads"
        strings.isZh -> "操作"
        else -> "Actions"
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelSmall,
        color = colors.tertiary,
        modifier = Modifier.padding(start = 10.dp, top = 6.dp, bottom = 3.dp),
    )
}

@Composable
private fun CommandPaletteRow(
    item: CommandPaletteItem,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(9.dp)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp).clip(shape).clickable(onClick = onClick),
        shape = shape,
        color = if (selected) colors.accentSoft else Color.Transparent,
    ) {
        when (item) {
            is CommandPaletteItem.Action -> ActionRowContent(item = item, selected = selected)
            is CommandPaletteItem.Thread -> ThreadRowContent(item = item, selected = selected)
        }
    }
}

@Composable
private fun ActionRowContent(item: CommandPaletteItem.Action, selected: Boolean) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = paletteActionIcon(item.id),
            contentDescription = null,
            tint = if (selected) colors.accent else colors.muted,
            modifier = Modifier.size(16.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        item.shortcut?.let { ShortcutKeycap(text = it) }
    }
}

@Composable
private fun ThreadRowContent(item: CommandPaletteItem.Thread, selected: Boolean) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (item.isPinned) Icons.Rounded.PushPin else Icons.Outlined.ChatBubbleOutline,
            contentDescription = null,
            tint = if (selected) colors.accent else colors.muted,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = item.title,
            style = MaterialTheme.typography.bodySmall,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (item.isRunning) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(colors.accent))
            Spacer(modifier = Modifier.width(2.dp))
        }
    }
}

private fun paletteActionIcon(id: CommandPaletteActionId): ImageVector = when (id) {
    CommandPaletteActionId.NEW_THREAD -> Icons.Rounded.Add
    CommandPaletteActionId.SWITCH_WORKSPACE -> Icons.Rounded.FolderOpen
    CommandPaletteActionId.TOGGLE_LEFT_SIDEBAR -> Icons.Rounded.Menu
    CommandPaletteActionId.TOGGLE_RIGHT_INSPECTOR -> Icons.Outlined.VerticalSplit
    CommandPaletteActionId.OPEN_CHANGES -> Icons.Rounded.Difference
    CommandPaletteActionId.OPEN_FILES -> Icons.Outlined.Folder
    CommandPaletteActionId.OPEN_WORKTREES -> Icons.Rounded.AccountTree
    CommandPaletteActionId.OPEN_CHECKPOINTS -> Icons.Outlined.History
    CommandPaletteActionId.OPEN_SWARM -> Icons.Rounded.Groups
    CommandPaletteActionId.OPEN_SETTINGS -> Icons.Outlined.Settings
    CommandPaletteActionId.OPEN_MODEL_SETTINGS -> Icons.Rounded.Tune
    CommandPaletteActionId.UNDO_LAST_TURN -> Icons.AutoMirrored.Rounded.Undo
}
