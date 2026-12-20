@file:OptIn(ExperimentalLayoutApi::class)

package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.bothy.client.l10n.apiKey
import cc.noharry.bothy.client.l10n.baseUrl
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.createProvider
import cc.noharry.bothy.client.state.deriveUniqueProviderId
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val DEFAULT_ADD_BASE_URL = "https://api.openai.com/v1"

private class AddProviderFormState(
    private val store: BothyStore,
    private val scope: CoroutineScope,
) {
    var selectedPresetId by mutableStateOf<String?>(null)
    var presetBaseUrl by mutableStateOf<String?>(null)
    var labelManuallyEdited by mutableStateOf(false)
    var label by mutableStateOf("")
    var protocol by mutableStateOf(DesktopWireProtocol.CHAT_COMPLETIONS)
    var baseUrl by mutableStateOf(DEFAULT_ADD_BASE_URL)
    var apiKey by mutableStateOf("")
    var initialModel by mutableStateOf("")
    var presetModels by mutableStateOf<List<String>>(emptyList())
    var keyHint by mutableStateOf<String?>(null)
    var saving by mutableStateOf(false)
    var errorMessage by mutableStateOf<String?>(null)

    fun applyPreset(service: ServiceView) {
        selectedPresetId = service.id
        val firstEp = service.endpoints.firstOrNull()
        val prov = firstEp?.endpoint?.provider ?: ModelProvider.OPENAI
        val ep = firstEp?.endpoint ?: ProviderEndpoint.defaultFor(prov)
        label = service.id
        labelManuallyEdited = false
        protocol = DesktopWireProtocol.from(prov, ep)
        baseUrl = firstEp?.baseUrl.orEmpty().ifEmpty { DEFAULT_ADD_BASE_URL }
        presetBaseUrl = baseUrl
        initialModel = service.defaultModel.ifEmpty { service.models.firstOrNull().orEmpty() }
        presetModels = service.models
        keyHint = service.keyHint.takeIf { it.isNotBlank() }
        errorMessage = null
    }

    fun onBaseUrlChanged(nextUrl: String) {
        baseUrl = nextUrl
        if (!labelManuallyEdited &&
            selectedPresetId != null &&
            label.equals(selectedPresetId, ignoreCase = true) &&
            !nextUrl.trim().equals(presetBaseUrl.orEmpty().trim(), ignoreCase = true)
        ) {
            label = ""
        }
        errorMessage = null
    }

    fun submit(isZh: Boolean, onCreated: (String, List<String>) -> Unit) {
        val err = validateDesktopProviderConnection(true, "", "", baseUrl, apiKey, false, isZh)
        if (err != null) {
            errorMessage = err
            return
        }
        scope.launch { performCreate(isZh, onCreated) }
    }

    private suspend fun performCreate(isZh: Boolean, onCreated: (String, List<String>) -> Unit) {
        saving = true
        errorMessage = null
        val (createdId, failure) = submitCreateProvider(
            store, label.trim(), protocol, baseUrl.trim(), apiKey.trim(), initialModel.trim(), isZh,
        )
        saving = false
        if (createdId != null) {
            val seeds = buildList {
                initialModel.trim().takeIf { it.isNotEmpty() }?.let(::add)
                addAll(presetModels)
            }.distinct()
            onCreated(createdId, seeds)
        } else {
            errorMessage = failure
        }
    }
}

/**
 * Expandable DSH-style `+ Add Provider` panel with quick-add preset chips (`state.services`),
 * custom protocol/URL/API key fields, and optional initial model ID.
 */
@Composable
internal fun DesktopAddProviderCard(
    store: BothyStore,
    services: List<ServiceView>,
    existingProviderIds: Set<String> = emptySet(),
    connected: Boolean,
    onCreated: (providerId: String, seedModels: List<String>) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()
    val form = remember(store) { AddProviderFormState(store, scope) }
    val previewId = remember(form.label, form.baseUrl, form.protocol, existingProviderIds) {
        deriveUniqueProviderId(form.label, form.baseUrl, form.protocol.provider, existingProviderIds)
    }

    DesktopSettingsCard(
        modifier = modifier,
        borderColor = colors.accent.copy(alpha = 0.35f),
        contentPadding = PaddingValues(16.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            AddProviderCardHeader(isZh = isZh, saving = form.saving, onCancel = onCancel)
            if (services.isNotEmpty()) {
                ProviderPresetChipsRow(
                    services = services,
                    selectedId = form.selectedPresetId,
                    enabled = connected && !form.saving,
                    isZh = isZh,
                    onSelect = form::applyPreset,
                )
            }
            AddProviderFormFields(form = form, previewId = previewId, existingIds = existingProviderIds, enabled = connected && !form.saving)
            form.errorMessage?.let { DesktopFeedbackStrip(message = it, isError = true) }
            AddProviderFooter(
                saving = form.saving,
                enabled = connected && !form.saving,
                isZh = isZh,
                onCancel = onCancel,
                onSubmit = { form.submit(isZh, onCreated) },
            )
        }
    }
}

@Composable
private fun AddProviderCardHeader(isZh: Boolean, saving: Boolean, onCancel: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = if (isZh) "添加模型服务商" else "Add Model Provider",
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = LocalBothyColors.current.text,
        )
        DesktopActionButton(label = if (isZh) "取消" else "Cancel", enabled = !saving, subtle = true, onClick = onCancel)
    }
}

@Composable
private fun ProviderPresetChipsRow(
    services: List<ServiceView>,
    selectedId: String?,
    enabled: Boolean,
    isZh: Boolean,
    onSelect: (ServiceView) -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text = if (isZh) "快捷预设" else "Quick Presets", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = colors.muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            services.forEach { service ->
                val selected = service.id == selectedId
                val shape = RoundedCornerShape(7.dp)
                Surface(
                    modifier = Modifier.clip(shape).clickable(enabled = enabled) { onSelect(service) },
                    shape = shape,
                    color = if (selected) colors.accentSoft else colors.panel,
                    border = BorderStroke(1.dp, if (selected) colors.accent.copy(alpha = 0.45f) else colors.borderSubtle),
                ) {
                    Text(
                        text = service.label,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) colors.accent else colors.text,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

private fun formatAddProviderIdHint(
    typedLabel: String,
    previewId: String,
    existingIds: Set<String>,
    isZh: Boolean,
): String {
    val lower = typedLabel.trim().lowercase()
    val collided = lower.isNotEmpty() && existingIds.any { it.equals(lower, ignoreCase = true) }
    return when {
        collided && isZh -> "已有同名服务商，将自动保存为独立 ID「$previewId」（不会覆盖原有配置）"
        collided -> "Name exists; will save as independent ID '$previewId' without overwriting."
        isZh -> "将保存为独立配置 ID：$previewId"
        else -> "Will be saved as independent ID: $previewId"
    }
}

@Composable
private fun AddProviderFormFields(
    form: AddProviderFormState,
    previewId: String,
    existingIds: Set<String>,
    enabled: Boolean,
) {
    val strings = LocalAppStrings.current
    val isZh = strings.isZh
    val idHint = formatAddProviderIdHint(form.label, previewId, existingIds, isZh)
    DesktopTextField(
        value = form.label,
        onValueChange = { form.label = it; form.labelManuallyEdited = it.isNotBlank(); form.errorMessage = null },
        label = if (isZh) "服务商名称 / ID" else "Provider Name / ID",
        placeholder = "deepseek / openai / my-relay",
        supportingText = idHint,
        enabled = enabled,
    )
    ConnectionProtocolRow(protocol = form.protocol, enabled = enabled, isZh = isZh) {
        form.protocol = it; form.errorMessage = null
    }
    DesktopTextField(
        value = form.baseUrl,
        onValueChange = form::onBaseUrlChanged,
        label = strings.baseUrl,
        placeholder = DEFAULT_ADD_BASE_URL,
        enabled = enabled,
        monospace = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    DesktopTextField(
        value = form.apiKey,
        onValueChange = { form.apiKey = it; form.errorMessage = null },
        label = strings.apiKey,
        placeholder = "sk-...",
        supportingText = form.keyHint,
        enabled = enabled,
        monospace = true,
        secret = true,
    )
    DesktopTextField(
        value = form.initialModel,
        onValueChange = { form.initialModel = it; form.errorMessage = null },
        label = if (isZh) "初始模型 ID（选填）" else "Initial Model ID (optional)",
        placeholder = "gpt-5 / deepseek-chat / claude-sonnet-4-5",
        enabled = enabled,
        monospace = true,
    )
}

@Composable
private fun AddProviderFooter(
    saving: Boolean,
    enabled: Boolean,
    isZh: Boolean,
    onCancel: () -> Unit,
    onSubmit: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DesktopActionButton(label = if (isZh) "取消" else "Cancel", enabled = !saving, onClick = onCancel)
        DesktopActionButton(
            label = if (saving) (if (isZh) "添加中…" else "Adding…") else (if (isZh) "添加服务商" else "Add Provider"),
            icon = if (saving) null else Icons.Rounded.Add,
            enabled = enabled,
            primary = true,
            onClick = onSubmit,
        )
    }
}

private suspend fun submitCreateProvider(
    store: BothyStore,
    label: String,
    protocol: DesktopWireProtocol,
    baseUrl: String,
    apiKey: String,
    model: String,
    isZh: Boolean,
): Pair<String?, String?> {
    val result = store.runScopedAction {
        store.createProvider(
            label = label,
            provider = protocol.provider,
            endpoint = protocol.endpoint,
            apiKey = apiKey,
            model = model,
            baseUrl = baseUrl,
        )
    }
    return if (!result.value.isNullOrEmpty()) {
        result.value to null
    } else {
        null to (result.error ?: if (isZh) "添加服务商失败，请检查配置。" else "Failed to add provider.")
    }
}
