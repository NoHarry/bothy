@file:OptIn(ExperimentalLayoutApi::class)

package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.addCustomProvider
import cc.noharry.bothy.client.l10n.apiKey
import cc.noharry.bothy.client.l10n.apiKeyBlankKeepsSaved
import cc.noharry.bothy.client.l10n.baseUrl
import cc.noharry.bothy.client.l10n.editProfile
import cc.noharry.bothy.client.l10n.endpointType
import cc.noharry.bothy.client.l10n.fetchModels
import cc.noharry.bothy.client.l10n.modelId
import cc.noharry.bothy.client.l10n.profileName
import cc.noharry.bothy.client.l10n.providerOriginKeyRequired
import cc.noharry.bothy.client.l10n.providerProfileChangedError
import cc.noharry.bothy.client.l10n.providerRequiredFieldsError
import cc.noharry.bothy.client.l10n.providerType
import cc.noharry.bothy.client.protocol.UrlOrigin
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.createProvider
import cc.noharry.bothy.client.state.fetchProviderModels
import cc.noharry.bothy.client.state.saveProvider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val DEFAULT_OPENAI_BASE_URL = "https://api.openai.com/v1"

private data class ProviderFormSnapshot(
    val openedProfileId: String,
    val openedProvider: ModelProvider,
    val openedBaseUrl: String,
    val openedHasApiKey: Boolean,
    val label: String,
    val provider: ModelProvider,
    val endpoint: ProviderEndpoint,
    val baseUrl: String,
    val model: String,
    val fetchedModels: List<String>,
)

private class ProviderEditorState(
    val store: BothyStore,
    val isCreate: Boolean,
    val preset: ServiceView?,
    val initial: ProviderFormSnapshot,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    var label by mutableStateOf(initial.label)
    var provider by mutableStateOf(initial.provider)
    var endpoint by mutableStateOf(initial.endpoint)
    var baseUrl by mutableStateOf(initial.baseUrl)
    var apiKey by mutableStateOf("")
    var model by mutableStateOf(initial.model)
    var fetchedModels by mutableStateOf(initial.fetchedModels)
    var fetching by mutableStateOf(false)
    var saving by mutableStateOf(false)
    var statusMessage by mutableStateOf<String?>(null)
    var errorMessage by mutableStateOf<String?>(null)

    val requiresFreshKey: Boolean
        get() = requiresFreshProviderApiKey(
            isCreate = isCreate,
            openedHasApiKey = initial.openedHasApiKey,
            openedProvider = initial.openedProvider,
            openedBaseUrl = initial.openedBaseUrl,
            currentProvider = provider,
            currentBaseUrl = baseUrl,
        )

    fun selectProvider(next: ModelProvider) {
        provider = next
        endpoint = ProviderEndpoint.defaultFor(next)
        errorMessage = null
    }

    fun fetchModels() {
        if (requiresFreshKey && apiKey.trim().isEmpty()) {
            errorMessage = strings.providerOriginKeyRequired
            return
        }
        scope.launch { performFetchModels() }
    }

    fun save(onSuccess: () -> Unit) {
        val validationError = validateProviderSave(
            isCreate = isCreate,
            openedProfileId = initial.openedProfileId,
            activeProfileId = store.currentState.configEditor.profileId,
            baseUrl = baseUrl.trim(),
            model = model.trim(),
            apiKey = apiKey.trim(),
            requiresFreshKey = requiresFreshKey,
            strings = strings,
        )
        if (validationError != null) {
            errorMessage = validationError
            return
        }
        scope.launch { performSave(onSuccess) }
    }

    private suspend fun performFetchModels() {
        fetching = true
        statusMessage = null
        errorMessage = null
        val unsavedCredentials = isCreate || requiresFreshKey || apiKey.trim().isNotEmpty()
        try {
            val models = store.fetchProviderModels(
                profileId = initial.openedProfileId,
                provider = provider,
                baseUrl = if (unsavedCredentials) baseUrl.trim() else "",
            )
            fetchedModels = models
            if (model.trim().isEmpty() && models.isNotEmpty()) model = models.first()
            statusMessage = "${models.size} models"
        } catch (error: Throwable) {
            val raw = error.message ?: error.toString()
            errorMessage = if (unsavedCredentials && (raw.contains("401") || raw.contains("403"))) {
                if (strings.isZh) "请先保存该服务商配置，再点击拉取模型（$raw）"
                else "Save this provider first before fetching models with a new API key ($raw)"
            } else {
                raw
            }
        } finally {
            fetching = false
        }
    }

    private suspend fun performSave(onSuccess: () -> Unit) {
        saving = true
        errorMessage = null
        val failure = submitProviderSave(
            store = store,
            isCreate = isCreate,
            openedProfileId = initial.openedProfileId,
            label = label.trim(),
            provider = provider,
            endpoint = endpoint,
            baseUrl = baseUrl.trim(),
            apiKey = apiKey.trim(),
            model = model.trim(),
            strings = strings,
        )
        saving = false
        if (failure == null) onSuccess() else errorMessage = failure
    }
}

/**
 * Dialog for creating a new provider profile or editing the opened profile,
 * enforcing write-only API key origin boundaries matching `provider_editor_dialog.dart`.
 */
@Composable
fun ProviderEditorDialog(
    store: BothyStore,
    isCreate: Boolean,
    servicePreset: ServiceView? = null,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()
    val state = remember(store, isCreate, servicePreset, strings) {
        val snap = buildInitialProviderForm(store.currentState.configEditor, isCreate, servicePreset)
        ProviderEditorState(store, isCreate, servicePreset, snap, strings, scope)
    }

    AlertDialog(
        onDismissRequest = { if (!state.saving) onDismiss() },
        containerColor = colors.elevated,
        title = { Text(if (isCreate) strings.addCustomProvider else strings.editProfile) },
        text = { ProviderEditorFormFields(state = state) },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.saving) { Text(strings.cancel) }
        },
        confirmButton = {
            Button(enabled = !state.saving, onClick = { state.save(onDismiss) }) { Text(strings.save) }
        },
    )
}

@Composable
private fun ProviderEditorFormFields(state: ProviderEditorState) {
    val strings = state.strings
    val colors = LocalBothyColors.current
    val endpoints = ProviderEndpoint.options(state.provider)
    val selectedEndpoint = if (state.endpoint in endpoints) state.endpoint else endpoints.first()

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.isCreate) {
            OutlinedTextField(
                value = state.label,
                onValueChange = { state.label = it },
                enabled = !state.saving,
                singleLine = true,
                label = { Text(strings.profileName) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        SettingsDropdownField(
            label = strings.providerType,
            selectedLabel = state.provider.label,
            options = ModelProvider.entries,
            optionLabel = { it.label },
            enabled = !state.saving,
            onSelect = state::selectProvider,
        )
        SettingsDropdownField(
            label = strings.endpointType,
            selectedLabel = selectedEndpoint.label,
            options = endpoints,
            optionLabel = { it.label },
            enabled = !state.saving,
            onSelect = { state.endpoint = it },
        )
        ProviderCredentialFields(state = state)
        state.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
            Text(text = err, style = MaterialTheme.typography.bodySmall, color = colors.danger)
        }
        ProviderFetchRow(state = state)
        ProviderFetchedModelChips(state = state)
    }
}

@Composable
private fun ProviderCredentialFields(state: ProviderEditorState) {
    val strings = state.strings
    val helper = providerApiKeyHelper(state.requiresFreshKey, state.initial.openedHasApiKey, state.preset, strings)
    OutlinedTextField(
        value = state.baseUrl,
        onValueChange = { state.baseUrl = it; state.errorMessage = null },
        enabled = !state.saving,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        label = { Text(strings.baseUrl) },
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.apiKey,
        onValueChange = { state.apiKey = it; state.errorMessage = null },
        enabled = !state.saving,
        singleLine = true,
        visualTransformation = SecretMaskTransformation,
        label = { Text(strings.apiKey) },
        supportingText = helper?.let { hint -> { Text(hint, maxLines = 2) } },
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.model,
        onValueChange = { state.model = it; state.errorMessage = null },
        enabled = !state.saving,
        singleLine = true,
        label = { Text(strings.modelId) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ProviderFetchRow(state: ProviderEditorState) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = state::fetchModels, enabled = !state.fetching && !state.saving) {
            if (state.fetching) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Icon(imageVector = Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(state.strings.fetchModels)
        }
        state.statusMessage?.takeIf { it.isNotBlank() }?.let { status ->
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = LocalBothyColors.current.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ProviderFetchedModelChips(state: ProviderEditorState) {
    if (state.fetchedModels.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        state.fetchedModels.take(12).forEach { candidate ->
            FilterChip(
                selected = state.model.trim() == candidate,
                enabled = !state.saving,
                onClick = { state.model = candidate; state.errorMessage = null },
                label = { Text(candidate, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

private fun buildInitialProviderForm(
    editor: ProviderEditState,
    isCreate: Boolean,
    preset: ServiceView?,
): ProviderFormSnapshot {
    val openedId = if (isCreate) "" else editor.profileId
    val openedHasKey = !isCreate && editor.hasApiKey
    if (preset != null) return buildPresetProviderForm(editor, openedId, openedHasKey, preset)
    if (isCreate) {
        return ProviderFormSnapshot(
            openedProfileId = "",
            openedProvider = editor.provider,
            openedBaseUrl = editor.baseUrl,
            openedHasApiKey = false,
            label = "",
            provider = ModelProvider.OPENAI,
            endpoint = ProviderEndpoint.CHAT_COMPLETIONS,
            baseUrl = DEFAULT_OPENAI_BASE_URL,
            model = "",
            fetchedModels = emptyList(),
        )
    }
    return ProviderFormSnapshot(
        openedProfileId = openedId,
        openedProvider = editor.provider,
        openedBaseUrl = editor.baseUrl,
        openedHasApiKey = openedHasKey,
        label = editor.profileLabel,
        provider = editor.provider,
        endpoint = editor.endpoint,
        baseUrl = editor.baseUrl,
        model = editor.model,
        fetchedModels = editor.modelOptions,
    )
}

private fun buildPresetProviderForm(
    editor: ProviderEditState,
    openedId: String,
    openedHasKey: Boolean,
    preset: ServiceView,
): ProviderFormSnapshot {
    val firstEp = preset.endpoints.firstOrNull()
    val prov = firstEp?.endpoint?.provider ?: ModelProvider.OPENAI
    val ep = firstEp?.endpoint ?: ProviderEndpoint.defaultFor(prov)
    return ProviderFormSnapshot(
        openedProfileId = openedId,
        openedProvider = editor.provider,
        openedBaseUrl = editor.baseUrl,
        openedHasApiKey = openedHasKey,
        label = preset.label,
        provider = prov,
        endpoint = ep,
        baseUrl = firstEp?.baseUrl.orEmpty(),
        model = preset.defaultModel.ifEmpty { preset.models.firstOrNull().orEmpty() },
        fetchedModels = preset.models,
    )
}

private fun providerApiKeyHelper(
    requiresFreshKey: Boolean,
    openedHasApiKey: Boolean,
    preset: ServiceView?,
    strings: AppStrings,
): String? = when {
    requiresFreshKey -> strings.providerOriginKeyRequired
    openedHasApiKey -> strings.apiKeyBlankKeepsSaved
    else -> preset?.keyHint?.takeIf { it.isNotBlank() }
}

private fun validateProviderSave(
    isCreate: Boolean,
    openedProfileId: String,
    activeProfileId: String,
    baseUrl: String,
    model: String,
    apiKey: String,
    requiresFreshKey: Boolean,
    strings: AppStrings,
): String? = when {
    baseUrl.isEmpty() || model.isEmpty() || UrlOrigin.normalize(baseUrl) == null -> strings.providerRequiredFieldsError
    requiresFreshKey && apiKey.isEmpty() -> strings.providerOriginKeyRequired
    !isCreate && openedProfileId.isNotEmpty() && activeProfileId != openedProfileId -> strings.providerProfileChangedError
    else -> null
}

private suspend fun submitProviderSave(
    store: BothyStore,
    isCreate: Boolean,
    openedProfileId: String,
    label: String,
    provider: ModelProvider,
    endpoint: ProviderEndpoint,
    baseUrl: String,
    apiKey: String,
    model: String,
    strings: AppStrings,
): String? {
    val result = store.runScopedAction {
        if (isCreate) {
            val created = store.createProvider(
                label = label.ifEmpty { provider.label },
                provider = provider,
                endpoint = endpoint,
                apiKey = apiKey,
                model = model,
                baseUrl = baseUrl,
            )
            !created.isNullOrEmpty()
        } else {
            store.saveProvider(
                provider = provider,
                endpoint = endpoint,
                model = model,
                baseUrl = baseUrl,
                apiKey = apiKey,
                expectedProfileId = openedProfileId,
            )
        }
    }
    return if (result.value) null else (result.error ?: strings.connectionFailed)
}
