package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.refreshConfiguredProviders
import cc.noharry.bothy.client.state.refreshServices
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * 100% DSH-style Models & Providers settings pane: configured providers list, expandable
 * Connection + Enabled Models Catalog editor, and `+ Add Provider` panel with quick presets.
 * Deliberately contains ZERO active-chat-model radio picker and ZERO approval/sandbox clutter.
 */
@Composable
internal fun DesktopModelsSettingsPane(
    store: BothyStore,
    preferences: AppPreferences,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val prefs by preferences.state.collectAsState()
    val isZh = LocalAppStrings.current.isZh
    val scope = rememberCoroutineScope()
    var addOpen by remember { mutableStateOf(false) }
    var expandedProviderId by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    LaunchedEffect(state.connected) {
        if (state.connected) { store.refreshServices(); store.refreshConfiguredProviders() }
    }
    val providers = remember(state, prefs.providerModelCatalogs) { buildDesktopProviderSummaries(state, prefs.providerModelCatalogs) }
    val existingIds = remember(providers) { providers.mapTo(linkedSetOf()) { it.providerId } }

    DesktopSettingsScrollContainer(modifier = modifier) {
        ModelsPaneHeader(isZh = isZh, connected = state.connected, addOpen = addOpen) {
            addOpen = !addOpen
            if (addOpen) expandedProviderId = null
        }
        feedback?.let { (msg, isError) -> DesktopFeedbackStrip(message = msg, isError = isError) }
        if (addOpen) {
            DesktopAddProviderCard(
                store = store, services = state.services, existingProviderIds = existingIds, connected = state.connected,
                onCreated = { id, seeds ->
                    addOpen = false; expandedProviderId = id
                    seedNewProviderCatalog(scope, preferences, prefs.providerModelCatalogs, id, seeds)
                    feedback = (if (isZh) "已添加服务商 $id（原有服务商已保留）" else "Added provider $id (existing preserved)") to false
                },
                onCancel = { addOpen = false },
            )
        }
        ModelsProviderListSection(
            store, preferences, providers, expandedProviderId, addOpen, state.connected, isZh,
            onToggleExpand = { id -> addOpen = false; expandedProviderId = if (expandedProviderId == id) null else id },
            onOpenAdd = { addOpen = true },
            onDeleted = { id ->
                if (expandedProviderId == id) expandedProviderId = null
                feedback = (if (isZh) "已移除服务商 $id" else "Removed provider $id") to false
            },
            onFeedback = { msg, err -> feedback = msg to err },
        )
    }
}

@Composable
private fun ModelsPaneHeader(
    isZh: Boolean,
    connected: Boolean,
    addOpen: Boolean,
    onToggleAdd: () -> Unit,
) {
    DesktopSettingsPageHeader(
        title = if (isZh) "模型与服务商" else "Models & Providers",
        subtitle = if (isZh) "配置服务商连接，并选择在对话模型选择器中启用的模型、上下文窗口与视觉/思考能力。" else "Configure provider connections and choose enabled models, context windows, vision, and reasoning capabilities.",
        trailing = {
            DesktopActionButton(
                label = if (isZh) "添加服务商" else "Add Provider",
                icon = Icons.Rounded.Add,
                enabled = connected,
                primary = !addOpen,
                onClick = onToggleAdd,
            )
        },
    )
}

private fun seedNewProviderCatalog(
    scope: kotlinx.coroutines.CoroutineScope,
    preferences: AppPreferences,
    existingCatalogs: Map<String, List<ConfiguredModelMeta>>,
    providerId: String,
    seedModels: List<String>,
) {
    if (seedModels.isEmpty() || !existingCatalogs[providerId].isNullOrEmpty()) return
    scope.launch {
        preferences.setProviderModelCatalog(providerId, seedModels.map { ConfiguredModelMeta(id = it, enabled = true) })
    }
}

@Composable
private fun ModelsProviderListSection(
    store: BothyStore,
    preferences: AppPreferences,
    providers: List<DesktopProviderSummary>,
    expandedProviderId: String?,
    addOpen: Boolean,
    connected: Boolean,
    isZh: Boolean,
    onToggleExpand: (String) -> Unit,
    onOpenAdd: () -> Unit,
    onDeleted: (String) -> Unit,
    onFeedback: (String, Boolean) -> Unit,
) {
    if (providers.isEmpty() && !addOpen) {
        EmptyProvidersCard(connected = connected, isZh = isZh, onOpenAdd = onOpenAdd)
        return
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        providers.forEach { provider ->
            DesktopProviderCard(
                store = store,
                preferences = preferences,
                provider = provider,
                expanded = expandedProviderId == provider.providerId,
                connected = connected,
                canDelete = providers.size > 1,
                onToggleExpand = { onToggleExpand(provider.providerId) },
                onDeleted = { onDeleted(provider.providerId) },
                onFeedback = onFeedback,
            )
        }
    }
}

@Composable
private fun EmptyProvidersCard(
    connected: Boolean,
    isZh: Boolean,
    onOpenAdd: () -> Unit,
) {
    val colors = LocalBothyColors.current
    DesktopSettingsCard(contentPadding = PaddingValues(24.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (isZh) "尚未配置模型服务商" else "No model providers configured",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.text,
            )
            Text(
                text = if (isZh) "点击上方或下方按钮添加 DeepSeek、OpenAI、Anthropic 等服务商。" else "Add DeepSeek, OpenAI, Anthropic, or a custom endpoint to get started.",
                fontSize = 12.5.sp,
                color = colors.muted,
            )
            DesktopActionButton(
                label = if (isZh) "添加服务商" else "Add Provider",
                icon = Icons.Rounded.Add,
                enabled = connected,
                primary = true,
                onClick = onOpenAdd,
            )
        }
    }
}
