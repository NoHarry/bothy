package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Input
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.InteractionDecision
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.InteractionResponse
import cc.noharry.bothy.client.state.ApprovalSessionKey
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.PendingApproval
import cc.noharry.bothy.client.state.dismissApprovalModal
import cc.noharry.bothy.client.state.respondInteraction
import cc.noharry.bothy.client.state.submitApprovalDecision
import cc.noharry.bothy.ui.design.BothyBadge
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.interactions.ApprovalDisplaySummary
import cc.noharry.bothy.ui.interactions.buildApprovalSummary
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.coroutines.launch

/**
 * Inline approval dock anchored cleanly at the top of [DesktopCardComposer] so the user can
 * inspect transcript context and diffs while approving or denying a tool call.
 */
@Composable
internal fun DesktopInlineApprovalDock(
    store: BothyStore,
    state: BothyState,
    approval: PendingApproval,
    onOpenFileInInspector: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()
    val evidence = state.approvalEvidenceFor(approval.threadId, approval.pendingId)
    val reverseReq = state.reverseApprovalFor(approval.threadId, approval.pendingId)
    val summary = remember(evidence, reverseReq, approval) { buildApprovalSummary(state, approval) }
    val key = ApprovalSessionKey(approval.threadId, approval.pendingId)
    val isResponding = key in state.scopedRespondingApprovals ||
        (state.scopedRespondingApprovals.isEmpty() && approval.pendingId in state.respondingApprovalIds)
    var showRawJson by remember(key) { mutableStateOf(!summary.hasExtractedDetails) }
    var refreshing by remember(key) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.activitySoft.copy(alpha = if (colors.isDark) 0.34f else 0.48f))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ApprovalDockHeader(summary) { store.dismissApprovalModal(approval.pendingId, approval.threadId.ifEmpty { null }) }
        ApprovalDockSummaryBody(summary = summary, onOpenFileInInspector = onOpenFileInInspector)
        if (!approval.hasEssentialContext) {
            ApprovalDockMissingContextRow(refreshing) {
                if (!refreshing) {
                    refreshing = true
                    scope.launch { store.runScopedAction { store.refreshActiveThread() }; refreshing = false }
                }
            }
        }
        summary.formattedArgs?.let { ApprovalDockRawDetailsToggle(it, showRawJson) { showRawJson = !showRawJson } }
        if (approval.alwaysAsk) ApprovalDockAlwaysAskNote()
        ApprovalDockActionsRow(approval.alwaysAsk, isResponding, !isResponding && approval.hasEssentialContext) { decision ->
            store.submitApprovalDecision(approval.pendingId, decision, state.connectionGeneration, approval.threadId.ifEmpty { null })
        }
    }
}

@Composable
private fun ApprovalDockHeader(
    summary: ApprovalDisplaySummary,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(colors.activity))
        Text(
            text = strings.approvalTitle,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
        )
        if (summary.toolName.isNotEmpty()) {
            BothyBadge(
                text = summary.toolName,
                containerColor = colors.elevated,
                contentColor = colors.text,
            )
        }
        summary.riskLevel?.let { risk ->
            val high = "HIGH" in risk.uppercase() || "CRITICAL" in risk.uppercase()
            BothyBadge(
                text = risk,
                containerColor = if (high) colors.danger.copy(alpha = 0.16f) else colors.accentSoft,
                contentColor = if (high) colors.danger else colors.accent,
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        IconButton(onClick = onDismiss, modifier = Modifier.size(26.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = strings.close, tint = colors.muted, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun ApprovalDockSummaryBody(
    summary: ApprovalDisplaySummary,
    onOpenFileInInspector: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    summary.description?.let { desc ->
        Text(text = desc, style = MaterialTheme.typography.bodySmall, color = colors.inkSoft)
    }
    summary.command?.let { cmd ->
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(8.dp),
            color = colors.codeBg,
            border = BorderStroke(1.dp, colors.borderSubtle),
        ) {
            Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 7.dp)) {
                SelectionContainer {
                    Text(
                        text = "$ $cmd",
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.text),
                    )
                }
            }
        }
    }
    summary.path?.let { path ->
        Text(
            text = path,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                textDecoration = TextDecoration.Underline,
            ),
            color = colors.accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .clickable { onOpenFileInInspector(path) }
                .padding(horizontal = 2.dp, vertical = 1.dp),
        )
    }
}

@Composable
private fun ApprovalDockMissingContextRow(
    refreshing: Boolean,
    onRefresh: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.danger.copy(alpha = 0.10f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = colors.danger, modifier = Modifier.size(15.dp))
        Text(
            text = strings.approvalContextUnavailable,
            style = MaterialTheme.typography.bodySmall,
            color = colors.danger,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRefresh, enabled = !refreshing, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(4.dp))
            Text(strings.refresh, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun ApprovalDockRawDetailsToggle(
    formattedArgs: String,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val copyToClipboard = rememberCopyToClipboard()
    var copied by remember(formattedArgs) { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable(onClick = onToggle).padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = strings.toolArguments, style = MaterialTheme.typography.labelSmall, color = colors.muted, modifier = Modifier.weight(1f))
            IconButton(onClick = { copyToClipboard(formattedArgs); copied = true }, modifier = Modifier.size(22.dp)) {
                Icon(
                    imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    contentDescription = strings.copy,
                    tint = if (copied) colors.success else colors.muted,
                    modifier = Modifier.size(13.dp),
                )
            }
            Icon(
                imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = colors.muted,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) ApprovalRawJsonPreviewBox(formattedArgs = formattedArgs)
    }
}

@Composable
private fun ApprovalRawJsonPreviewBox(formattedArgs: String) {
    val colors = LocalBothyColors.current
    val preview = remember(formattedArgs) { formattedArgs.lines().take(18).joinToString("\n") }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = colors.codeBg,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(8.dp)) {
            SelectionContainer {
                Text(
                    text = preview,
                    style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, lineHeight = 16.sp, color = colors.text),
                )
            }
        }
    }
}

@Composable
private fun ApprovalDockAlwaysAskNote() {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Outlined.Info, contentDescription = null, tint = colors.activity, modifier = Modifier.size(14.dp))
        Text(text = strings.approvalAlwaysAskNote, style = MaterialTheme.typography.labelSmall, color = colors.muted)
    }
}

@Composable
private fun ApprovalDockActionsRow(
    alwaysAsk: Boolean,
    isResponding: Boolean,
    canApprove: Boolean,
    onDecide: (ApprovalDecision) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val allowOnce = if (isResponding) strings.approvalSubmitting else if (strings.isZh) "仅此次允许" else "Allow Once"
    val allowSession = if (strings.isZh) "本会话允许" else "Allow Session"

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedButton(
            onClick = { onDecide(ApprovalDecision.DENY) },
            enabled = !isResponding,
            border = BorderStroke(1.dp, if (!isResponding) colors.danger else colors.border),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            shape = RoundedCornerShape(9.dp),
        ) {
            Text(strings.approvalDeny, style = MaterialTheme.typography.labelMedium, color = if (!isResponding) colors.danger else colors.muted)
        }
        if (!alwaysAsk) {
            FilledTonalButton(
                onClick = { onDecide(ApprovalDecision.APPROVE_SESSION) },
                enabled = canApprove,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                shape = RoundedCornerShape(9.dp),
            ) {
                Text(allowSession, style = MaterialTheme.typography.labelMedium)
            }
        }
        Button(
            onClick = { onDecide(ApprovalDecision.APPROVE_ONCE) },
            enabled = canApprove,
            colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            shape = RoundedCornerShape(9.dp),
        ) {
            Text(allowOnce, style = MaterialTheme.typography.labelMedium)
        }
    }
}

/** Compact inline elicitation dock when an MCP interaction request is pending and no approval is active. */
@Composable
internal fun DesktopInlineElicitationDock(
    store: BothyStore,
    request: InteractionRequest,
    onOpenElicitationModal: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var submitting by remember(request.interactionId) { mutableStateOf(false) }
    val respondQuick: (InteractionDecision) -> Unit = { decision ->
        if (!submitting) {
            submitting = true
            scope.launch { store.respondInteraction(request.interactionId, InteractionResponse(decision)); submitting = false }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.accentSoft.copy(alpha = if (colors.isDark) 0.45f else 0.65f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.AutoMirrored.Rounded.Input, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
        ElicitationDockInfo(request = request, modifier = Modifier.weight(1f))
        TextButton(onClick = { respondQuick(InteractionDecision.CANCEL) }, enabled = !submitting) {
            Text(strings.cancel, style = MaterialTheme.typography.labelMedium)
        }
        OutlinedButton(
            onClick = { respondQuick(InteractionDecision.DECLINE) },
            enabled = !submitting,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(strings.interactionDecline, style = MaterialTheme.typography.labelMedium)
        }
        Button(
            onClick = onOpenElicitationModal,
            enabled = !submitting,
            colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            shape = RoundedCornerShape(8.dp),
        ) {
            Text(if (strings.isZh) "填写信息" else "Respond", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun ElicitationDockInfo(request: InteractionRequest, modifier: Modifier = Modifier) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Column(modifier = modifier) {
        Text(
            text = request.title.ifBlank { strings.interactionTitle },
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (request.message.isNotBlank()) {
            Text(
                text = request.message,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Floating `/` slash command and `@file` mention popup anchored directly above the composer card. */
@Composable
internal fun DesktopComposerAutocompletePopup(
    slashMatches: List<SlashCommandSpec>,
    atMention: AtMentionMatch?,
    fileMatches: List<String>,
    searchingFiles: Boolean,
    selectedIndex: Int,
    onSelectSlash: (SlashCommandSpec) -> Unit,
    onSelectFile: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val showingSlash = slashMatches.isNotEmpty()
    val showingFiles = !showingSlash && atMention != null
    if (!showingSlash && !showingFiles) return

    Surface(
        modifier = modifier.fillMaxWidth().padding(bottom = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = colors.elevated,
        border = BorderStroke(1.dp, colors.border),
        shadowElevation = 4.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp).padding(vertical = 4.dp)) {
            if (showingSlash) {
                slashMatches.take(9).forEachIndexed { idx, spec ->
                    SlashSuggestionRow(
                        spec = spec,
                        isZh = isZh,
                        selected = idx == selectedIndex,
                        onClick = { onSelectSlash(spec) },
                    )
                }
            } else {
                AtMentionPopupContent(
                    query = atMention?.query.orEmpty(),
                    fileMatches = fileMatches,
                    searching = searchingFiles,
                    selectedIndex = selectedIndex,
                    onSelectFile = onSelectFile,
                )
            }
        }
    }
}

@Composable
private fun SlashSuggestionRow(
    spec: SlashCommandSpec,
    isZh: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) colors.accentSoft.copy(alpha = 0.65f) else colors.elevated)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.Terminal, contentDescription = null, tint = colors.accent, modifier = Modifier.size(14.dp))
        Text(
            text = spec.command,
            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
            color = colors.text,
        )
        Text(
            text = spec.title(isZh),
            style = MaterialTheme.typography.labelMedium,
            color = colors.inkSoft,
        )
        Text(
            text = spec.description(isZh),
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun AtMentionPopupContent(
    query: String,
    fileMatches: List<String>,
    searching: Boolean,
    selectedIndex: Int,
    onSelectFile: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    if (searching && fileMatches.isEmpty()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.8.dp, color = colors.accent)
            Text(text = if (isZh) "正在搜索工作区文件…" else "Searching workspace files…", style = MaterialTheme.typography.bodySmall, color = colors.muted)
        }
        return
    }
    if (fileMatches.isEmpty()) {
        Text(
            text = if (isZh) "未找到匹配文件：$query" else "No matching files for \"$query\"",
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
        return
    }
    fileMatches.take(8).forEachIndexed { idx, path ->
        AtMentionFileRow(path = path, selected = idx == selectedIndex, onClick = { onSelectFile(path) })
    }
}

@Composable
private fun AtMentionFileRow(path: String, selected: Boolean, onClick: () -> Unit) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) colors.accentSoft.copy(alpha = 0.65f) else colors.elevated)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Outlined.Description, contentDescription = null, tint = colors.accent, modifier = Modifier.size(14.dp))
        Text(
            text = path,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
