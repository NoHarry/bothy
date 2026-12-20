@file:OptIn(ExperimentalLayoutApi::class)

package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.cacheHitLabel
import cc.noharry.bothy.client.l10n.clearAllData
import cc.noharry.bothy.client.l10n.clearAllDataConfirm
import cc.noharry.bothy.client.l10n.clearConversations
import cc.noharry.bothy.client.l10n.clearConversationsConfirm
import cc.noharry.bothy.client.l10n.clearDataFailed
import cc.noharry.bothy.client.l10n.clearDataSuccess
import cc.noharry.bothy.client.l10n.estimatedCostLabel
import cc.noharry.bothy.client.l10n.estimatedCostPartialLabel
import cc.noharry.bothy.client.l10n.estimatedCostPartialNote
import cc.noharry.bothy.client.l10n.localDataSection
import cc.noharry.bothy.client.l10n.noUsageYet
import cc.noharry.bothy.client.l10n.settingsUsageTitle
import cc.noharry.bothy.client.l10n.totalRequestsLabel
import cc.noharry.bothy.client.l10n.totalTokensLabel
import cc.noharry.bothy.client.l10n.usageByDaySection
import cc.noharry.bothy.client.l10n.usageByModelSection
import cc.noharry.bothy.client.protocol.cacheHitPercent
import cc.noharry.bothy.client.protocol.totalTokens
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.clearData
import cc.noharry.bothy.client.state.refreshUsage
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/** Usage analytics (`usage/read`) and local data clearing (`data/clear`) matching `usage_data_screen.dart`. */
@Composable
fun UsageDataScreen(
    store: BothyStore,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var pendingClearIncludeMemory by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(state.connected) {
        if (state.connected) {
            runSettingsAction(store, snackbarHostState, strings, showFallbackWhenNoError = false) { store.refreshUsage() }
        }
    }

    val data = state.usageData ?: UsageData()
    val summary = remember(data) { aggregateUsage(data) }

    SettingsPageScaffold(
        title = strings.settingsUsageTitle,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
        actions = {
            IconButton(onClick = { scope.launch { runSettingsAction(store, snackbarHostState, strings) { store.refreshUsage() } } }) {
                Icon(imageVector = Icons.Rounded.Refresh, contentDescription = strings.refresh)
            }
        },
    ) {
        UsageSummaryCard(summary = summary, strings = strings)
        UsageByModelSection(models = summary.byModel, strings = strings)
        if (summary.sortedDays.isNotEmpty()) UsageByDaySection(summary.sortedDays, data, strings)
        LocalDataSection(
            connected = state.connected,
            strings = strings,
            onClearConversations = { pendingClearIncludeMemory = false },
            onClearAll = { pendingClearIncludeMemory = true },
        )
    }
    ClearDataConfirmDialog(
        includeMemory = pendingClearIncludeMemory,
        store = store,
        snackbarHostState = snackbarHostState,
        strings = strings,
        onDismiss = { pendingClearIncludeMemory = null },
    )
}

@Composable
private fun ClearDataConfirmDialog(
    includeMemory: Boolean?,
    store: BothyStore,
    snackbarHostState: SnackbarHostState,
    strings: AppStrings,
    onDismiss: () -> Unit,
) {
    if (includeMemory == null) return
    val scope = rememberCoroutineScope()
    SettingsConfirmDialog(
        title = if (includeMemory) strings.clearAllData else strings.clearConversations,
        body = if (includeMemory) strings.clearAllDataConfirm else strings.clearConversationsConfirm,
        confirmLabel = strings.confirm,
        cancelLabel = strings.cancel,
        destructive = true,
        onDismiss = onDismiss,
        onConfirm = {
            onDismiss()
            scope.launch {
                val ok = runSettingsAction(
                    store = store,
                    snackbarHostState = snackbarHostState,
                    strings = strings,
                    fallbackMessage = strings.clearDataFailed,
                    sentinelError = BothyStore.CLEAR_DATA_FAILED_ERROR,
                    localizedSentinelMessage = strings.clearDataFailed,
                    action = { store.clearData(includeMemory = includeMemory) },
                )
                if (ok) showRouteSnackbar(snackbarHostState, strings.clearDataSuccess)
            }
        },
    )
}

@Composable
private fun UsageSummaryCard(summary: UsageSummary, strings: AppStrings) {
    val colors = LocalBothyColors.current
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            UsageMetricTile(label = strings.totalTokensLabel, value = formatIntWithCommas(summary.total.totalTokens))
            UsageMetricTile(label = strings.totalRequestsLabel, value = formatIntWithCommas(summary.total.requests))
            UsageMetricTile(
                label = strings.cacheHitLabel,
                value = summary.total.cacheHitPercent?.let { "$it%" } ?: "—",
            )
            if (summary.hasCost) {
                UsageMetricTile(
                    label = if (summary.hasUnpricedModels) strings.estimatedCostPartialLabel else strings.estimatedCostLabel,
                    value = formatUsd(summary.totalCostUsd),
                )
            }
        }
        if (summary.hasCost && summary.hasUnpricedModels) {
            Text(
                text = strings.estimatedCostPartialNote,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

@Composable
private fun UsageMetricTile(label: String, value: String) {
    Column(modifier = Modifier.width(132.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = LocalBothyColors.current.muted)
        Text(text = value, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun UsageByModelSection(models: List<Pair<String, ModelUsage>>, strings: AppStrings) {
    SettingsSectionLabel(strings.usageByModelSection)
    if (models.isEmpty()) {
        BothyCard(modifier = Modifier.fillMaxWidth()) {
            Text(text = strings.noUsageYet, color = LocalBothyColors.current.muted)
        }
        return
    }
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        models.forEachIndexed { index, (model, usage) ->
            if (index > 0) BothyDivider()
            val cachePart = usage.cacheHitPercent?.let { " · Cache $it%" }.orEmpty()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(text = model, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "In ${formatIntWithCommas(usage.inputTokens)} · Out ${formatIntWithCommas(usage.outputTokens)}$cachePart",
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalBothyColors.current.muted,
                    )
                }
                Text(text = formatIntWithCommas(usage.totalTokens), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun UsageByDaySection(sortedDays: List<String>, data: UsageData, strings: AppStrings) {
    SettingsSectionLabel(strings.usageByDaySection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        sortedDays.take(14).forEachIndexed { index, day ->
            if (index > 0) BothyDivider()
            val sum = data.days[day].orEmpty().values.fold(ModelUsage()) { acc, item -> acc + item }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = day, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "${sum.requests} req",
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalBothyColors.current.muted,
                    )
                }
                Text(text = formatIntWithCommas(sum.totalTokens), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun LocalDataSection(
    connected: Boolean,
    strings: AppStrings,
    onClearConversations: () -> Unit,
    onClearAll: () -> Unit,
) {
    SettingsSectionLabel(strings.localDataSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        DestructiveActionRow(
            icon = Icons.Outlined.DeleteOutline,
            title = strings.clearConversations,
            enabled = connected,
            onClick = onClearConversations,
        )
        BothyDivider()
        DestructiveActionRow(
            icon = Icons.Outlined.DeleteForever,
            title = strings.clearAllData,
            enabled = connected,
            onClick = onClearAll,
        )
    }
}

@Composable
private fun DestructiveActionRow(
    icon: ImageVector,
    title: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = if (enabled) colors.danger else colors.muted)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) colors.text else colors.muted,
        )
    }
}
