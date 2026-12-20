package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.fetchProviderModels
import cc.noharry.bothy.client.state.persistProviderModelMeta
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class ModelCatalogEditorController(
    private val store: BothyStore,
    private val preferences: AppPreferences,
    private val scope: CoroutineScope,
    private val onFeedback: (String, Boolean) -> Unit,
) {
    var filterQuery by mutableStateOf("")
    var manualModelInput by mutableStateOf("")
    var expandedModelId by mutableStateOf<String?>(null)
    var fetching by mutableStateOf(false)

    fun toggleExpand(modelId: String) {
        expandedModelId = if (expandedModelId == modelId) null else modelId
    }

    fun fetchModels(provider: DesktopProviderSummary, isZh: Boolean) {
        if (fetching) return
        fetching = true
        scope.launch {
            try {
                val remote = store.fetchProviderModels(provider.providerId, provider.provider)
                val merged = mergeFetchedProviderModels(provider.catalog, remote, defaultEnabledForNew = true)
                preferences.setProviderModelCatalog(provider.providerId, merged)
                val msg = if (isZh) "已拉取 ${remote.size} 个远程模型" else "Fetched ${remote.size} remote models"
                onFeedback(msg, false)
            } catch (error: Throwable) {
                onFeedback(error.message ?: if (isZh) "拉取远程模型失败" else "Failed to fetch models", true)
            } finally {
                fetching = false
            }
        }
    }

    fun toggleEnabled(provider: DesktopProviderSummary, modelId: String, enabled: Boolean) {
        scope.launch {
            if (!provider.isCatalogPersisted) {
                preferences.setProviderModelCatalog(provider.providerId, toggleModelInCatalog(provider.catalog, modelId, enabled))
            } else {
                preferences.setProviderModelEnabled(provider.providerId, modelId, enabled)
            }
        }
    }

    fun setVisibleEnabled(provider: DesktopProviderSummary, visibleIds: Set<String>, enabled: Boolean) {
        if (visibleIds.isEmpty()) return
        scope.launch {
            val next = setVisibleModelsEnabled(provider.catalog, visibleIds, enabled)
            preferences.setProviderModelCatalog(provider.providerId, next)
        }
    }

    fun addManualModel(provider: DesktopProviderSummary) {
        val id = manualModelInput.trim()
        if (id.isEmpty()) return
        manualModelInput = ""
        scope.launch {
            val entry = ConfiguredModelMeta(id = id, enabled = true)
            if (!provider.isCatalogPersisted) {
                preferences.setProviderModelCatalog(provider.providerId, upsertModelInCatalog(provider.catalog, entry))
            } else {
                preferences.upsertProviderModel(provider.providerId, entry)
            }
        }
    }

    fun saveMeta(provider: DesktopProviderSummary, updated: ConfiguredModelMeta, isZh: Boolean) {
        scope.launch {
            if (!provider.isCatalogPersisted) {
                preferences.setProviderModelCatalog(provider.providerId, upsertModelInCatalog(provider.catalog, updated))
            } else {
                preferences.upsertProviderModel(provider.providerId, updated)
            }
            store.persistProviderModelMeta(provider.providerId, updated)
            expandedModelId = null
            onFeedback(if (isZh) "已保存 ${updated.id} 模型参数" else "Saved parameters for ${updated.id}", false)
        }
    }

    fun removeModel(provider: DesktopProviderSummary, modelId: String) {
        if (expandedModelId == modelId) expandedModelId = null
        scope.launch {
            if (!provider.isCatalogPersisted) {
                preferences.setProviderModelCatalog(provider.providerId, removeModelFromCatalog(provider.catalog, modelId))
            } else {
                preferences.removeProviderModel(provider.providerId, modelId)
            }
        }
    }
}

/**
 * DSH `ModelListEditor` section inside an expanded Provider card:
 * Fetch Models, search filter, Select All / Deselect All, manual `+ Add model ID`,
 * and scrollable `ModelRow` list with desktop `VerticalScrollbar`.
 */
@Composable
internal fun DesktopModelListEditor(
    store: BothyStore,
    preferences: AppPreferences,
    provider: DesktopProviderSummary,
    connected: Boolean,
    onFeedback: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    val scope = rememberCoroutineScope()
    val controller = remember(store, preferences, provider.providerId) {
        ModelCatalogEditorController(store, preferences, scope, onFeedback)
    }
    val visibleModels = remember(provider.catalog, controller.filterQuery) {
        filterCatalogModels(provider.catalog, controller.filterQuery)
    }
    val visibleIds = remember(visibleModels) { visibleModels.mapTo(linkedSetOf()) { it.id } }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ModelCatalogHeaderRow(
            enabledCount = provider.enabledCount,
            totalCount = provider.catalog.size,
            fetching = controller.fetching,
            canFetch = connected && !controller.fetching,
            isZh = isZh,
            onFetch = { controller.fetchModels(provider, isZh) },
        )
        ModelCatalogFilterToolbar(
            query = controller.filterQuery,
            hasVisible = visibleModels.isNotEmpty(),
            isZh = isZh,
            onQueryChange = { controller.filterQuery = it },
            onSelectAll = { controller.setVisibleEnabled(provider, visibleIds, true) },
            onDeselectAll = { controller.setVisibleEnabled(provider, visibleIds, false) },
        )
        ModelCatalogListBox(
            models = visibleModels,
            expandedModelId = controller.expandedModelId,
            isZh = isZh,
            onToggleEnabled = { id, on -> controller.toggleEnabled(provider, id, on) },
            onToggleExpand = controller::toggleExpand,
            onSaveMeta = { meta -> controller.saveMeta(provider, meta, isZh) },
            onRemove = { id -> controller.removeModel(provider, id) },
        )
        ManualModelAddRow(controller.manualModelInput, isZh, { controller.manualModelInput = it }) {
            controller.addManualModel(provider)
        }
    }
}

@Composable
private fun ModelCatalogHeaderRow(
    enabledCount: Int,
    totalCount: Int,
    fetching: Boolean,
    canFetch: Boolean,
    isZh: Boolean,
    onFetch: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = if (isZh) "可用模型目录" else "Available Models",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.text,
            )
            Text(
                text = if (isZh) "已启用 $enabledCount / $totalCount" else "$enabledCount of $totalCount enabled",
                fontSize = 12.sp,
                color = colors.muted,
            )
        }
        DesktopActionButton(
            label = when {
                fetching -> if (isZh) "拉取中…" else "Fetching…"
                else -> if (isZh) "拉取远程模型" else "Fetch Models"
            },
            icon = Icons.Outlined.CloudDownload,
            enabled = canFetch,
            onClick = onFetch,
        )
    }
}

@Composable
private fun ModelCatalogFilterToolbar(
    query: String,
    hasVisible: Boolean,
    isZh: Boolean,
    onQueryChange: (String) -> Unit,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        DesktopTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = if (isZh) "筛选模型 ID…" else "Filter models…",
            leadingIcon = Icons.Rounded.Search,
            modifier = Modifier.weight(1f),
        )
        DesktopActionButton(label = if (isZh) "全选" else "Select all", enabled = hasVisible, subtle = true, onClick = onSelectAll)
        DesktopActionButton(label = if (isZh) "全不选" else "None", enabled = hasVisible, subtle = true, onClick = onDeselectAll)
    }
}

@Composable
private fun ModelCatalogListBox(
    models: List<ConfiguredModelMeta>,
    expandedModelId: String?,
    isZh: Boolean,
    onToggleEnabled: (String, Boolean) -> Unit,
    onToggleExpand: (String) -> Unit,
    onSaveMeta: (ConfiguredModelMeta) -> Unit,
    onRemove: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val listState = rememberLazyListState()
    val scrollbarStyle = desktopSettingsScrollbarStyle()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.bg,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        if (models.isEmpty()) {
            Text(
                text = if (isZh) "暂无匹配模型，可点击「拉取远程模型」或手动添加模型 ID。" else "No models yet. Fetch from provider or add a model ID below.",
                fontSize = 12.sp,
                color = colors.muted,
                modifier = Modifier.padding(14.dp),
            )
            return@Surface
        }
        Box(modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
            LazyColumn(state = listState, modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
                itemsIndexed(models, key = { _, item -> item.id }) { index, item ->
                    if (index > 0) HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
                    DesktopModelRow(
                        meta = item,
                        expanded = expandedModelId == item.id,
                        enabledControls = true,
                        onToggleEnabled = { on -> onToggleEnabled(item.id, on) },
                        onToggleExpand = { onToggleExpand(item.id) },
                        onSaveMeta = onSaveMeta,
                        onRemove = { onRemove(item.id) },
                    )
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                style = scrollbarStyle,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp, horizontal = 2.dp),
            )
        }
    }
}

@Composable
private fun ManualModelAddRow(
    value: String,
    isZh: Boolean,
    onValueChange: (String) -> Unit,
    onAdd: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DesktopTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = if (isZh) "手动添加模型 ID（如 deepseek-chat / gpt-5）" else "Add model ID manually (e.g. deepseek-chat)",
            monospace = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onDone = onAdd,
            modifier = Modifier.weight(1f),
        )
        DesktopActionButton(
            label = if (isZh) "添加" else "Add",
            icon = Icons.Rounded.Add,
            enabled = value.trim().isNotEmpty(),
            onClick = onAdd,
        )
    }
}
