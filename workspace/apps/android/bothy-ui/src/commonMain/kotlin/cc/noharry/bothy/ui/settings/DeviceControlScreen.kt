@file:OptIn(ExperimentalLayoutApi::class)

package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.accessibilityConnectedLabel
import cc.noharry.bothy.client.l10n.accessibilityService
import cc.noharry.bothy.client.l10n.accessibilityWaitingLabel
import cc.noharry.bothy.client.l10n.androidUseStateLabel
import cc.noharry.bothy.client.l10n.calendarTool
import cc.noharry.bothy.client.l10n.devicePermissionRequestFailed
import cc.noharry.bothy.client.l10n.deviceToolsSection
import cc.noharry.bothy.client.l10n.grantPermission
import cc.noharry.bothy.client.l10n.mediaTool
import cc.noharry.bothy.client.l10n.notificationTool
import cc.noharry.bothy.client.l10n.openAccessibilitySettings
import cc.noharry.bothy.client.l10n.openAccessibilitySettingsFailed
import cc.noharry.bothy.client.l10n.openNotificationAccess
import cc.noharry.bothy.client.l10n.openNotificationAccessFailed
import cc.noharry.bothy.client.l10n.permissionGranted
import cc.noharry.bothy.client.l10n.permissionNeeded
import cc.noharry.bothy.client.l10n.screenControlDesc
import cc.noharry.bothy.client.l10n.screenControlSection
import cc.noharry.bothy.client.l10n.settingsDeviceTitle
import cc.noharry.bothy.client.protocol.DeviceToolServerIds
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.openAccessibilitySettings
import cc.noharry.bothy.client.state.openNotificationListenerSettings
import cc.noharry.bothy.client.state.refreshDeviceStatus
import cc.noharry.bothy.client.state.refreshDeviceTools
import cc.noharry.bothy.client.state.refreshMcpStatus
import cc.noharry.bothy.client.state.requestCalendarPermissions
import cc.noharry.bothy.client.state.requestNotificationPermission
import cc.noharry.bothy.client.state.setAndroidUse
import cc.noharry.bothy.client.state.setMcpEnabled
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class DeviceControlController(
    private val store: BothyStore,
    private val snackbarHostState: SnackbarHostState,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    fun refresh() {
        scope.launch { store.refreshDeviceStatus() }
        scope.launch { store.refreshDeviceTools() }
        scope.launch { store.refreshMcpStatus() }
    }

    fun toggleAndroidUse(on: Boolean) = launchAction { store.setAndroidUse(on) }

    fun toggleDeviceTool(serverId: String, on: Boolean) = launchAction { store.setMcpEnabled(serverId, on) }

    fun openAccessibility() = launchAction(
        fallback = strings.openAccessibilitySettingsFailed,
        sentinel = BothyStore.OPEN_ACCESSIBILITY_SETTINGS_FAILED_ERROR,
        localizedSentinel = strings.openAccessibilitySettingsFailed,
    ) { store.openAccessibilitySettings() }

    fun requestCalendar() = launchAction(
        fallback = strings.devicePermissionRequestFailed,
        sentinel = BothyStore.REQUEST_PERMISSION_FAILED_ERROR,
        localizedSentinel = strings.devicePermissionRequestFailed,
        showFallbackWhenNoError = false,
    ) { store.requestCalendarPermissions() }

    fun requestNotifications() = launchAction(
        fallback = strings.devicePermissionRequestFailed,
        sentinel = BothyStore.REQUEST_PERMISSION_FAILED_ERROR,
        localizedSentinel = strings.devicePermissionRequestFailed,
        showFallbackWhenNoError = false,
    ) { store.requestNotificationPermission() }

    fun openNotificationAccess() = launchAction(
        fallback = strings.openNotificationAccessFailed,
        sentinel = BothyStore.OPEN_NOTIFICATION_LISTENER_SETTINGS_FAILED_ERROR,
        localizedSentinel = strings.openNotificationAccessFailed,
    ) { store.openNotificationListenerSettings() }

    private fun launchAction(
        fallback: String? = null,
        sentinel: String? = null,
        localizedSentinel: String? = null,
        showFallbackWhenNoError: Boolean = true,
        action: suspend () -> Boolean,
    ) {
        scope.launch {
            runSettingsAction(
                store = store,
                snackbarHostState = snackbarHostState,
                strings = strings,
                fallbackMessage = fallback,
                sentinelError = sentinel,
                localizedSentinelMessage = localizedSentinel,
                showFallbackWhenNoError = showFallbackWhenNoError,
                action = action,
            )
        }
    }
}

/** Android Device & Screen Control settings matching `device_control_screen.dart` with non-Android fallback. */
@Composable
fun DeviceControlScreen(
    store: BothyStore,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val controller = remember(store, snackbarHostState, strings) {
        DeviceControlController(store, snackbarHostState, strings, scope)
    }

    LaunchedEffect(state.connected) { controller.refresh() }

    SettingsPageScaffold(
        title = strings.settingsDeviceTitle,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
        actions = {
            IconButton(onClick = controller::refresh) {
                Icon(imageVector = Icons.Rounded.Refresh, contentDescription = strings.refresh)
            }
        },
    ) {
        if (!state.deviceStatus.isAndroid) {
            NonAndroidPlatformCard(device = state.deviceStatus, strings = strings)
        }
        ScreenControlCard(state = state, strings = strings, controller = controller)
        DeviceToolsCard(state = state, strings = strings, controller = controller)
    }
}

@Composable
private fun NonAndroidPlatformCard(device: DeviceStatus, strings: AppStrings) {
    SettingsSectionLabel(strings.platformStatusSection)
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsStatusBadge(label = device.platform.uppercase(), ok = false)
            if (device.embeddedRuntime) {
                SettingsStatusBadge(label = "Embedded Runtime", ok = true)
            }
        }
        Text(
            text = strings.nonAndroidDeviceNote,
            style = MaterialTheme.typography.bodySmall,
            color = LocalBothyColors.current.muted,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun ScreenControlCard(
    state: BothyState,
    strings: AppStrings,
    controller: DeviceControlController,
) {
    val device = state.deviceStatus
    val androidUse = state.preferences.androidUse
    val accessibilityStatus = when {
        device.accessibilityConnected -> strings.accessibilityConnectedLabel
        device.accessibilityEnabled -> strings.accessibilityWaitingLabel
        else -> strings.disabled
    }
    SettingsSectionLabel(strings.screenControlSection)
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        SettingsSwitchRow(
            title = strings.screenControlSection,
            subtitle = strings.screenControlDesc,
            checked = androidUse.enabled,
            enabled = state.connected && (device.isAndroid || device.androidUseSupported),
            padding = PaddingValues(0.dp),
            onCheckedChange = controller::toggleAndroidUse,
        )
        FlowRow(
            modifier = Modifier.padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SettingsStatusBadge(
                label = strings.androidUseStateLabel(androidUse.state),
                ok = androidUse.state == AndroidUseState.CONNECTED,
            )
            SettingsStatusBadge(
                label = "${strings.accessibilityService}: $accessibilityStatus",
                ok = device.accessibilityConnected || device.accessibilityEnabled,
            )
        }
        FilledTonalButton(
            onClick = controller::openAccessibility,
            enabled = device.isAndroid,
            modifier = Modifier.padding(top = 12.dp),
        ) {
            Icon(imageVector = Icons.Rounded.AccessibilityNew, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(strings.openAccessibilitySettings)
        }
    }
}

@Composable
private fun DeviceToolsCard(
    state: BothyState,
    strings: AppStrings,
    controller: DeviceControlController,
) {
    val device = state.deviceStatus
    val rows = buildDeviceToolRows(state, strings, controller)
    SettingsSectionLabel(strings.deviceToolsSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        rows.forEachIndexed { index, row ->
            if (index > 0) BothyDivider()
            val provider = state.mcpProviders.findProvider(row.serverId)
            DeviceCapabilityTile(
                icon = row.icon,
                title = state.mcpStatus.titles[row.serverId] ?: row.fallbackTitle,
                enabled = provider?.enabled == true,
                toggleEnabled = state.connected && provider != null,
                permissionOk = row.permissionOk,
                actionEnabled = device.isAndroid,
                actionLabel = row.actionLabel,
                strings = strings,
                onToggle = { controller.toggleDeviceTool(row.serverId, it) },
                onAction = row.onAction,
            )
        }
    }
}

private fun buildDeviceToolRows(
    state: BothyState,
    strings: AppStrings,
    controller: DeviceControlController,
): List<DeviceToolRowModel> {
    val device = state.deviceStatus
    val mediaGranted = if (device.isAndroid) device.notificationListenerEnabled else state.mcpStatus.mediaAccess
    return listOf(
        DeviceToolRowModel(
            serverId = DeviceToolServerIds.CALENDAR,
            icon = Icons.Outlined.CalendarToday,
            fallbackTitle = strings.calendarTool,
            permissionOk = device.calendarPermissionGranted,
            actionLabel = strings.grantPermission,
            onAction = controller::requestCalendar,
        ),
        DeviceToolRowModel(
            serverId = DeviceToolServerIds.NOTIFICATIONS,
            icon = Icons.Outlined.Notifications,
            fallbackTitle = strings.notificationTool,
            permissionOk = device.notificationPermissionGranted,
            actionLabel = strings.grantPermission,
            onAction = controller::requestNotifications,
        ),
        DeviceToolRowModel(
            serverId = DeviceToolServerIds.MEDIA,
            icon = Icons.Outlined.MusicNote,
            fallbackTitle = strings.mediaTool,
            permissionOk = mediaGranted,
            actionLabel = strings.openNotificationAccess,
            onAction = controller::openNotificationAccess,
        ),
    )
}

private data class DeviceToolRowModel(
    val serverId: String,
    val icon: ImageVector,
    val fallbackTitle: String,
    val permissionOk: Boolean,
    val actionLabel: String,
    val onAction: () -> Unit,
)

@Composable
private fun DeviceCapabilityTile(
    icon: ImageVector,
    title: String,
    enabled: Boolean,
    toggleEnabled: Boolean,
    permissionOk: Boolean,
    actionEnabled: Boolean,
    actionLabel: String,
    strings: AppStrings,
    onToggle: (Boolean) -> Unit,
    onAction: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(imageVector = icon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                modifier = Modifier.weight(1f),
            )
            Switch(checked = enabled, onCheckedChange = onToggle, enabled = toggleEnabled)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingsStatusBadge(
                label = if (permissionOk) strings.permissionGranted else strings.permissionNeeded,
                ok = permissionOk,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (!permissionOk) {
                OutlinedButton(onClick = onAction, enabled = actionEnabled) { Text(actionLabel) }
            }
        }
    }
}

private fun List<McpProviderState>.findProvider(id: String): McpProviderState? = firstOrNull { it.id == id }
