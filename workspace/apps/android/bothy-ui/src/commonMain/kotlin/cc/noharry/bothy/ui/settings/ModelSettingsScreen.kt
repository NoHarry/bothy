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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderProfileOption
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.activeProfileSection
import cc.noharry.bothy.client.l10n.addCustomProvider
import cc.noharry.bothy.client.l10n.allowAllConfirmBody
import cc.noharry.bothy.client.l10n.allowAllConfirmTitle
import cc.noharry.bothy.client.l10n.apiKeyMissingBadge
import cc.noharry.bothy.client.l10n.apiKeySavedBadge
import cc.noharry.bothy.client.l10n.approvalModeSection
import cc.noharry.bothy.client.l10n.confirmationModeLabel
import cc.noharry.bothy.client.l10n.deleteProfileConfirm
import cc.noharry.bothy.client.l10n.editProfile
import cc.noharry.bothy.client.l10n.fetchModels
import cc.noharry.bothy.client.l10n.modelParameters
import cc.noharry.bothy.client.l10n.reasoningEffortLabel
import cc.noharry.bothy.client.l10n.reasoningEffortSection
import cc.noharry.bothy.client.l10n.savedProfilesSection
import cc.noharry.bothy.client.l10n.serviceCatalogSection
import cc.noharry.bothy.client.l10n.settingsModelsTitle
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.deleteProvider
import cc.noharry.bothy.client.state.fetchProviderModels
import cc.noharry.bothy.client.state.refreshServices
import cc.noharry.bothy.client.state.selectModel
import cc.noharry.bothy.client.state.setConfirmationMode
import cc.noharry.bothy.client.state.setReasoningEffort
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val REASONING_EFFORT_OPTIONS: List<String?> = listOf(null, "low", "medium", "high", "xhigh")

private data class ProviderDialogRequest(
    val isCreate: Boolean,
    val preset: ServiceView? = null,
)

private class ModelSettingsController(
    val store: BothyStore,
    val snackbarHostState: SnackbarHostState,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    var providerDialog by mutableStateOf<ProviderDialogRequest?>(null)
    var showModelParams by mutableStateOf(false)
    var pendingDeleteProfile by mutableStateOf<ProviderProfileOption?>(null)
    var confirmAllowAll by mutableStateOf(false)
    var fetchingModels by mutableStateOf(false)

    fun selectModel(profileId: String?, model: String?) {
        launchAction { store.selectModel(profileId = profileId, model = model) }
    }

    fun fetchModels(editor: ProviderEditState) {
        if (fetchingModels) return
        fetchingModels = true
        scope.launch {
            try {
                val models = store.fetchProviderModels(profileId = editor.profileId, provider = editor.provider)
                val msg = if (strings.isZh) "已拉取 ${models.size} 个模型" else "Fetched ${models.size} models"
                snackbarHostState.showSnackbar(msg)
            } catch (error: Throwable) {
                snackbarHostState.showSnackbar(error.message ?: strings.connectionFailed)
            } finally {
                fetchingModels = false
            }
        }
    }

    fun requestConfirmationMode(current: ConfirmationMode, next: ConfirmationMode) {
        if (next == ConfirmationMode.ALLOW_ALL_SESSION && current != next) {
            confirmAllowAll = true
        } else {
            launchAction { store.setConfirmationMode(next) }
        }
    }

    fun confirmAllowAllSession() {
        confirmAllowAll = false
        launchAction { store.setConfirmationMode(ConfirmationMode.ALLOW_ALL_SESSION) }
    }

    fun selectReasoning(effort: String?) = launchAction { store.setReasoningEffort(effort) }

    fun confirmDeleteProfile(profile: ProviderProfileOption) {
        pendingDeleteProfile = null
        launchAction { store.deleteProvider(profile.id) }
    }

    private fun launchAction(action: suspend () -> Boolean) {
        scope.launch { runSettingsAction(store, snackbarHostState, strings, action = action) }
    }
}

/**
 * Models & Services settings matching `model_settings_screen.dart`:
 * active profile, quick model picker, saved profiles, service catalog presets,
 * approval policy, reasoning effort, and sandbox mode.
 */
@Composable
fun ModelSettingsScreen(
    store: BothyStore,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val controller = remember(store, snackbarHostState, strings) {
        ModelSettingsController(store, snackbarHostState, strings, scope)
    }

    LaunchedEffect(state.connected) {
        if (state.connected) store.refreshServices()
    }

    SettingsPageScaffold(
        title = strings.settingsModelsTitle,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
        actions = {
            IconButton(
                onClick = { controller.providerDialog = ProviderDialogRequest(isCreate = true) },
                enabled = state.connected,
            ) {
                Icon(imageVector = Icons.Rounded.Add, contentDescription = strings.addCustomProvider)
            }
        },
    ) {
        ModelSettingsSections(state = state, strings = strings, controller = controller)
    }
    ModelSettingsDialogs(controller = controller)
}

@Composable
private fun ModelSettingsSections(
    state: BothyState,
    strings: AppStrings,
    controller: ModelSettingsController,
) {
    val editor = state.configEditor
    ActiveProfileCard(state, editor, strings, controller)
    val candidates = remember(editor, state.services) { activeModelCandidates(editor, state.services) }
    if (candidates.isNotEmpty()) {
        QuickModelPickerSection(candidates, editor.model, state.connected, strings) { model ->
            controller.selectModel(editor.profileId.ifEmpty { null }, model)
        }
    }
    if (editor.profileOptions.isNotEmpty()) {
        SavedProfilesSection(editor, strings, controller)
    }
    if (state.services.isNotEmpty()) {
        ServiceCatalogSection(state.services, state.connected, strings) { preset ->
            controller.providerDialog = ProviderDialogRequest(isCreate = true, preset = preset)
        }
    }
    ConfirmationModeSection(state.confirmationMode, state.connected, strings) { mode ->
        controller.requestConfirmationMode(state.confirmationMode, mode)
    }
    ReasoningEffortSection(state.reasoningEffort, state.connected, strings, controller::selectReasoning)
    if (shouldShowSandboxStatus(state)) {
        SandboxStatusSection(mode = state.serverCapabilities.sandboxMode, strings = strings)
    }
}

@Composable
private fun ActiveProfileCard(
    state: BothyState,
    editor: ProviderEditState,
    strings: AppStrings,
    controller: ModelSettingsController,
) {
    val colors = LocalBothyColors.current
    val title = editor.profileLabel.ifEmpty { state.providerLabel.ifEmpty { strings.notConfigured } }
    SettingsSectionLabel(strings.activeProfileSection)
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            SettingsStatusBadge(
                label = if (editor.hasApiKey) strings.apiKeySavedBadge else strings.apiKeyMissingBadge,
                ok = editor.hasApiKey,
            )
        }
        Text(
            text = "${editor.provider.label} · ${editor.endpoint.label}",
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (editor.model.isNotEmpty()) {
            Text(text = editor.model, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp))
        }
        if (editor.baseUrl.isNotEmpty()) {
            Text(
                text = editor.baseUrl,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        ActiveProfileActions(state = state, editor = editor, strings = strings, controller = controller)
    }
}

@Composable
private fun ActiveProfileActions(
    state: BothyState,
    editor: ProviderEditState,
    strings: AppStrings,
    controller: ModelSettingsController,
) {
    FlowRow(
        modifier = Modifier.padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilledTonalButton(
            onClick = { controller.providerDialog = ProviderDialogRequest(isCreate = false) },
            enabled = state.connected,
        ) { Text(strings.editProfile) }
        OutlinedButton(
            onClick = { controller.fetchModels(editor) },
            enabled = state.connected && editor.hasApiKey && !controller.fetchingModels,
        ) { Text(if (controller.fetchingModels) "..." else strings.fetchModels) }
        OutlinedButton(
            onClick = { controller.showModelParams = true },
            enabled = state.connected && editor.model.isNotEmpty() && state.modelSettingsSupported != false,
        ) { Text(strings.modelParameters) }
    }
}

@Composable
private fun QuickModelPickerSection(
    candidates: List<String>,
    activeModel: String,
    connected: Boolean,
    strings: AppStrings,
    onSelect: (String) -> Unit,
) {
    SettingsSectionLabel(strings.quickModelPickerSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(14.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            candidates.take(64).forEach { modelId ->
                FilterChip(
                    selected = activeModel == modelId,
                    enabled = connected,
                    onClick = { onSelect(modelId) },
                    label = { Text(modelId, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}

@Composable
private fun SavedProfilesSection(
    editor: ProviderEditState,
    strings: AppStrings,
    controller: ModelSettingsController,
) {
    SettingsSectionLabel(strings.savedProfilesSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        editor.profileOptions.forEachIndexed { index, profile ->
            if (index > 0) BothyDivider()
            ProfileOptionRow(
                profile = profile,
                onSelect = {
                    val targetModel = profile.model.ifBlank { editor.model }.takeIf { it.isNotBlank() }
                    controller.selectModel(profile.id, targetModel)
                },
                onDelete = if (profile.canDelete) ({ controller.pendingDeleteProfile = profile }) else null,
            )
        }
    }
}

@Composable
private fun ProfileOptionRow(
    profile: ProviderProfileOption,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (profile.selected) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (profile.selected) colors.accent else colors.muted,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = profile.label, style = MaterialTheme.typography.bodyLarge, color = colors.text)
            Text(
                text = "${profile.provider.label} · ${profile.model.ifEmpty { profile.endpoint.label }}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(imageVector = Icons.Outlined.DeleteOutline, contentDescription = null, tint = colors.muted)
            }
        }
    }
}

@Composable
private fun ServiceCatalogSection(
    services: List<ServiceView>,
    connected: Boolean,
    strings: AppStrings,
    onSelectPreset: (ServiceView) -> Unit,
) {
    val colors = LocalBothyColors.current
    SettingsSectionLabel(strings.serviceCatalogSection)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        services.forEach { service ->
            AssistChip(
                onClick = { onSelectPreset(service) },
                enabled = connected,
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Outlined.AddCircleOutline,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = { Text(service.label) },
            )
        }
    }
}

@Composable
private fun ConfirmationModeSection(
    current: ConfirmationMode,
    connected: Boolean,
    strings: AppStrings,
    onSelect: (ConfirmationMode) -> Unit,
) {
    SettingsSectionLabel(strings.approvalModeSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        ConfirmationMode.entries.forEachIndexed { index, mode ->
            if (index > 0) BothyDivider()
            SettingsRadioRow(
                title = strings.confirmationModeLabel(mode),
                selected = current == mode,
                enabled = connected,
                onClick = { onSelect(mode) },
            )
        }
    }
}

@Composable
private fun ReasoningEffortSection(
    current: String?,
    connected: Boolean,
    strings: AppStrings,
    onSelect: (String?) -> Unit,
) {
    SettingsSectionLabel(strings.reasoningEffortSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(14.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            REASONING_EFFORT_OPTIONS.forEach { effort ->
                val selected = (effort == null && current.isNullOrBlank()) || current == effort
                FilterChip(
                    selected = selected,
                    enabled = connected,
                    onClick = { onSelect(effort) },
                    label = { Text(strings.reasoningEffortLabel(effort)) },
                )
            }
        }
    }
}

@Composable
private fun SandboxStatusSection(
    mode: SandboxMode,
    strings: AppStrings,
) {
    SettingsSectionLabel(strings.sandboxModeSection)
    BothyCard(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = strings.sandboxEnforcedLabel,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            SettingsStatusBadge(label = strings.sandboxModeLabel(mode), ok = mode != SandboxMode.OFF)
        }
        Text(
            text = strings.sandboxRestartNote,
            style = MaterialTheme.typography.bodySmall,
            color = LocalBothyColors.current.muted,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun ModelSettingsDialogs(controller: ModelSettingsController) {
    val strings = controller.strings
    controller.providerDialog?.let { req ->
        ProviderEditorDialog(
            store = controller.store,
            isCreate = req.isCreate,
            servicePreset = req.preset,
            onDismiss = { controller.providerDialog = null },
        )
    }
    if (controller.showModelParams) {
        ModelParametersSheet(store = controller.store, onDismiss = { controller.showModelParams = false })
    }
    if (controller.confirmAllowAll) {
        SettingsConfirmDialog(
            title = strings.allowAllConfirmTitle,
            body = strings.allowAllConfirmBody,
            confirmLabel = strings.confirm,
            cancelLabel = strings.cancel,
            destructive = true,
            onDismiss = { controller.confirmAllowAll = false },
            onConfirm = controller::confirmAllowAllSession,
        )
    }
    controller.pendingDeleteProfile?.let { profile ->
        SettingsConfirmDialog(
            title = strings.deleteProfileConfirm,
            body = profile.label,
            confirmLabel = strings.delete,
            cancelLabel = strings.cancel,
            destructive = true,
            onDismiss = { controller.pendingDeleteProfile = null },
            onConfirm = { controller.confirmDeleteProfile(profile) },
        )
    }
}
