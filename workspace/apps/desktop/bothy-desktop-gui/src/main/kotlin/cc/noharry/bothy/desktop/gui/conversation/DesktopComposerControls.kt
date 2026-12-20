package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.outlined.AlternateEmail
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.bothy.client.l10n.allowAllConfirmBody
import cc.noharry.bothy.client.l10n.allowAllConfirmTitle
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.ComposerModelOption
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.client.state.fetchProviderModels
import cc.noharry.bothy.client.state.selectModel
import cc.noharry.bothy.client.state.setConfirmationMode
import cc.noharry.bothy.client.state.setPlanMode
import cc.noharry.bothy.client.state.setReasoningEffort
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.desktop.DESKTOP_REASONING_EFFORT_OPTIONS
import kotlinx.coroutines.launch

internal fun filterEnabledComposerModels(
    models: List<ConfiguredModelMeta>,
    query: String,
): List<ConfiguredModelMeta> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return models
    return models.filter { it.id.lowercase().contains(needle) }
}

internal fun filterComposerModelOptions(
    options: List<ComposerModelOption>,
    query: String,
): List<ComposerModelOption> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return options
    return options.filter {
        it.model.id.lowercase().contains(needle) ||
            it.providerId.lowercase().contains(needle) ||
            it.providerLabel.lowercase().contains(needle)
    }
}

/**
 * Borderless unified bottom control bar inside [DesktopCardComposer]:
 * Left cluster: `+` quick menu, Model + Effort trigger, Approval Policy trigger.
 * Right cluster: Context usage ring/percent, circular Send (`↑`) or Steer (`↵`) + Stop (`■`).
 */
@Composable
internal fun DesktopComposerControlBar(
    store: BothyStore,
    state: BothyState,
    prefsSnapshot: AppPreferencesSnapshot,
    hasText: Boolean,
    submitting: Boolean,
    onInsertTrigger: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pendingAllowAllConfirm by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 2.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ComposerLeftControlsCluster(
            store = store,
            state = state,
            prefsSnapshot = prefsSnapshot,
            onInsertTrigger = onInsertTrigger,
            onOpenModelSettings = onOpenModelSettings,
            onRequestAllowAllConfirm = { pendingAllowAllConfirm = true },
        )
        Spacer(modifier = Modifier.weight(1f))
        ContextUsageRingButton(state = state)
        ComposerSubmitButtons(
            connected = state.connected,
            isRunning = state.isRunning,
            hasText = hasText,
            submitting = submitting,
            onSubmit = onSubmit,
            onInterrupt = onInterrupt,
        )
    }

    if (pendingAllowAllConfirm) {
        ConfirmAllowAllPolicyDialog(
            onDismiss = { pendingAllowAllConfirm = false },
            onConfirm = {
                pendingAllowAllConfirm = false
                scope.launch { store.setConfirmationMode(ConfirmationMode.ALLOW_ALL_SESSION) }
            },
        )
    }
}

@Composable
private fun ComposerLeftControlsCluster(
    store: BothyStore,
    state: BothyState,
    prefsSnapshot: AppPreferencesSnapshot,
    onInsertTrigger: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onRequestAllowAllConfirm: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    QuickInsertPlusButton(
        enabled = state.connected,
        onInsertTrigger = onInsertTrigger,
        onOpenModelSettings = onOpenModelSettings,
    )
    ModelAndEffortGhostTrigger(
        store = store,
        state = state,
        prefsSnapshot = prefsSnapshot,
        onOpenModelSettings = onOpenModelSettings,
    )
    ApprovalPolicyGhostTrigger(
        current = state.confirmationMode,
        enabled = state.connected,
        onSelect = { mode ->
            if (mode == ConfirmationMode.ALLOW_ALL_SESSION && state.confirmationMode != ConfirmationMode.ALLOW_ALL_SESSION) {
                onRequestAllowAllConfirm()
            } else {
                scope.launch { store.setConfirmationMode(mode) }
            }
        },
    )
    PlanModeSegmentedToggle(
        planMode = state.planMode,
        enabled = state.connected,
        onSelectPlanMode = { enabled ->
            if (enabled != state.planMode) {
                scope.launch { store.setPlanMode(enabled) }
            }
        },
    )
}

@Composable
private fun PlanModeSegmentedToggle(
    planMode: Boolean,
    enabled: Boolean,
    onSelectPlanMode: (Boolean) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val agentLabel = if (isZh) "执行" else "Agent"
    val planLabel = if (isZh) "规划" else "Plan"

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = colors.panel.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, if (planMode) colors.accent.copy(alpha = 0.45f) else colors.borderSubtle),
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PlanModeSegmentPill(
                label = agentLabel,
                selected = !planMode,
                accentTint = false,
                enabled = enabled,
                onClick = { onSelectPlanMode(false) },
            )
            PlanModeSegmentPill(
                label = planLabel,
                selected = planMode,
                accentTint = true,
                enabled = enabled,
                onClick = { onSelectPlanMode(true) },
            )
        }
    }
}

@Composable
private fun PlanModeSegmentPill(
    label: String,
    selected: Boolean,
    accentTint: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val bg = when {
        selected && accentTint -> colors.accentSoft.copy(alpha = 0.85f)
        selected -> colors.elevated
        else -> Color.Transparent
    }
    val fg = when {
        !enabled -> colors.tertiary
        selected && accentTint -> colors.accent
        selected -> colors.text
        else -> colors.muted
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun QuickInsertPlusButton(
    enabled: Boolean,
    onInsertTrigger: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    var expanded by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()

    Box {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(8.dp))
                .hoverable(interactionSource)
                .background(if (hovered && enabled) colors.panel else Color.Transparent)
                .clickable(enabled = enabled, interactionSource = interactionSource, indication = null) { expanded = true },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = if (isZh) "快捷插入" else "Quick actions",
                tint = if (enabled) (if (hovered) colors.text else colors.muted) else colors.tertiary,
                modifier = Modifier.size(17.dp),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.background(colors.elevated),
        ) {
            QuickMenuRow(Icons.Outlined.AlternateEmail, if (isZh) "引用工作区文件 (@)" else "Mention file (@)") {
                expanded = false
                onInsertTrigger("@")
            }
            QuickMenuRow(Icons.Rounded.Terminal, if (isZh) "快捷命令 (/)" else "Slash commands (/)") {
                expanded = false
                onInsertTrigger("/")
            }
            HorizontalDivider(color = colors.borderSubtle, modifier = Modifier.padding(vertical = 2.dp))
            QuickMenuRow(Icons.Rounded.Tune, if (isZh) "管理模型与服务商…" else "Manage Models & Providers…") {
                expanded = false
                onOpenModelSettings()
            }
        }
    }
}

@Composable
private fun QuickMenuRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    val colors = LocalBothyColors.current
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(imageVector = icon, contentDescription = null, tint = colors.muted, modifier = Modifier.size(15.dp))
                Text(text = label, style = MaterialTheme.typography.bodySmall, color = colors.text)
            }
        },
        onClick = onClick,
    )
}

@Composable
private fun ModelAndEffortGhostTrigger(
    store: BothyStore,
    state: BothyState,
    prefsSnapshot: AppPreferencesSnapshot,
    onOpenModelSettings: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val editor = state.configEditor
    var expanded by remember { mutableStateOf(false) }
    var filterQuery by remember { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    val enabledOptions = remember(state, prefsSnapshot) { state.allEnabledComposerModels(prefsSnapshot) }
    val activeProviderId = state.config.providerId.ifEmpty { editor.profileId }
    val activeLabel = editor.model.trim().ifEmpty { state.providerLabel.trim().ifEmpty { strings.notConfigured } }

    Box {
        GhostControlTrigger(
            icon = Icons.Rounded.AutoAwesome,
            iconTint = if (state.hasModelReady) colors.accent else colors.warning,
            label = activeLabel,
            secondaryLabel = shortEffortLabel(state.reasoningEffort, strings.isZh),
            labelColor = colors.text,
            showChevron = true,
            enabled = state.connected,
            maxLabelWidth = 185.dp,
            onClick = { filterQuery = ""; expanded = true },
        )
        ModelSwitcherDropdownContent(
            expanded = expanded, filterQuery = filterQuery, refreshing = refreshing,
            options = enabledOptions, activeProviderId = activeProviderId, activeModel = editor.model,
            currentEffort = state.reasoningEffort, effortEnabled = state.connected && !state.isRunning,
            onDismiss = { expanded = false }, onFilterChange = { filterQuery = it },
            onSelectOption = { opt -> expanded = false; scope.launch { store.selectModel(profileId = opt.providerId, model = opt.model.id) } },
            onSelectEffort = { effort -> scope.launch { store.setReasoningEffort(effort) } },
            onRefresh = {
                if (!refreshing) {
                    refreshing = true
                    scope.launch { runCatching { store.fetchProviderModels(editor.profileId, editor.provider, editor.baseUrl) }; refreshing = false }
                }
            },
            onManageProviders = { expanded = false; onOpenModelSettings() },
        )
    }
}

@Composable
private fun ModelSwitcherDropdownContent(
    expanded: Boolean,
    filterQuery: String,
    refreshing: Boolean,
    options: List<ComposerModelOption>,
    activeProviderId: String,
    activeModel: String,
    currentEffort: String?,
    effortEnabled: Boolean,
    onDismiss: () -> Unit,
    onFilterChange: (String) -> Unit,
    onSelectOption: (ComposerModelOption) -> Unit,
    onSelectEffort: (String?) -> Unit,
    onRefresh: () -> Unit,
    onManageProviders: () -> Unit,
) {
    val colors = LocalBothyColors.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.width(340.dp).background(colors.elevated),
    ) {
        ModelDropdownSearchBox(query = filterQuery, onQueryChange = onFilterChange)
        ModelDropdownList(options, activeProviderId, activeModel, filterQuery, onSelectOption)
        HorizontalDivider(color = colors.borderSubtle, modifier = Modifier.padding(vertical = 4.dp))
        EffortSubSelectorRow(current = currentEffort, enabled = effortEnabled, onSelect = onSelectEffort)
        HorizontalDivider(color = colors.borderSubtle, modifier = Modifier.padding(vertical = 4.dp))
        ModelDropdownFooterActions(refreshing = refreshing, onRefresh = onRefresh, onManageProviders = onManageProviders)
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ModelDropdownSearchBox(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(colors.panel)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.dp))
        Box(modifier = Modifier.weight(1f)) {
            if (query.isEmpty()) {
                Text(
                    text = if (isZh) "搜索已启用模型…" else "Search enabled models…",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.tertiary,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ModelDropdownList(
    options: List<ComposerModelOption>,
    activeProviderId: String,
    activeModel: String,
    filterQuery: String,
    onSelect: (ComposerModelOption) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val filtered = remember(options, filterQuery) { filterComposerModelOptions(options, filterQuery) }
    if (filtered.isEmpty()) {
        Text(
            text = if (isZh) "无匹配的已启用模型" else "No matching enabled models",
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
        return
    }
    val showProviderHeaders = remember(filtered) { filtered.map { it.providerId.lowercase() }.distinct().size > 1 }
    var lastProviderKey: String? = null
    Column(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
        filtered.forEach { option ->
            val key = option.providerId.lowercase()
            if (showProviderHeaders && key != lastProviderKey) {
                lastProviderKey = key
                Text(
                    text = option.providerLabel.ifBlank { option.providerId },
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                    color = colors.tertiary,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
                )
            }
            val selected = option.model.id == activeModel &&
                (activeProviderId.isEmpty() || option.providerId.equals(activeProviderId, ignoreCase = true))
            ModelDropdownOptionRow(
                entry = option.model,
                selected = selected,
                onSelect = { onSelect(option) },
            )
        }
    }
}

@Composable
private fun ModelDropdownOptionRow(
    entry: ConfiguredModelMeta,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val colors = LocalBothyColors.current
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = entry.id,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (selected) colors.accent else colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ModelCapabilityMetaIcons(entry = entry, selected = selected)
            }
        },
        onClick = onSelect,
    )
}

@Composable
private fun ModelCapabilityMetaIcons(entry: ConfiguredModelMeta, selected: Boolean) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val contextLabel = remember(entry.contextWindow) { formatModelContextShort(entry.contextWindow) }
    if (contextLabel != null) {
        Text(
            text = contextLabel,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp),
            color = colors.tertiary,
        )
    }
    if (entry.supportsImages == true) {
        Icon(Icons.Outlined.Image, if (isZh) "支持图片" else "Vision", tint = colors.muted, modifier = Modifier.size(13.dp))
    }
    if (entry.supportsReasoning == true) {
        Icon(Icons.Outlined.Psychology, if (isZh) "支持思考" else "Reasoning", tint = colors.muted, modifier = Modifier.size(13.dp))
    }
    if (selected) {
        Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.accent, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun EffortSubSelectorRow(
    current: String?,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = if (isZh) "思考强度" else "Reasoning effort",
            style = MaterialTheme.typography.labelSmall,
            color = colors.muted,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DESKTOP_REASONING_EFFORT_OPTIONS.forEach { option ->
                val active = (current.orEmpty() == option.orEmpty())
                val shape = RoundedCornerShape(6.dp)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(shape)
                        .background(if (active) colors.accentSoft.copy(alpha = 0.72f) else colors.panel.copy(alpha = 0.55f))
                        .clickable(enabled = enabled) { onSelect(option) }
                        .padding(vertical = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = shortEffortLabel(option, isZh),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = when {
                            !enabled -> colors.tertiary
                            active -> colors.accent
                            else -> colors.inkSoft
                        },
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelDropdownFooterActions(
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onManageProviders: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (refreshing) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp, color = colors.accent)
                } else {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, tint = colors.muted, modifier = Modifier.size(15.dp))
                }
                Text(
                    text = if (isZh) "刷新模型列表" else "Refresh Models",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text,
                )
            }
        },
        enabled = !refreshing,
        onClick = onRefresh,
    )
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Rounded.Tune, contentDescription = null, tint = colors.muted, modifier = Modifier.size(15.dp))
                Text(
                    text = if (isZh) "管理模型与服务商…" else "Manage Models & Providers…",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.text,
                )
            }
        },
        onClick = onManageProviders,
    )
}

@Composable
private fun ApprovalPolicyGhostTrigger(
    current: ConfirmationMode,
    enabled: Boolean,
    onSelect: (ConfirmationMode) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    var expanded by remember { mutableStateOf(false) }
    val isAllowAll = current == ConfirmationMode.ALLOW_ALL_SESSION
    val isDeny = current == ConfirmationMode.DENY_ALL
    val iconTint = when {
        isAllowAll -> colors.warning.copy(alpha = 0.88f)
        isDeny -> colors.danger.copy(alpha = 0.85f)
        else -> colors.muted
    }
    val textTint = if (isAllowAll || isDeny) iconTint else colors.inkSoft

    Box {
        GhostControlTrigger(
            icon = Icons.Outlined.Shield,
            iconTint = iconTint,
            label = confirmationShortLabel(current, isZh),
            labelColor = textTint,
            hoverFill = if (isAllowAll) colors.activitySoft.copy(alpha = 0.28f) else colors.panel,
            showChevron = true,
            enabled = enabled,
            onClick = { expanded = true },
        )
        ApprovalPolicyDropdown(expanded, current, onDismiss = { expanded = false }) { mode ->
            expanded = false
            onSelect(mode)
        }
    }
}

@Composable
private fun ApprovalPolicyDropdown(
    expanded: Boolean,
    current: ConfirmationMode,
    onDismiss: () -> Unit,
    onSelect: (ConfirmationMode) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val options = listOf(ConfirmationMode.ASK_EVERY_TIME, ConfirmationMode.ALLOW_ALL_SESSION, ConfirmationMode.DENY_ALL)
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, modifier = Modifier.background(colors.elevated)) {
        options.forEach { mode ->
            val selected = mode == current
            DropdownMenuItem(
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = confirmationShortLabel(mode, isZh),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (selected) colors.accent else colors.text,
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.accent, modifier = Modifier.size(14.dp))
                        }
                    }
                },
                onClick = { onSelect(mode) },
            )
        }
    }
}

@Composable
private fun ComposerSubmitButtons(
    connected: Boolean,
    isRunning: Boolean,
    hasText: Boolean,
    submitting: Boolean,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val onAccent = if (colors.isDark) Color(0xFF062115) else Color.White

    if (isRunning) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (hasText) {
                ComposerCircleActionButton(
                    icon = Icons.AutoMirrored.Rounded.KeyboardReturn,
                    contentDescription = strings.steer,
                    containerColor = colors.accentSoft,
                    contentColor = colors.accent,
                    border = null,
                    enabled = connected && !submitting,
                    onClick = onSubmit,
                )
            }
            ComposerCircleActionButton(
                icon = Icons.Rounded.Stop,
                contentDescription = strings.stop,
                containerColor = colors.danger.copy(alpha = 0.14f),
                contentColor = colors.danger,
                border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.38f)),
                enabled = connected,
                onClick = onInterrupt,
            )
        }
    } else {
        val enabled = connected && hasText && !submitting
        ComposerCircleActionButton(
            icon = Icons.Rounded.ArrowUpward,
            contentDescription = strings.send,
            containerColor = if (enabled) colors.accent else colors.panel,
            contentColor = if (enabled) onAccent else colors.tertiary,
            border = null,
            enabled = enabled,
            onClick = onSubmit,
        )
    }
}

@Composable
private fun ComposerCircleActionButton(
    icon: ImageVector,
    contentDescription: String,
    containerColor: Color,
    contentColor: Color,
    border: BorderStroke?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.size(30.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
        shape = CircleShape,
        color = containerColor,
        border = border,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(imageVector = icon, contentDescription = contentDescription, tint = contentColor, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun GhostControlTrigger(
    icon: ImageVector,
    label: String,
    showChevron: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    iconTint: Color = LocalBothyColors.current.muted,
    labelColor: Color = LocalBothyColors.current.inkSoft,
    secondaryLabel: String? = null,
    hoverFill: Color = LocalBothyColors.current.panel,
    maxLabelWidth: Dp = 130.dp,
) {
    val colors = LocalBothyColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)

    Row(
        modifier = Modifier
            .clip(shape)
            .hoverable(interactionSource)
            .background(if (hovered && enabled) hoverFill else Color.Transparent)
            .clickable(enabled = enabled, interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = if (enabled) iconTint else colors.tertiary, modifier = Modifier.size(14.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = if (enabled) labelColor else colors.tertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = maxLabelWidth),
        )
        if (!secondaryLabel.isNullOrEmpty()) {
            Text(
                text = "· $secondaryLabel",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, fontWeight = FontWeight.Normal),
                color = colors.muted,
                maxLines = 1,
            )
        }
        if (showChevron) {
            Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun ConfirmAllowAllPolicyDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val strings = LocalAppStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.allowAllConfirmTitle) },
        text = { Text(strings.allowAllConfirmBody) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.cancel) } },
        confirmButton = { TextButton(onClick = onConfirm) { Text(strings.confirm) } },
    )
}

private fun shortEffortLabel(effort: String?, isZh: Boolean): String = when (effort) {
    null, "" -> if (isZh) "自动" else "Auto"
    "low" -> if (isZh) "低" else "Low"
    "medium" -> if (isZh) "中" else "Med"
    "high" -> if (isZh) "高" else "High"
    "xhigh" -> if (isZh) "极高" else "XHigh"
    else -> effort
}

private fun confirmationShortLabel(mode: ConfirmationMode, isZh: Boolean): String = when (mode) {
    ConfirmationMode.ASK_EVERY_TIME -> if (isZh) "每次询问" else "Ask"
    ConfirmationMode.ALLOW_CONFIRMED_DOMAINS -> if (isZh) "自动放行" else "Auto"
    ConfirmationMode.ALLOW_ALL_SESSION -> if (isZh) "完全访问" else "Full Access"
    ConfirmationMode.DENY_ALL -> if (isZh) "全部拒绝" else "Deny All"
}
