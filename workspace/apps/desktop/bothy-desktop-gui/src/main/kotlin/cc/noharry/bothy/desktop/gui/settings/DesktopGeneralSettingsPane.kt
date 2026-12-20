package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.reconnectNow
import cc.noharry.bothy.client.l10n.tcpHostLabel
import cc.noharry.bothy.client.l10n.tcpPortLabel
import cc.noharry.bothy.client.state.AppLanguage
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.AppThemeMode
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * Desktop General settings tab: clean hairline-divided Theme, Language, and Embedded vs Remote TCP
 * connection rows preserving single-owner reconnect discipline with `DesktopWorkbenchApp`.
 */
@Composable
internal fun DesktopGeneralSettingsPane(
    store: BothyStore,
    preferences: AppPreferences,
    modifier: Modifier = Modifier,
) {
    val prefs by preferences.state.collectAsState()
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    DesktopSettingsScrollContainer(modifier = modifier) {
        DesktopSettingsPageHeader(
            title = if (strings.isZh) "通用" else "General",
            subtitle = if (strings.isZh) "外观主题、显示语言与本地 / 远程服务连接设置。" else "Configure appearance, display language, and server connection.",
        )
        feedback?.let { (msg, isError) -> DesktopFeedbackStrip(message = msg, isError = isError) }
        AppearanceAndLanguageSection(
            prefs = prefs,
            isZh = strings.isZh,
            onSelectTheme = { preferences.setThemeMode(it) },
            onSelectLanguage = { lang ->
                preferences.setLanguage(lang)
                if (state.connected) scope.launch { store.notifyLanguageChanged() }
            },
        )
        DesktopConnectionSection(
            state = state,
            prefs = prefs,
            strings = strings,
            onApply = { kind, host, portText ->
                scope.launch {
                    feedback = applyDesktopTransport(prefs, kind, host, portText, preferences, store, strings.isZh)
                }
            },
        )
    }
}

@Composable
private fun AppearanceAndLanguageSection(
    prefs: AppPreferencesSnapshot,
    isZh: Boolean,
    onSelectTheme: (AppThemeMode) -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DesktopSettingsSectionLabel(
            text = if (isZh) "外观与语言" else "Appearance & Language",
            modifier = Modifier.padding(bottom = 8.dp),
        )
        DesktopHairlineSettingRow(
            title = if (isZh) "主题外观" else "Theme",
            subtitle = if (isZh) "跟随系统外观或固定浅色 / 深色主题" else "Match OS appearance or select light / dark mode",
        ) {
            DesktopSegmentedControl(
                options = listOf(
                    AppThemeMode.SYSTEM to if (isZh) "跟随系统" else "System",
                    AppThemeMode.LIGHT to if (isZh) "浅色" else "Light",
                    AppThemeMode.DARK to if (isZh) "深色" else "Dark",
                ),
                selected = prefs.themeMode,
                onSelect = onSelectTheme,
            )
        }
        DesktopHairlineSettingRow(
            title = if (isZh) "显示语言" else "Language",
            subtitle = if (isZh) "界面文本、菜单与提示语语言" else "Language for menus, labels, and prompts",
        ) {
            DesktopSegmentedControl(
                options = listOf(
                    AppLanguage.SYSTEM to if (isZh) "自动" else "Auto",
                    AppLanguage.ZH to "中文",
                    AppLanguage.EN to "EN",
                ),
                selected = prefs.language,
                onSelect = onSelectLanguage,
            )
        }
    }
}

@Composable
private fun DesktopConnectionSection(
    state: BothyState,
    prefs: AppPreferencesSnapshot,
    strings: AppStrings,
    onApply: (TransportKind, String, String) -> Unit,
) {
    var kind by remember { mutableStateOf(prefs.transportKind) }
    var host by remember { mutableStateOf(prefs.tcpHost) }
    var portText by remember { mutableStateOf(prefs.tcpPort.toString()) }
    LaunchedEffect(prefs.transportKind, prefs.tcpHost, prefs.tcpPort) {
        kind = prefs.transportKind
        host = prefs.tcpHost
        portText = prefs.tcpPort.toString()
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        DesktopSettingsSectionLabel(if (strings.isZh) "服务连接" else "Connection", modifier = Modifier.padding(bottom = 8.dp))
        DesktopHairlineSettingRow(
            title = if (strings.isZh) "运行状态" else "Status",
            subtitle = if (strings.isZh) "当前桌面端连接的 Bothy 后端进程状态" else "Current Bothy backend connection status",
        ) { ConnectionStatusPill(state = state, isZh = strings.isZh) }
        DesktopHairlineSettingRow(
            title = if (strings.isZh) "连接模式" else "Transport Mode",
            subtitle = if (strings.isZh) "使用本机内置引擎或接入远程 TCP 服务" else "Use embedded local runtime or connect via remote TCP",
        ) {
            DesktopSegmentedControl(
                options = listOf(
                    TransportKind.EMBEDDED to if (strings.isZh) "本地内置" else "Local",
                    TransportKind.TCP to if (strings.isZh) "远程 TCP" else "Remote TCP",
                ),
                selected = kind,
                onSelect = { kind = it },
            )
        }
        if (kind == TransportKind.TCP) {
            TcpEndpointInputsRow(host, portText, strings, onHostChange = { host = it }, onPortChange = { portText = it })
        }
        ConnectionApplyFooter(label = strings.reconnectNow, onApply = { onApply(kind, host, portText) })
    }
}

@Composable
private fun ConnectionApplyFooter(label: String, onApply: () -> Unit) {
    HorizontalDivider(thickness = 1.dp, color = LocalBothyColors.current.borderSubtle)
    Row(modifier = Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
        DesktopActionButton(label = label, icon = Icons.Rounded.Refresh, primary = true, onClick = onApply)
    }
}

@Composable
private fun ConnectionStatusPill(state: BothyState, isZh: Boolean) {
    val colors = LocalBothyColors.current
    val dotColor = when (state.connectionPhase) {
        ConnectionPhase.CONNECTED -> colors.success
        ConnectionPhase.CONNECTING -> colors.warning
        ConnectionPhase.ERROR -> colors.danger
        ConnectionPhase.DISCONNECTED -> colors.tertiary
    }
    val statusText = when (state.connectionPhase) {
        ConnectionPhase.CONNECTED -> if (isZh) "已连接" else "Connected"
        ConnectionPhase.CONNECTING -> if (isZh) "连接中…" else "Connecting…"
        ConnectionPhase.ERROR -> if (isZh) "连接失败" else "Error"
        ConnectionPhase.DISCONNECTED -> if (isZh) "未连接" else "Disconnected"
    }
    val serverSuffix = listOf(state.serverInfo.name, state.serverInfo.version)
        .filter { it.isNotBlank() }
        .joinToString(" ")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Text(text = statusText, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.text)
        if (serverSuffix.isNotEmpty()) {
            Text(text = "· $serverSuffix", fontSize = 12.sp, color = colors.muted)
        }
    }
}

@Composable
private fun TcpEndpointInputsRow(
    host: String,
    portText: String,
    strings: AppStrings,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DesktopTextField(
            value = host,
            onValueChange = onHostChange,
            label = strings.tcpHostLabel,
            placeholder = "127.0.0.1",
            monospace = true,
            modifier = Modifier.weight(2f),
        )
        DesktopTextField(
            value = portText,
            onValueChange = onPortChange,
            label = strings.tcpPortLabel,
            placeholder = "8080",
            monospace = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.width(120.dp),
        )
    }
}

/**
 * Persists transport changes without double-connecting: when the tuple changes, `DesktopWorkbenchApp`'s
 * single-owner `DesktopTransportReconnectEffect` handles reconnection; otherwise reconnects explicitly.
 */
private suspend fun applyDesktopTransport(
    prefs: AppPreferencesSnapshot,
    kind: TransportKind,
    host: String,
    portText: String,
    preferences: AppPreferences,
    store: BothyStore,
    isZh: Boolean,
): Pair<String, Boolean> {
    var validatedHost = prefs.tcpHost
    var validatedPort: Int? = prefs.tcpPort
    if (kind == TransportKind.TCP) {
        val (parsed, error) = validateDesktopTcpTarget(host, portText, isZh)
        if (error != null || parsed == null) return (error ?: "Invalid TCP target") to true
        validatedHost = parsed.first
        validatedPort = parsed.second
    }
    val changed = hasDesktopTransportChanged(prefs, kind, validatedHost, validatedPort)
    if (changed) {
        if (kind == TransportKind.TCP) {
            preferences.setTransportConfig(kind = TransportKind.TCP, host = validatedHost, port = validatedPort)
        } else {
            preferences.setTransportConfig(kind = TransportKind.EMBEDDED)
        }
    } else {
        store.connect()
    }
    val okMsg = if (isZh) "已保存连接配置，正在重连…" else "Transport saved. Reconnecting…"
    return okMsg to false
}
