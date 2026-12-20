package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.deleteProvider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * Crisp DSH-style configured provider card: summary header row (status dot, name, protocol pill,
 * base URL, enabled model count, expand toggle) expanding into Connection Editor + Model Catalog.
 */
@Composable
internal fun DesktopProviderCard(
    store: BothyStore,
    preferences: AppPreferences,
    provider: DesktopProviderSummary,
    expanded: Boolean,
    connected: Boolean,
    canDelete: Boolean = false,
    onToggleExpand: () -> Unit,
    onDeleted: () -> Unit = {},
    onFeedback: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }

    DesktopSettingsCard(
        modifier = modifier,
        borderColor = if (expanded) colors.border else colors.borderSubtle,
        contentPadding = PaddingValues(0.dp),
    ) {
        ProviderCardHeaderRow(provider = provider, expanded = expanded, onToggleExpand = onToggleExpand)
        if (expanded) {
            ProviderCardExpandedBody(store, preferences, provider, connected, canDelete, { confirmDelete = true }, onFeedback)
        }
    }
    if (confirmDelete) {
        DeleteProviderConfirmDialog(
            providerName = provider.displayName,
            isZh = isZh,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    val res = store.runScopedAction { store.deleteProvider(provider.providerId) }
                    if (res.value) onDeleted() else onFeedback(res.error ?: (if (isZh) "删除失败" else "Delete failed"), true)
                }
            },
        )
    }
}

@Composable
private fun ProviderCardExpandedBody(
    store: BothyStore,
    preferences: AppPreferences,
    provider: DesktopProviderSummary,
    connected: Boolean,
    canDelete: Boolean,
    onRequestDelete: () -> Unit,
    onFeedback: (String, Boolean) -> Unit,
) {
    val colors = LocalBothyColors.current
    HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
    Column(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        DesktopProviderConnectionEditor(
            store = store,
            providerId = provider.providerId,
            openedProvider = provider.provider,
            openedEndpoint = provider.endpoint,
            openedBaseUrl = provider.baseUrl,
            openedHasApiKey = provider.hasApiKey,
            fallbackModel = provider.activeModel.ifEmpty {
                provider.catalog.firstOrNull { it.enabled }?.id
                    ?: provider.catalog.firstOrNull()?.id.orEmpty()
            },
            connected = connected,
            canDelete = canDelete,
            onRequestDelete = onRequestDelete,
            onSaved = { msg -> onFeedback(msg, false) },
        )
        HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
        DesktopModelListEditor(
            store = store,
            preferences = preferences,
            provider = provider,
            connected = connected,
            onFeedback = onFeedback,
        )
    }
}

@Composable
private fun DeleteProviderConfirmDialog(
    providerName: String,
    isZh: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isZh) "移除服务商" else "Remove Provider") },
        text = {
            Text(
                if (isZh) "确定要从本机配置中移除「$providerName」吗？其余已配置的服务商不受影响。"
                else "Remove '$providerName' from local configuration? Other providers will be preserved.",
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text(if (isZh) "移除" else "Remove", color = LocalBothyColors.current.danger) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(if (isZh) "取消" else "Cancel") } },
    )
}

@Composable
private fun ProviderCardHeaderRow(
    provider: DesktopProviderSummary,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleExpand)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (provider.hasApiKey) colors.success else colors.warning),
        )
        ProviderIdentityColumn(provider = provider, modifier = Modifier.weight(1f))
        Text(
            text = if (isZh) "已启用 ${provider.enabledCount} 个模型" else "${provider.enabledCount} enabled",
            fontSize = 12.sp,
            color = colors.muted,
            maxLines = 1,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = if (expanded) (if (isZh) "收起" else "Close") else (if (isZh) "编辑" else "Edit"),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = colors.muted,
            )
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = colors.muted,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun ProviderIdentityColumn(
    provider: DesktopProviderSummary,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(
                text = provider.displayName,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val showRawProviderId = !provider.providerId.equals(provider.displayName, ignoreCase = true) &&
                provider.providerId.isNotBlank() &&
                !isShadowedGenericProvider(provider.providerId, provider.baseUrl)
            if (showRawProviderId) {
                Text(
                    text = provider.providerId,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    color = colors.tertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DesktopMetaBadge(text = protocolDisplayName(provider.endpoint))
            if (provider.isActiveProfile) {
                DesktopMetaBadge(
                    text = if (LocalAppStrings.current.isZh) "当前" else "Active",
                    accent = true,
                )
            }
        }
        if (provider.baseUrl.isNotBlank()) {
            Text(
                text = provider.baseUrl,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
