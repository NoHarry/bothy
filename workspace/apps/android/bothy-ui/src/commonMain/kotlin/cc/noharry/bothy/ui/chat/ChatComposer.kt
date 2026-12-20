package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.ContextUsage
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.design.ShimmerActivityText
import kotlinx.coroutines.launch

/** Derived UI labels & emphasis for the composer's Agent / Plan mode controls. */
data class ComposerPlanModeState(
    val modeLabel: String,
    val badgeLabel: String?,
    val placeholderHint: String,
    val accentActive: Boolean,
)

/** Computes localized composer toggle label, active badge, and input hint for [planMode]. */
fun resolveComposerPlanModeState(
    planMode: Boolean,
    isRunning: Boolean,
    strings: AppStrings,
): ComposerPlanModeState {
    val modeLabel = if (planMode) {
        if (strings.isZh) "规划" else "Plan"
    } else {
        if (strings.isZh) "执行" else "Agent"
    }
    val badgeLabel = if (planMode) {
        if (strings.isZh) "规划模式 · 只读" else "Plan · Read-only"
    } else {
        null
    }
    val hint = when {
        isRunning -> strings.composerSteerHint
        planMode -> if (strings.isZh) "描述任务，小博将只读分析并输出方案…" else "Describe a task to explore and plan (read-only)…"
        else -> strings.composerHint
    }
    return ComposerPlanModeState(
        modeLabel = modeLabel,
        badgeLabel = badgeLabel,
        placeholderHint = hint,
        accentActive = planMode,
    )
}

/**
 * Pure draft-clearing rule after send/steer completes: only clear the draft when the server
 * accepted the submission and the user has not edited the field while the call was in flight.
 */
fun shouldClearComposerDraft(
    accepted: Boolean,
    submittedText: String,
    currentText: String,
): Boolean = accepted && currentText.trim() == submittedText

/** Dispatches send or steer, awaiting the server acceptance flag and preserving rejected drafts. */
internal suspend fun executeComposerSubmission(
    submittedText: String,
    isRunning: Boolean,
    currentText: () -> String,
    onClearText: () -> Unit,
    onSend: suspend (String) -> Boolean,
    onSteer: suspend (String) -> Boolean,
): Boolean {
    val accepted = if (isRunning) onSteer(submittedText) else onSend(submittedText)
    if (shouldClearComposerDraft(accepted, submittedText, currentText())) {
        onClearText()
    }
    return accepted
}

/**
 * Bottom message composer switching cleanly between Send (idle) and Steer + Stop (running).
 * On expanded/Desktop layouts, supports `Enter` to send and `Shift+Enter` for newline,
 * plus an optional [desktopControlBar] slot for reasoning/approval/sandbox/workspace controls.
 */
@Composable
fun ChatComposer(
    connected: Boolean,
    isRunning: Boolean,
    activity: RunActivity,
    activityTool: String,
    contextUsage: ContextUsage,
    onSend: suspend (String) -> Boolean,
    onSteer: suspend (String) -> Boolean,
    onInterrupt: suspend () -> Boolean,
    modifier: Modifier = Modifier,
    isExpanded: Boolean = false,
    desktopControlBar: (@Composable () -> Unit)? = null,
    planMode: Boolean = false,
    onTogglePlanMode: (suspend (Boolean) -> Boolean)? = null,
) {
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var togglingPlanMode by remember { mutableStateOf(false) }
    val planPresentation = remember(planMode, isRunning, strings) {
        resolveComposerPlanModeState(planMode = planMode, isRunning = isRunning, strings = strings)
    }
    val onSubmit = rememberComposerSubmit(
        textProvider = { text }, connected = connected, isRunning = isRunning, submitting = submitting,
        onSubmittingChange = { submitting = it }, onClearText = { text = "" }, onSend = onSend, onSteer = onSteer,
    )
    val togglePlan = rememberPlanModeToggle(planMode, togglingPlanMode, { togglingPlanMode = it }, onTogglePlanMode)

    ComposerContainer(
        statusText = if (isRunning) strings.activityLabel(activity, activityTool) else "",
        contextPercent = contextUsage.percentText,
        planPresentation = planPresentation,
        showPlanToggle = onTogglePlanMode != null,
        planToggleEnabled = connected && !togglingPlanMode,
        onTogglePlanMode = togglePlan,
        isExpanded = isExpanded,
        desktopControlBar = desktopControlBar,
        modifier = modifier,
    ) {
        ComposerInputRow(
            text = text, hint = planPresentation.placeholderHint, planModeActive = planPresentation.accentActive,
            connected = connected, isRunning = isRunning, hasText = text.trim().isNotEmpty(), submitting = submitting,
            enterToSend = isExpanded, onTextChange = { text = it }, onSubmit = onSubmit,
            onInterrupt = { scope.launch { onInterrupt() } },
        )
    }
}

@Composable
private fun rememberPlanModeToggle(
    planMode: Boolean,
    toggling: Boolean,
    onTogglingChange: (Boolean) -> Unit,
    onTogglePlanMode: (suspend (Boolean) -> Boolean)?,
): () -> Unit {
    val scope = rememberCoroutineScope()
    return {
        if (onTogglePlanMode != null && !toggling) {
            onTogglingChange(true)
            scope.launch {
                try {
                    onTogglePlanMode(!planMode)
                } finally {
                    onTogglingChange(false)
                }
            }
        }
    }
}

@Composable
private fun rememberComposerSubmit(
    textProvider: () -> String,
    connected: Boolean,
    isRunning: Boolean,
    submitting: Boolean,
    onSubmittingChange: (Boolean) -> Unit,
    onClearText: () -> Unit,
    onSend: suspend (String) -> Boolean,
    onSteer: suspend (String) -> Boolean,
): () -> Unit {
    val scope = rememberCoroutineScope()
    return {
        val trimmed = textProvider().trim()
        if (trimmed.isNotEmpty() && connected && !submitting) {
            onSubmittingChange(true)
            scope.launch {
                try {
                    executeComposerSubmission(
                        submittedText = trimmed,
                        isRunning = isRunning,
                        currentText = textProvider,
                        onClearText = onClearText,
                        onSend = onSend,
                        onSteer = onSteer,
                    )
                } finally {
                    onSubmittingChange(false)
                }
            }
        }
    }
}

@Composable
private fun ComposerContainer(
    statusText: String,
    contextPercent: String?,
    planPresentation: ComposerPlanModeState,
    showPlanToggle: Boolean,
    planToggleEnabled: Boolean,
    onTogglePlanMode: () -> Unit,
    isExpanded: Boolean,
    desktopControlBar: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
    inputContent: @Composable () -> Unit,
) {
    val colors = LocalBothyColors.current
    val showStatusStrip = statusText.isNotEmpty() || contextPercent != null || showPlanToggle || planPresentation.accentActive
    Column(modifier = modifier.fillMaxWidth().background(colors.bg)) {
        if (planPresentation.accentActive) {
            HorizontalDivider(thickness = 1.dp, color = colors.accent.copy(alpha = 0.45f))
        } else {
            BothyDivider()
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(modifier = Modifier.fillMaxWidth().widthIn(max = if (isExpanded) 860.dp else 640.dp)) {
                if (showStatusStrip) {
                    ComposerStatusRow(
                        statusText = statusText,
                        contextPercent = contextPercent,
                        planPresentation = planPresentation,
                        showPlanToggle = showPlanToggle,
                        planToggleEnabled = planToggleEnabled,
                        onTogglePlanMode = onTogglePlanMode,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                if (desktopControlBar != null) {
                    desktopControlBar()
                    Spacer(modifier = Modifier.height(8.dp))
                }
                inputContent()
            }
        }
    }
}

@Composable
private fun ComposerStatusRow(
    statusText: String,
    contextPercent: String?,
    planPresentation: ComposerPlanModeState,
    showPlanToggle: Boolean,
    planToggleEnabled: Boolean,
    onTogglePlanMode: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showPlanToggle) {
            PlanModeToggleChip(
                label = planPresentation.modeLabel,
                active = planPresentation.accentActive,
                enabled = planToggleEnabled,
                onClick = onTogglePlanMode,
            )
        }
        ComposerActivityLabel(
            statusText = statusText,
            planBadge = planPresentation.badgeLabel,
            modifier = Modifier.weight(1f),
        )
        if (contextPercent != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.panel,
                border = BorderStroke(1.dp, colors.borderSubtle),
            ) {
                Text(
                    text = "${strings.contextUsageLabel} $contextPercent",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun ComposerActivityLabel(
    statusText: String,
    planBadge: String?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        if (statusText.isNotEmpty()) {
            ShimmerActivityText(
                text = statusText,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                baseColor = colors.muted,
                highlightColor = colors.activity,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else if (planBadge != null) {
            Text(
                text = planBadge,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = colors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlanModeToggleChip(
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(999.dp)
    val bg = if (active) colors.accentSoft else colors.panel
    val fg = if (active) colors.accent else colors.muted
    val border = if (active) colors.accent.copy(alpha = 0.55f) else colors.border
    Surface(
        modifier = Modifier
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = bg,
        border = BorderStroke(1.dp, border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (active) Icons.Rounded.Explore else Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(13.dp),
            )
            Spacer(modifier = Modifier.width(5.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = fg,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ComposerInputRow(
    text: String,
    hint: String,
    planModeActive: Boolean,
    connected: Boolean,
    isRunning: Boolean,
    hasText: Boolean,
    submitting: Boolean,
    enterToSend: Boolean,
    onTextChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Bottom,
    ) {
        ComposerTextField(
            text = text,
            hint = hint,
            planModeActive = planModeActive,
            enabled = connected,
            canSubmitOnEnter = enterToSend && connected && hasText && !submitting,
            interceptBareEnter = enterToSend,
            onTextChange = onTextChange,
            onSubmit = onSubmit,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        ComposerActionButtons(
            connected = connected,
            isRunning = isRunning,
            hasText = hasText,
            submitting = submitting,
            onSubmit = onSubmit,
            onInterrupt = onInterrupt,
        )
    }
}

@Composable
private fun ComposerTextField(
    text: String,
    hint: String,
    planModeActive: Boolean,
    enabled: Boolean,
    canSubmitOnEnter: Boolean,
    interceptBareEnter: Boolean,
    onTextChange: (String) -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val unfocusedBorder = if (planModeActive) colors.accent.copy(alpha = 0.55f) else colors.border
    OutlinedTextField(
        value = text,
        onValueChange = onTextChange,
        enabled = enabled,
        minLines = 1,
        maxLines = 5,
        placeholder = { Text(hint, style = MaterialTheme.typography.bodyMedium, color = colors.muted) },
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = colors.panel,
            unfocusedContainerColor = colors.panel,
            disabledContainerColor = colors.panel,
            focusedBorderColor = colors.accent,
            unfocusedBorderColor = unfocusedBorder,
        ),
        modifier = modifier.onPreviewKeyEvent { event ->
            if (interceptBareEnter && isBareEnterKeyDown(event)) {
                if (canSubmitOnEnter) onSubmit()
                true
            } else {
                false
            }
        },
    )
}

@Composable
private fun ComposerActionButtons(
    connected: Boolean,
    isRunning: Boolean,
    hasText: Boolean,
    submitting: Boolean,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
) {
    val strings = LocalAppStrings.current
    if (isRunning) {
        RunningComposerButtons(
            connected = connected,
            hasText = hasText,
            submitting = submitting,
            onSteer = onSubmit,
            onInterrupt = onInterrupt,
        )
    } else {
        FilledIconButton(onClick = onSubmit, enabled = connected && hasText && !submitting) {
            Icon(Icons.Rounded.ArrowUpward, contentDescription = strings.send)
        }
    }
}

@Composable
private fun RunningComposerButtons(
    connected: Boolean,
    hasText: Boolean,
    submitting: Boolean,
    onSteer: () -> Unit,
    onInterrupt: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val onActivity = if (colors.isDark) Color(0xFF2D1600) else Color.White
    val onDanger = if (colors.isDark) Color(0xFF410002) else Color.White

    if (hasText) {
        FilledIconButton(
            onClick = onSteer,
            enabled = connected && !submitting,
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.activity, contentColor = onActivity),
        ) {
            Icon(Icons.AutoMirrored.Rounded.AltRoute, contentDescription = strings.steer)
        }
        Spacer(modifier = Modifier.width(6.dp))
        OutlinedIconButton(
            onClick = onInterrupt,
            enabled = connected,
            border = BorderStroke(1.dp, colors.border),
        ) {
            Icon(Icons.Rounded.Stop, contentDescription = strings.stop, tint = colors.danger)
        }
    } else {
        FilledIconButton(
            onClick = onInterrupt,
            enabled = connected,
            colors = IconButtonDefaults.filledIconButtonColors(containerColor = colors.danger, contentColor = onDanger),
        ) {
            Icon(Icons.Rounded.Stop, contentDescription = strings.stop)
        }
    }
}

private fun isBareEnterKeyDown(event: KeyEvent): Boolean =
    event.type == KeyEventType.KeyDown &&
        (event.key == Key.Enter || event.key == Key.NumPadEnter) &&
        !event.isShiftPressed &&
        !event.isCtrlPressed &&
        !event.isAltPressed &&
        !event.isMetaPressed
