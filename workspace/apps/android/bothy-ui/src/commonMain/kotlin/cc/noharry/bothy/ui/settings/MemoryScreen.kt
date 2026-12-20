package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.MAX_MEMORY_CHARS
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.addMemory
import cc.noharry.bothy.client.l10n.clearAllMemories
import cc.noharry.bothy.client.l10n.clearMemoryConfirm
import cc.noharry.bothy.client.l10n.clearMemoryFailed
import cc.noharry.bothy.client.l10n.editMemory
import cc.noharry.bothy.client.l10n.memoryCategoryLabel
import cc.noharry.bothy.client.l10n.memoryCategoryName
import cc.noharry.bothy.client.l10n.memoryContentLabel
import cc.noharry.bothy.client.l10n.memoryMasterSubtitle
import cc.noharry.bothy.client.l10n.memoryMasterToggle
import cc.noharry.bothy.client.l10n.noMemories
import cc.noharry.bothy.client.l10n.settingsMemoryTitle
import cc.noharry.bothy.client.protocol.describe
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.clearMemory
import cc.noharry.bothy.client.state.deleteMemory
import cc.noharry.bothy.client.state.refreshMemory
import cc.noharry.bothy.client.state.setMemoryEnabled
import cc.noharry.bothy.client.state.writeMemory
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private data class MemoryEditorRequest(val existing: UserMemory? = null)

private class MemoryScreenController(
    val store: BothyStore,
    private val snackbarHostState: SnackbarHostState,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    var editorRequest by mutableStateOf<MemoryEditorRequest?>(null)
    var confirmClearAll by mutableStateOf(false)

    fun setEnabled(on: Boolean) = scope.launch {
        runSettingsAction(store, snackbarHostState, strings) { store.setMemoryEnabled(on) }
    }

    fun deleteItem(id: String) = scope.launch {
        runSettingsAction(store, snackbarHostState, strings) { store.deleteMemory(id) }
    }

    fun confirmClear() {
        confirmClearAll = false
        scope.launch {
            runSettingsAction(
                store = store,
                snackbarHostState = snackbarHostState,
                strings = strings,
                fallbackMessage = strings.clearMemoryFailed,
                sentinelError = BothyStore.CLEAR_MEMORY_FAILED_ERROR,
                localizedSentinelMessage = strings.clearMemoryFailed,
                action = { store.clearMemory() },
            )
        }
    }
}

/** Memory management screen matching `memory_screen.dart`. */
@Composable
fun MemoryScreen(
    store: BothyStore,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val controller = remember(store, snackbarHostState, strings) {
        MemoryScreenController(store, snackbarHostState, strings, scope)
    }

    LaunchedEffect(state.connected) {
        if (state.connected) store.refreshMemory()
    }

    SettingsPageScaffold(
        title = strings.settingsMemoryTitle,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
        actions = {
            if (state.memory.memories.isNotEmpty()) {
                IconButton(onClick = { controller.confirmClearAll = true }, enabled = state.connected) {
                    Icon(imageVector = Icons.Outlined.DeleteSweep, contentDescription = strings.clearAllMemories)
                }
            }
            IconButton(onClick = { controller.editorRequest = MemoryEditorRequest() }, enabled = state.connected) {
                Icon(imageVector = Icons.Rounded.Add, contentDescription = strings.addMemory)
            }
        },
    ) {
        MemoryScreenBody(state = state, strings = strings, controller = controller)
    }
    MemoryScreenDialogs(controller = controller)
}

@Composable
private fun MemoryScreenBody(
    state: BothyState,
    strings: AppStrings,
    controller: MemoryScreenController,
) {
    val memory = state.memory
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        SettingsSwitchRow(
            title = strings.memoryMasterToggle,
            subtitle = strings.memoryMasterSubtitle,
            checked = memory.enabled,
            enabled = state.connected,
            onCheckedChange = controller::setEnabled,
        )
    }
    if (memory.memories.isEmpty()) {
        BothyCard(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = strings.noMemories,
                color = LocalBothyColors.current.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
            )
        }
        return
    }
    val grouped = memory.memories.groupBy { it.category }
    MemoryCategory.entries.forEach { category ->
        val items = grouped[category].orEmpty()
        if (items.isNotEmpty()) {
            MemoryCategoryCard(
                category = category,
                items = items,
                connected = state.connected,
                strings = strings,
                onEdit = { controller.editorRequest = MemoryEditorRequest(it) },
                onDelete = controller::deleteItem,
            )
        }
    }
}

@Composable
private fun MemoryCategoryCard(
    category: MemoryCategory,
    items: List<UserMemory>,
    connected: Boolean,
    strings: AppStrings,
    onEdit: (UserMemory) -> Unit,
    onDelete: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    SettingsSectionLabel(strings.memoryCategoryName(category))
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        items.forEachIndexed { index, item ->
            if (index > 0) BothyDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = connected) { onEdit(item) }
                    .padding(start = 16.dp, top = 10.dp, end = 6.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = item.content, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                IconButton(onClick = { onDelete(item.id) }, enabled = connected) {
                    Icon(imageVector = Icons.Outlined.DeleteOutline, contentDescription = strings.delete, tint = colors.muted)
                }
            }
        }
    }
}

@Composable
private fun MemoryScreenDialogs(controller: MemoryScreenController) {
    val strings = controller.strings
    controller.editorRequest?.let { req ->
        MemoryEditorDialog(
            store = controller.store,
            existing = req.existing,
            onDismiss = { controller.editorRequest = null },
        )
    }
    if (controller.confirmClearAll) {
        SettingsConfirmDialog(
            title = strings.clearAllMemories,
            body = strings.clearMemoryConfirm,
            confirmLabel = strings.delete,
            cancelLabel = strings.cancel,
            destructive = true,
            onDismiss = { controller.confirmClearAll = false },
            onConfirm = controller::confirmClear,
        )
    }
}

@Composable
private fun MemoryEditorDialog(
    store: BothyStore,
    existing: UserMemory?,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var category by remember(existing) { mutableStateOf(existing?.category ?: MemoryCategory.OTHER) }
    var content by remember(existing) { mutableStateOf(existing?.content.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = colors.elevated,
        title = { Text(if (existing == null) strings.addMemory else strings.editMemory) },
        text = {
            MemoryEditorFields(
                category = category,
                content = content,
                saving = saving,
                errorMessage = errorMessage,
                strings = strings,
                onCategoryChange = { category = it },
                onContentChange = { next ->
                    if (next.length <= MAX_MEMORY_CHARS) content = next
                    errorMessage = null
                },
            )
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text(strings.cancel) } },
        confirmButton = {
            Button(
                enabled = !saving,
                onClick = {
                    scope.launch {
                        saving = true
                        errorMessage = null
                        val failure = submitMemoryWrite(store, category, content.trim(), existing?.id, strings)
                        saving = false
                        if (failure == null) onDismiss() else errorMessage = failure
                    }
                },
            ) { Text(strings.save) }
        },
    )
}

private suspend fun submitMemoryWrite(
    store: BothyStore,
    category: MemoryCategory,
    trimmedContent: String,
    existingId: String?,
    strings: AppStrings,
): String? {
    if (trimmedContent.isEmpty()) return strings.fieldRequiredError
    val scoped = store.runScopedAction {
        store.writeMemory(category = category, content = trimmedContent, id = existingId)
    }
    if (scoped.value.saved) return null
    return scoped.value.refusal?.describe()?.ifBlank { null }
        ?: scoped.error
        ?: strings.connectionFailed
}

@Composable
private fun MemoryEditorFields(
    category: MemoryCategory,
    content: String,
    saving: Boolean,
    errorMessage: String?,
    strings: AppStrings,
    onCategoryChange: (MemoryCategory) -> Unit,
    onContentChange: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsDropdownField(
            label = strings.memoryCategoryLabel,
            selectedLabel = strings.memoryCategoryName(category),
            options = MemoryCategory.entries,
            optionLabel = { strings.memoryCategoryName(it) },
            enabled = !saving,
            onSelect = onCategoryChange,
        )
        OutlinedTextField(
            value = content,
            onValueChange = onContentChange,
            enabled = !saving,
            minLines = 2,
            maxLines = 4,
            label = { Text(strings.memoryContentLabel) },
            supportingText = { Text("${content.length} / $MAX_MEMORY_CHARS") },
            modifier = Modifier.fillMaxWidth(),
        )
        if (!errorMessage.isNullOrBlank()) {
            Text(text = errorMessage, style = MaterialTheme.typography.bodySmall, color = colors.danger)
        }
    }
}
