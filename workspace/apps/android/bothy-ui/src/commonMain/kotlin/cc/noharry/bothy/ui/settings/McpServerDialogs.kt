@file:OptIn(ExperimentalMaterial3Api::class)

package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.McpSecretsView
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.protocol.McpToolsView
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.addMcpServer
import cc.noharry.bothy.client.l10n.mcpClearSecretsHint
import cc.noharry.bothy.client.l10n.mcpClearSecretsLabel
import cc.noharry.bothy.client.l10n.mcpHeaders
import cc.noharry.bothy.client.l10n.mcpName
import cc.noharry.bothy.client.l10n.mcpOriginSecretsRequired
import cc.noharry.bothy.client.l10n.mcpRequiredFieldsError
import cc.noharry.bothy.client.l10n.mcpSavedHeadersHint
import cc.noharry.bothy.client.l10n.mcpSavedTokenHint
import cc.noharry.bothy.client.l10n.mcpToken
import cc.noharry.bothy.client.l10n.mcpUrl
import cc.noharry.bothy.client.l10n.noToolsExposed
import cc.noharry.bothy.client.protocol.UrlOrigin
import cc.noharry.bothy.client.protocol.describe
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.listMcpTools
import cc.noharry.bothy.client.state.saveMcpServer
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.BothySheetHandle
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class McpEditorState(
    private val store: BothyStore,
    val existing: McpServer?,
    val existingSecrets: McpSecretsView,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    var label by mutableStateOf(existing?.label.orEmpty())
    var url by mutableStateOf(existing?.url.orEmpty())
    var token by mutableStateOf("")
    var headers by mutableStateOf("")
    var clearSecrets by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var errorMessage by mutableStateOf<String?>(null)

    val originChanged: Boolean get() = isMcpOriginChanged(existing?.url, url)

    fun save(onSuccess: () -> Unit) {
        val trimmedLabel = label.trim()
        val trimmedUrl = url.trim()
        val trimmedToken = token.trim()
        val trimmedHeaders = headers.trim()
        val validationError = validateMcpForm(
            existing = existing,
            label = trimmedLabel,
            url = trimmedUrl,
            originChanged = originChanged,
            clearSecrets = clearSecrets,
            hasReplacement = trimmedToken.isNotEmpty() || trimmedHeaders.isNotEmpty(),
            strings = strings,
        )
        if (validationError != null) {
            errorMessage = validationError
            return
        }
        scope.launch { performSave(trimmedLabel, trimmedUrl, trimmedToken, trimmedHeaders, onSuccess) }
    }

    private suspend fun performSave(
        trimmedLabel: String,
        trimmedUrl: String,
        trimmedToken: String,
        trimmedHeaders: String,
        onSuccess: () -> Unit,
    ) {
        saving = true
        errorMessage = null
        val draft = McpServerDraft(
            id = existing?.id,
            label = trimmedLabel,
            kind = McpServerKind.HTTP,
            url = trimmedUrl,
            token = trimmedToken,
            headers = trimmedHeaders,
            clearSecrets = clearSecrets,
        )
        val scoped = store.runScopedAction { store.saveMcpServer(draft) }
        saving = false
        val finding = scoped.value.error
        if (finding == null) {
            onSuccess()
        } else {
            errorMessage = finding.describe().ifBlank { scoped.error ?: strings.connectionFailed }
        }
    }
}

/** Add/edit MCP server dialog enforcing cross-origin credential protection. */
@Composable
fun McpServerEditorDialog(
    store: BothyStore,
    existing: McpServer?,
    existingSecrets: McpSecretsView,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val state = remember(store, existing, existingSecrets, strings) {
        McpEditorState(store, existing, existingSecrets, strings, scope)
    }

    AlertDialog(
        onDismissRequest = { if (!state.saving) onDismiss() },
        containerColor = colors.elevated,
        title = { Text(if (existing == null) strings.addMcpServer else strings.edit) },
        text = { McpServerEditorFields(state = state) },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.saving) { Text(strings.cancel) }
        },
        confirmButton = {
            Button(enabled = !state.saving, onClick = { state.save(onDismiss) }) { Text(strings.save) }
        },
    )
}

@Composable
private fun McpServerEditorFields(state: McpEditorState) {
    val strings = state.strings
    val colors = LocalBothyColors.current
    val tokenHint = if (state.existingSecrets.token && !state.originChanged) strings.mcpSavedTokenHint else null
    val headersHint = if (state.existingSecrets.headers > 0 && !state.originChanged) {
        strings.mcpSavedHeadersHint(state.existingSecrets.headers)
    } else {
        null
    }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = state.label,
            onValueChange = { state.label = it; state.errorMessage = null },
            enabled = !state.saving,
            singleLine = true,
            label = { Text(strings.mcpName) },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = state.url,
            onValueChange = { state.url = it; state.errorMessage = null },
            enabled = !state.saving,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            label = { Text(strings.mcpUrl) },
            modifier = Modifier.fillMaxWidth(),
        )
        McpSecretInputs(state = state, tokenHint = tokenHint, headersHint = headersHint)
        if (state.existing != null) {
            McpClearSecretsRow(state = state)
        }
        state.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, style = MaterialTheme.typography.bodySmall, color = colors.danger)
        }
    }
}

@Composable
private fun McpSecretInputs(state: McpEditorState, tokenHint: String?, headersHint: String?) {
    val strings = state.strings
    OutlinedTextField(
        value = state.token,
        onValueChange = { state.token = it; state.errorMessage = null },
        enabled = !state.saving,
        singleLine = true,
        visualTransformation = SecretMaskTransformation,
        label = { Text(strings.mcpToken) },
        supportingText = tokenHint?.let { hint -> { Text(hint) } },
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.headers,
        onValueChange = { state.headers = it; state.errorMessage = null },
        enabled = !state.saving,
        minLines = 2,
        maxLines = 4,
        label = { Text(strings.mcpHeaders) },
        supportingText = headersHint?.let { hint -> { Text(hint) } },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun McpClearSecretsRow(state: McpEditorState) {
    val strings = state.strings
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !state.saving) {
                state.clearSecrets = !state.clearSecrets
                state.errorMessage = null
            }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = state.clearSecrets,
            onCheckedChange = { checked ->
                state.clearSecrets = checked
                state.errorMessage = null
            },
            enabled = !state.saving,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(text = strings.mcpClearSecretsLabel, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = if (state.originChanged) strings.mcpOriginSecretsRequired else strings.mcpClearSecretsHint,
                style = MaterialTheme.typography.bodySmall,
                color = LocalBothyColors.current.muted,
            )
        }
    }
}

/** Modal sheet inspecting tools exposed live by an MCP provider. */
@Composable
fun McpInspectToolsDialog(
    store: BothyStore,
    providerId: String,
    label: String,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    var loading by remember(providerId) { mutableStateOf(true) }
    var view by remember(providerId) { mutableStateOf<McpToolsView?>(null) }
    var error by remember(providerId) { mutableStateOf<String?>(null) }

    LaunchedEffect(providerId) {
        loading = true
        error = null
        try {
            view = store.listMcpTools(providerId)
        } catch (t: Throwable) {
            error = t.message ?: t.toString()
        } finally {
            loading = false
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.elevated,
        dragHandle = { BothySheetHandle(modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) },
    ) {
        McpInspectToolsBody(label = label, loading = loading, view = view, error = error, strings = strings)
    }
}

@Composable
private fun McpInspectToolsBody(
    label: String,
    loading: Boolean,
    view: McpToolsView?,
    error: String?,
    strings: AppStrings,
) {
    val tools = view?.tools.orEmpty()
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = label, style = MaterialTheme.typography.titleLarge)
        when {
            loading -> Box(modifier = Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            error != null -> Text(text = error, style = MaterialTheme.typography.bodyMedium)
            view?.unavailable != null -> Text(text = view.unavailable!!.describe(), style = MaterialTheme.typography.bodyMedium)
            tools.isEmpty() -> Text(text = strings.noToolsExposed, style = MaterialTheme.typography.bodyMedium)
            else -> Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
            ) {
                tools.forEachIndexed { index, tool ->
                    if (index > 0) BothyDivider(modifier = Modifier.padding(vertical = 8.dp))
                    Text(text = tool.title.ifEmpty { tool.name }, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = tool.description.ifEmpty { tool.name },
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalBothyColors.current.muted,
                    )
                }
            }
        }
    }
}

private fun validateMcpForm(
    existing: McpServer?,
    label: String,
    url: String,
    originChanged: Boolean,
    clearSecrets: Boolean,
    hasReplacement: Boolean,
    strings: AppStrings,
): String? = when {
    label.isEmpty() || UrlOrigin.normalize(url) == null -> strings.mcpRequiredFieldsError
    existing != null && originChanged && !clearSecrets && !hasReplacement -> strings.mcpOriginSecretsRequired
    else -> null
}
