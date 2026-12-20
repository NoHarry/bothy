@file:OptIn(ExperimentalMaterial3Api::class)

package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.ModelSettingsView
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.parseContextWindow
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.contextWindowHint
import cc.noharry.bothy.client.l10n.contextWindowInvalidError
import cc.noharry.bothy.client.l10n.contextWindowLabel
import cc.noharry.bothy.client.l10n.modelParameters
import cc.noharry.bothy.client.l10n.visionInputLabel
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.fetchModelSettings
import cc.noharry.bothy.client.state.saveModelSettings
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.BothySheetHandle
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private class ModelParametersState(
    private val store: BothyStore,
    val openedProfile: ProviderEditState,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    var rows by mutableStateOf<List<ModelSettingsView>>(emptyList())
    val windowTexts = mutableStateMapOf<String, String>()
    val windowErrors = mutableStateMapOf<String, String>()
    var loading by mutableStateOf(true)
    var unsupported by mutableStateOf(store.currentState.modelSettingsSupported == false)
    var loadError by mutableStateOf<String?>(null)
    var saving by mutableStateOf(false)
    var saveError by mutableStateOf<String?>(null)

    suspend fun load() {
        loading = true
        loadError = null
        saveError = null
        if (store.currentState.modelSettingsSupported == false) {
            unsupported = true
            loading = false
            return
        }
        val models = collectEditableModels(openedProfile)
        if (models.isEmpty()) {
            rows = emptyList()
            loading = false
            return
        }
        val scoped = store.runScopedAction { store.fetchModelSettings(models, profile = openedProfile) }
        applyFetchResult(scoped.value, scoped.error)
    }

    fun retryLoad() {
        scope.launch { load() }
    }

    fun updateWindow(model: String, value: String) {
        windowTexts[model] = value
        windowErrors.remove(model)
        saveError = null
    }

    fun updateVision(index: Int, enabled: Boolean) {
        rows = rows.toMutableList().apply { this[index] = this[index].copy(imageInput = enabled) }
    }

    fun save(onSuccess: () -> Unit) {
        val validated = validateModelParameterRows(rows, windowTexts, strings)
        if (validated.errors.isNotEmpty()) {
            windowErrors.clear()
            windowErrors.putAll(validated.errors)
            saveError = strings.contextWindowInvalidError
            return
        }
        scope.launch { performSave(validated.updated, onSuccess) }
    }

    private fun applyFetchResult(fetched: List<ModelSettingsView>?, error: String?) {
        if (fetched != null) {
            unsupported = false
            rows = fetched
            windowTexts.clear()
            fetched.forEach { row -> windowTexts[row.model] = row.windowOverride?.toString().orEmpty() }
        } else if (isModelSettingsUnsupported(store.currentState.modelSettingsSupported, error)) {
            unsupported = true
        } else {
            loadError = error?.takeIf { it.isNotBlank() } ?: strings.connectionFailed
        }
        loading = false
    }

    private suspend fun performSave(updated: List<ModelSettingsView>, onSuccess: () -> Unit) {
        saving = true
        windowErrors.clear()
        saveError = null
        val result = store.runScopedAction { store.saveModelSettings(updated, profile = openedProfile) }
        saving = false
        if (result.value) {
            onSuccess()
        } else if (isModelSettingsUnsupported(store.currentState.modelSettingsSupported, result.error)) {
            unsupported = true
            saveError = strings.modelSettingsUnsupportedNote
        } else {
            saveError = result.error?.takeIf { it.isNotBlank() } ?: strings.connectionFailed
        }
    }
}

/**
 * Bottom sheet editing per-model Context Window & Vision (`modelSettings/read` & `modelSettings/save`),
 * surfacing real server failures inline and hiding unsupported controls truthfully.
 */
@Composable
fun ModelParametersSheet(
    store: BothyStore,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val sheetState = remember(store, strings) {
        ModelParametersState(store, store.currentState.configEditor, strings, scope)
    }

    LaunchedEffect(sheetState) { sheetState.load() }

    ModalBottomSheet(
        onDismissRequest = { if (!sheetState.saving) onDismiss() },
        containerColor = colors.elevated,
        dragHandle = { BothySheetHandle(modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) },
    ) {
        ModelParametersSheetBody(
            state = sheetState,
            onSave = { sheetState.save(onDismiss) },
            onClose = onDismiss,
        )
    }
}

@Composable
private fun ModelParametersSheetBody(
    state: ModelParametersState,
    onSave: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = state.strings.modelParameters, style = MaterialTheme.typography.titleLarge)
        when {
            state.loading -> Box(modifier = Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            state.unsupported -> ModelParametersUnsupportedBody(state.strings, onClose)
            state.loadError != null && state.rows.isEmpty() -> ModelParametersErrorBody(
                error = state.loadError!!,
                strings = state.strings,
                onRetry = state::retryLoad,
                onClose = onClose,
            )
            else -> ModelParametersEditableBody(state = state, onSave = onSave)
        }
    }
}

@Composable
private fun ModelParametersUnsupportedBody(strings: AppStrings, onClose: () -> Unit) {
    Text(
        text = strings.modelSettingsUnsupportedNote,
        style = MaterialTheme.typography.bodyMedium,
        color = LocalBothyColors.current.muted,
    )
    OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(strings.close) }
}

@Composable
private fun ModelParametersErrorBody(
    error: String,
    strings: AppStrings,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    Text(text = error, style = MaterialTheme.typography.bodyMedium, color = LocalBothyColors.current.danger)
    Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(strings.retry) }
    OutlinedButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text(strings.close) }
}

@Composable
private fun ModelParametersEditableBody(state: ModelParametersState, onSave: () -> Unit) {
    val colors = LocalBothyColors.current
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.rows.forEachIndexed { index, row ->
            if (index > 0) BothyDivider()
            ModelParameterRowEditor(
                row = row,
                windowText = state.windowTexts[row.model].orEmpty(),
                windowError = state.windowErrors[row.model],
                saving = state.saving,
                strings = state.strings,
                onWindowChange = { state.updateWindow(row.model, it) },
                onVisionChange = { state.updateVision(index, it) },
            )
        }
    }
    state.saveError?.takeIf { it.isNotBlank() }?.let { err ->
        Text(text = err, style = MaterialTheme.typography.bodySmall, color = colors.danger)
    }
    Button(onClick = onSave, enabled = !state.saving && state.rows.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
        Text(state.strings.save)
    }
}

@Composable
private fun ModelParameterRowEditor(
    row: ModelSettingsView,
    windowText: String,
    windowError: String?,
    saving: Boolean,
    strings: AppStrings,
    onWindowChange: (String) -> Unit,
    onVisionChange: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = row.model, style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            value = windowText,
            onValueChange = onWindowChange,
            enabled = !saving,
            singleLine = true,
            isError = windowError != null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            label = { Text(strings.contextWindowLabel) },
            placeholder = {
                Text(if (row.defaultWindow > 0L) row.defaultWindow.toString() else strings.contextWindowHint)
            },
            supportingText = windowError?.let { err -> { Text(err) } },
            modifier = Modifier.fillMaxWidth(),
        )
        SettingsSwitchRow(
            title = strings.visionInputLabel,
            checked = row.imageInput,
            enabled = !saving,
            padding = PaddingValues(vertical = 4.dp),
            onCheckedChange = onVisionChange,
        )
    }
}

private data class ValidatedModelParams(
    val updated: List<ModelSettingsView>,
    val errors: Map<String, String>,
)

internal fun isModelSettingsUnsupported(modelSettingsSupported: Boolean?, error: String?): Boolean =
    modelSettingsSupported == false || error?.trim() == BothyStore.MODEL_SETTINGS_UNSUPPORTED_ERROR

private fun collectEditableModels(profile: ProviderEditState): List<String> = buildList {
    if (profile.model.isNotEmpty()) add(profile.model)
    addAll(profile.modelOptions)
}.distinct()

private fun validateModelParameterRows(
    rows: List<ModelSettingsView>,
    windowTexts: Map<String, String>,
    strings: AppStrings,
): ValidatedModelParams {
    val errors = linkedMapOf<String, String>()
    val updated = mutableListOf<ModelSettingsView>()
    for (row in rows) {
        val raw = windowTexts[row.model]?.trim().orEmpty()
        if (raw.isEmpty()) {
            updated += row.copy(windowOverride = null)
        } else {
            val parsed = parseContextWindow(raw)
            if (parsed == null || parsed <= 0L) {
                errors[row.model] = strings.contextWindowInvalidError
            } else {
                updated += row.copy(windowOverride = parsed)
            }
        }
    }
    return ValidatedModelParams(updated = updated, errors = errors)
}
