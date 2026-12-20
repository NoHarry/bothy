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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.BasicToolView
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpSecretsView
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.RuntimeSkillView
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.addMcpServer
import cc.noharry.bothy.client.l10n.basicToolsSection
import cc.noharry.bothy.client.l10n.deleteMcpConfirm
import cc.noharry.bothy.client.l10n.inspectTools
import cc.noharry.bothy.client.l10n.mcpServersSection
import cc.noharry.bothy.client.l10n.noMcpServers
import cc.noharry.bothy.client.l10n.noSkills
import cc.noharry.bothy.client.l10n.settingsToolsTitle
import cc.noharry.bothy.client.l10n.skillsSection
import cc.noharry.bothy.client.protocol.DeviceToolServerIds
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.deleteMcpServer
import cc.noharry.bothy.client.state.refreshMcpStatus
import cc.noharry.bothy.client.state.setBasicTool
import cc.noharry.bothy.client.state.setMcpEnabled
import cc.noharry.bothy.client.state.setSkillEnabled
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val DEVICE_SERVER_IDS: Set<String> = setOf(
    DeviceToolServerIds.CALENDAR,
    DeviceToolServerIds.NOTIFICATIONS,
    DeviceToolServerIds.MEDIA,
)

private data class McpEditorRequest(val existing: McpServer? = null)
private data class McpInspectRequest(val providerId: String, val label: String)

private class ToolsSettingsController(
    val store: BothyStore,
    val snackbarHostState: SnackbarHostState,
    val strings: AppStrings,
    private val scope: CoroutineScope,
) {
    var editorRequest by mutableStateOf<McpEditorRequest?>(null)
    var inspectRequest by mutableStateOf<McpInspectRequest?>(null)
    var deleteCandidate by mutableStateOf<McpProviderState?>(null)

    fun toggleBasicTool(name: String, enabled: Boolean) = launchAction { store.setBasicTool(name, enabled) }
    fun toggleMcp(id: String, enabled: Boolean) = launchAction { store.setMcpEnabled(id, enabled) }
    fun toggleSkill(id: String, enabled: Boolean) = launchAction { store.setSkillEnabled(id, enabled) }

    fun confirmDeleteMcp(provider: McpProviderState) {
        deleteCandidate = null
        launchAction { store.deleteMcpServer(provider.id) }
    }

    private fun launchAction(action: suspend () -> Boolean) {
        scope.launch { runSettingsAction(store, snackbarHostState, strings, action = action) }
    }
}

/** Settings screen for Basic Tools, Streamable HTTP MCP servers, and Runtime Skills. */
@Composable
fun ToolsMcpSkillsScreen(
    store: BothyStore,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val controller = remember(store, snackbarHostState, strings) {
        ToolsSettingsController(store, snackbarHostState, strings, scope)
    }

    LaunchedEffect(state.connected) {
        if (state.connected) store.refreshMcpStatus()
    }

    SettingsPageScaffold(
        title = strings.settingsToolsTitle,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
        actions = {
            IconButton(
                onClick = { controller.editorRequest = McpEditorRequest() },
                enabled = state.connected,
            ) {
                Icon(imageVector = Icons.Rounded.Add, contentDescription = strings.addMcpServer)
            }
        },
    ) {
        ToolsMcpSkillsBody(state = state, strings = strings, controller = controller)
    }
    ToolsMcpDialogs(state = state, controller = controller)
}

@Composable
private fun ToolsMcpSkillsBody(
    state: BothyState,
    strings: AppStrings,
    controller: ToolsSettingsController,
) {
    val basicTools = state.preferences.basicTools
    val skills = state.preferences.runtimeSkills
    val mcpServers = state.mcpProviders.filterNot { it.id in DEVICE_SERVER_IDS }
    if (basicTools.isNotEmpty()) {
        BasicToolsSection(basicTools, state.connected, strings, controller::toggleBasicTool)
    }
    McpServersSection(state, mcpServers, strings, controller)
    RuntimeSkillsSection(skills, state.connected, strings, controller::toggleSkill)
}

@Composable
private fun BasicToolsSection(
    tools: List<BasicToolView>,
    connected: Boolean,
    strings: AppStrings,
    onToggle: (String, Boolean) -> Unit,
) {
    SettingsSectionLabel(strings.basicToolsSection)
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        tools.forEachIndexed { index, tool ->
            if (index > 0) BothyDivider()
            SettingsSwitchRow(
                title = tool.name,
                subtitle = tool.description.takeIf { it.isNotEmpty() },
                checked = tool.enabled,
                enabled = connected && !tool.required,
                onCheckedChange = { onToggle(tool.name, it) },
            )
        }
    }
}

@Composable
private fun McpServersSection(
    state: BothyState,
    mcpServers: List<McpProviderState>,
    strings: AppStrings,
    controller: ToolsSettingsController,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SettingsSectionLabel(strings.mcpServersSection, modifier = Modifier.weight(1f))
        TextButton(
            onClick = { controller.editorRequest = McpEditorRequest() },
            enabled = state.connected,
        ) {
            Icon(imageVector = Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(strings.addMcpServer)
        }
    }
    if (mcpServers.isEmpty()) {
        BothyCard(modifier = Modifier.fillMaxWidth()) {
            Text(text = strings.noMcpServers, color = LocalBothyColors.current.muted)
        }
        return
    }
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        mcpServers.forEachIndexed { index, provider ->
            if (index > 0) BothyDivider()
            McpProviderTile(
                provider = provider,
                title = state.mcpStatus.titles[provider.id] ?: provider.label,
                connected = state.connected,
                strings = strings,
                onToggle = { controller.toggleMcp(provider.id, it) },
                onInspect = { controller.inspectRequest = McpInspectRequest(provider.id, provider.label) },
                onEdit = provider.server?.let { server -> { controller.editorRequest = McpEditorRequest(server) } },
                onDelete = provider.server?.let { { controller.deleteCandidate = provider } },
            )
        }
    }
}

@Composable
private fun McpProviderTile(
    provider: McpProviderState,
    title: String,
    connected: Boolean,
    strings: AppStrings,
    onToggle: (Boolean) -> Unit,
    onInspect: () -> Unit,
    onEdit: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 10.dp, end = 12.dp, bottom = 8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                )
                provider.server?.url?.takeIf { it.isNotEmpty() }?.let { url ->
                    Text(
                        text = url,
                        style = MaterialTheme.typography.bodySmall,
                        color = LocalBothyColors.current.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            SettingsStatusBadge(
                label = if (provider.enabled) strings.enabled else strings.disabled,
                ok = provider.enabled,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Switch(checked = provider.enabled, onCheckedChange = onToggle, enabled = connected)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onInspect, enabled = connected) { Text(strings.inspectTools) }
            if (onEdit != null) TextButton(onClick = onEdit, enabled = connected) { Text(strings.edit) }
            if (onDelete != null) TextButton(onClick = onDelete, enabled = connected) { Text(strings.delete) }
        }
    }
}

@Composable
private fun RuntimeSkillsSection(
    skills: List<RuntimeSkillView>,
    connected: Boolean,
    strings: AppStrings,
    onToggle: (String, Boolean) -> Unit,
) {
    SettingsSectionLabel(strings.skillsSection)
    if (skills.isEmpty()) {
        BothyCard(modifier = Modifier.fillMaxWidth()) {
            Text(text = strings.noSkills, color = LocalBothyColors.current.muted)
        }
        return
    }
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        skills.forEachIndexed { index, skill ->
            if (index > 0) BothyDivider()
            SettingsSwitchRow(
                title = skill.label,
                subtitle = skill.description.takeIf { it.isNotEmpty() },
                checked = skill.enabled,
                enabled = connected,
                onCheckedChange = { onToggle(skill.id, it) },
            )
        }
    }
}

@Composable
private fun ToolsMcpDialogs(state: BothyState, controller: ToolsSettingsController) {
    controller.editorRequest?.let { req ->
        val secrets = req.existing?.let { state.mcpStatus.secrets[it.id] } ?: McpSecretsView()
        McpServerEditorDialog(
            store = controller.store,
            existing = req.existing,
            existingSecrets = secrets,
            onDismiss = { controller.editorRequest = null },
        )
    }
    controller.inspectRequest?.let { req ->
        McpInspectToolsDialog(
            store = controller.store,
            providerId = req.providerId,
            label = req.label,
            onDismiss = { controller.inspectRequest = null },
        )
    }
    controller.deleteCandidate?.let { provider ->
        SettingsConfirmDialog(
            title = controller.strings.deleteMcpConfirm,
            body = provider.label,
            confirmLabel = controller.strings.delete,
            cancelLabel = controller.strings.cancel,
            destructive = true,
            onDismiss = { controller.deleteCandidate = null },
            onConfirm = { controller.confirmDeleteMcp(provider) },
        )
    }
}
