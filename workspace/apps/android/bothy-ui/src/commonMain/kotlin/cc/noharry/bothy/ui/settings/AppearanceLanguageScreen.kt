package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.languageEn
import cc.noharry.bothy.client.l10n.languageSection
import cc.noharry.bothy.client.l10n.languageSystem
import cc.noharry.bothy.client.l10n.languageZh
import cc.noharry.bothy.client.l10n.reconnectNow
import cc.noharry.bothy.client.l10n.settingsAppearanceTitle
import cc.noharry.bothy.client.l10n.tcpHostLabel
import cc.noharry.bothy.client.l10n.tcpPortLabel
import cc.noharry.bothy.client.l10n.themeDark
import cc.noharry.bothy.client.l10n.themeLight
import cc.noharry.bothy.client.l10n.themeSection
import cc.noharry.bothy.client.l10n.themeSystem
import cc.noharry.bothy.client.l10n.transportEmbedded
import cc.noharry.bothy.client.l10n.transportTcp
import cc.noharry.bothy.client.state.AppLanguage
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.AppThemeMode
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * Appearance (System/Light/Dark), Language (System/中文/English), and Local In-Process vs
 * Remote TCP transport settings backed by [AppPreferences].
 */
@Composable
fun AppearanceLanguageScreen(
    store: BothyStore,
    preferences: AppPreferences,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val prefs by preferences.state.collectAsState()
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    SettingsPageScaffold(
        title = strings.settingsAppearanceTitle,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
    ) {
        ThemeSelectionSection(prefs.themeMode, strings, preferences::setThemeMode)
        LanguageSelectionSection(prefs.language, strings) { language ->
            preferences.setLanguage(language)
            if (state.connected) {
                scope.launch { runSettingsAction(store, snackbarHostState, strings) { store.notifyLanguageChanged() } }
            }
        }
        TransportSettingsSection(
            prefs = prefs,
            strings = strings,
            onApplyAndReconnect = { kind, host, portText ->
                scope.launch {
                    applyTransportAndReconnect(prefs, kind, host, portText, preferences, store, snackbarHostState, strings)
                }
            },
        )
    }
}

@Composable
private fun ThemeSelectionSection(
    current: AppThemeMode,
    strings: AppStrings,
    onSelect: (AppThemeMode) -> Unit,
) {
    SettingsSectionLabel(strings.themeSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        SettingsRadioRow(strings.themeSystem, current == AppThemeMode.SYSTEM) { onSelect(AppThemeMode.SYSTEM) }
        BothyDivider()
        SettingsRadioRow(strings.themeLight, current == AppThemeMode.LIGHT) { onSelect(AppThemeMode.LIGHT) }
        BothyDivider()
        SettingsRadioRow(strings.themeDark, current == AppThemeMode.DARK) { onSelect(AppThemeMode.DARK) }
    }
}

@Composable
private fun LanguageSelectionSection(
    current: AppLanguage,
    strings: AppStrings,
    onSelect: (AppLanguage) -> Unit,
) {
    SettingsSectionLabel(strings.languageSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        SettingsRadioRow(strings.languageSystem, current == AppLanguage.SYSTEM) { onSelect(AppLanguage.SYSTEM) }
        BothyDivider()
        SettingsRadioRow(strings.languageZh, current == AppLanguage.ZH) { onSelect(AppLanguage.ZH) }
        BothyDivider()
        SettingsRadioRow(strings.languageEn, current == AppLanguage.EN) { onSelect(AppLanguage.EN) }
    }
}

@Composable
private fun TransportSettingsSection(
    prefs: AppPreferencesSnapshot,
    strings: AppStrings,
    onApplyAndReconnect: (kind: TransportKind, host: String, portText: String) -> Unit,
) {
    var selectedKind by remember { mutableStateOf(prefs.transportKind) }
    var host by remember { mutableStateOf(prefs.tcpHost) }
    var portText by remember { mutableStateOf(prefs.tcpPort.toString()) }
    LaunchedEffect(prefs.transportKind, prefs.tcpHost, prefs.tcpPort) {
        selectedKind = prefs.transportKind
        host = prefs.tcpHost
        portText = prefs.tcpPort.toString()
    }

    SettingsSectionLabel(strings.transportSectionTitle)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        SettingsRadioRow(strings.transportEmbedded, selectedKind == TransportKind.EMBEDDED) {
            selectedKind = TransportKind.EMBEDDED
        }
        BothyDivider()
        SettingsRadioRow(strings.transportTcp, selectedKind == TransportKind.TCP) {
            selectedKind = TransportKind.TCP
        }
        TransportTcpFormBody(
            isTcp = selectedKind == TransportKind.TCP,
            host = host,
            portText = portText,
            strings = strings,
            onHostChange = { host = it },
            onPortChange = { portText = it },
            onReconnect = { onApplyAndReconnect(selectedKind, host, portText) },
        )
    }
}

@Composable
private fun TransportTcpFormBody(
    isTcp: Boolean,
    host: String,
    portText: String,
    strings: AppStrings,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onReconnect: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = strings.transportRemoteHint,
            style = MaterialTheme.typography.bodySmall,
            color = LocalBothyColors.current.muted,
        )
        if (isTcp) {
            OutlinedTextField(
                value = host,
                onValueChange = onHostChange,
                singleLine = true,
                label = { Text(strings.tcpHostLabel) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = onPortChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                label = { Text(strings.tcpPortLabel) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Button(onClick = onReconnect, modifier = Modifier.fillMaxWidth()) {
            Text(strings.reconnectNow)
        }
    }
}

private suspend fun applyTransportAndReconnect(
    prefs: AppPreferencesSnapshot,
    kind: TransportKind,
    host: String,
    portText: String,
    preferences: AppPreferences,
    store: BothyStore,
    snackbarHostState: SnackbarHostState,
    strings: AppStrings,
) {
    var validatedHost = prefs.tcpHost
    var validatedPort: Int? = prefs.tcpPort
    if (kind == TransportKind.TCP) {
        validatedHost = host.trim()
        validatedPort = portText.trim().toIntOrNull()
        if (validatedHost.isEmpty()) {
            showRouteSnackbar(snackbarHostState, strings.invalidHostError)
            return
        }
        if (validatedPort == null || validatedPort !in 1..65535) {
            showRouteSnackbar(snackbarHostState, strings.invalidPortError)
            return
        }
    }
    val changed = hasTransportConfigChanged(prefs, kind, validatedHost, validatedPort)
    if (changed) {
        if (kind == TransportKind.TCP) {
            preferences.setTransportConfig(kind = TransportKind.TCP, host = validatedHost, port = validatedPort)
        } else {
            preferences.setTransportConfig(kind = TransportKind.EMBEDDED)
        }
        showRouteSnackbar(snackbarHostState, strings.reconnectSubmitted)
    } else {
        showRouteSnackbar(snackbarHostState, strings.reconnectSubmitted)
        store.connect()
    }
}
