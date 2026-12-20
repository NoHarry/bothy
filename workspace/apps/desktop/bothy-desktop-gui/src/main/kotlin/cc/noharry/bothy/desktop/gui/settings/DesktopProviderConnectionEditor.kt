package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.bothy.client.l10n.apiKey
import cc.noharry.bothy.client.l10n.apiKeyBlankKeepsSaved
import cc.noharry.bothy.client.l10n.baseUrl
import cc.noharry.bothy.client.l10n.providerOriginKeyRequired
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.saveProvider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class ConnectionEditorState(
    private val store: BothyStore,
    val providerId: String,
    val openedProvider: ModelProvider,
    val openedEndpoint: ProviderEndpoint,
    val openedBaseUrl: String,
    val openedHasApiKey: Boolean,
    private val scope: CoroutineScope,
) {
    var protocol by mutableStateOf(DesktopWireProtocol.from(openedProvider, openedEndpoint))
    var baseUrl by mutableStateOf(openedBaseUrl)
    var apiKey by mutableStateOf("")
    var saving by mutableStateOf(false)
    var errorMessage by mutableStateOf<String?>(null)

    val requiresFreshKey: Boolean
        get() = requiresFreshDesktopApiKey(false, openedHasApiKey, openedProvider, openedBaseUrl, protocol.provider, baseUrl)

    fun syncFromServer(provider: ModelProvider, endpoint: ProviderEndpoint, url: String) {
        protocol = DesktopWireProtocol.from(provider, endpoint)
        baseUrl = url
        apiKey = ""
        errorMessage = null
    }

    fun submit(fallbackModel: String, isZh: Boolean, onSaved: (String) -> Unit) {
        val currentState = store.currentState
        val err = validateDesktopProviderConnection(
            isCreate = false,
            openedProfileId = providerId,
            activeProfileId = currentState.configEditor.profileId,
            baseUrl = baseUrl,
            apiKey = apiKey,
            requiresFreshKey = requiresFreshKey,
            isZh = isZh,
            knownProfileIds = currentState.configuredProviders.mapTo(hashSetOf()) { it.id },
        )
        if (err != null) {
            errorMessage = err
            return
        }
        scope.launch { performSave(fallbackModel, isZh, onSaved) }
    }

    private suspend fun performSave(fallbackModel: String, isZh: Boolean, onSaved: (String) -> Unit) {
        saving = true
        errorMessage = null
        val failure = submitConnectionSave(store, providerId, protocol, baseUrl.trim(), apiKey.trim(), fallbackModel, isZh)
        saving = false
        if (failure == null) {
            apiKey = ""
            onSaved(if (isZh) "连接配置已保存" else "Connection saved")
        } else {
            errorMessage = failure
        }
    }
}

/** Inline connection editor (Protocol, Base URL, write-only API Key) inside an expanded provider card. */
@Composable
internal fun DesktopProviderConnectionEditor(
    store: BothyStore,
    providerId: String,
    openedProvider: ModelProvider,
    openedEndpoint: ProviderEndpoint,
    openedBaseUrl: String,
    openedHasApiKey: Boolean,
    fallbackModel: String,
    connected: Boolean,
    canDelete: Boolean = false,
    onRequestDelete: () -> Unit = {},
    onSaved: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    val scope = rememberCoroutineScope()
    val editor = remember(store, providerId) {
        ConnectionEditorState(store, providerId, openedProvider, openedEndpoint, openedBaseUrl, openedHasApiKey, scope)
    }
    LaunchedEffect(providerId, openedProvider, openedEndpoint, openedBaseUrl) {
        editor.syncFromServer(openedProvider, openedEndpoint, openedBaseUrl)
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ConnectionProtocolRow(protocol = editor.protocol, enabled = connected && !editor.saving, isZh = isZh) {
            editor.protocol = it
            editor.errorMessage = null
        }
        ConnectionEndpointInputs(editor = editor, enabled = connected && !editor.saving)
        editor.errorMessage?.let { DesktopFeedbackStrip(message = it, isError = true) }
        ConnectionSaveFooter(
            saving = editor.saving,
            enabled = connected && !editor.saving,
            canDelete = canDelete,
            isZh = isZh,
            onDelete = onRequestDelete,
            onSave = { editor.submit(fallbackModel, isZh, onSaved) },
        )
    }
}

@Composable
internal fun ConnectionProtocolRow(
    protocol: DesktopWireProtocol,
    enabled: Boolean,
    isZh: Boolean,
    onSelect: (DesktopWireProtocol) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(
            text = if (isZh) "接口协议" else "Protocol",
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = LocalBothyColors.current.muted,
        )
        DesktopSegmentedControl(
            options = DesktopWireProtocol.entries.map { it to it.label },
            selected = protocol,
            enabled = enabled,
            onSelect = onSelect,
        )
    }
}

@Composable
private fun ConnectionEndpointInputs(editor: ConnectionEditorState, enabled: Boolean) {
    val strings = LocalAppStrings.current
    val keyHint = when {
        editor.requiresFreshKey -> strings.providerOriginKeyRequired
        editor.openedHasApiKey -> strings.apiKeyBlankKeepsSaved
        else -> if (strings.isZh) "密钥仅保存在本机，不会回显明文" else "Stored locally (write-only)"
    }
    DesktopTextField(
        value = editor.baseUrl,
        onValueChange = { editor.baseUrl = it; editor.errorMessage = null },
        label = strings.baseUrl,
        placeholder = "https://api.openai.com/v1",
        enabled = enabled,
        monospace = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    DesktopTextField(
        value = editor.apiKey,
        onValueChange = { editor.apiKey = it; editor.errorMessage = null },
        label = strings.apiKey,
        placeholder = if (editor.openedHasApiKey) "••••••••••••" else "sk-...",
        supportingText = keyHint,
        isError = editor.requiresFreshKey && editor.apiKey.trim().isEmpty(),
        enabled = enabled,
        monospace = true,
        secret = true,
    )
}

@Composable
private fun ConnectionSaveFooter(
    saving: Boolean,
    enabled: Boolean,
    canDelete: Boolean,
    isZh: Boolean,
    onDelete: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (canDelete) Arrangement.SpaceBetween else Arrangement.End,
    ) {
        if (canDelete) {
            DesktopActionButton(
                label = if (isZh) "移除服务商" else "Remove",
                icon = Icons.Outlined.DeleteOutline,
                enabled = enabled,
                subtle = true,
                onClick = onDelete,
            )
        }
        DesktopActionButton(
            label = if (saving) (if (isZh) "保存中…" else "Saving…") else (if (isZh) "保存连接" else "Save Connection"),
            icon = if (saving) null else Icons.Rounded.Check,
            enabled = enabled,
            primary = true,
            onClick = onSave,
        )
    }
}

private suspend fun submitConnectionSave(
    store: BothyStore,
    providerId: String,
    protocol: DesktopWireProtocol,
    baseUrl: String,
    apiKey: String,
    fallbackModel: String,
    isZh: Boolean,
): String? {
    val result = store.runScopedAction {
        store.saveProvider(
            provider = protocol.provider,
            endpoint = protocol.endpoint,
            model = fallbackModel.trim(),
            baseUrl = baseUrl,
            apiKey = apiKey,
            expectedProfileId = providerId.ifEmpty { null },
        )
    }
    return if (result.value) {
        null
    } else {
        result.error ?: if (isZh) "保存连接失败，请重试。" else "Failed to save provider connection."
    }
}
