package cc.noharry.bothy.ui.interactions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.bothy.client.state.ApprovalSessionKey
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.PendingApproval
import cc.noharry.bothy.client.state.dismissApprovalModal
import cc.noharry.bothy.client.state.submitApprovalDecision
import cc.noharry.bothy.ui.design.BothyBadge
import cc.noharry.bothy.ui.design.BothyInfoLine
import cc.noharry.bothy.ui.design.BothySheetHandle
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.coroutines.launch

/**
 * Adaptive modal sheet (Compact) or centered dialog (Expanded) for tool approvals,
 * bound strictly to `(connectionGeneration, pendingId)`.
 *
 * Updates live when richer context arrives, blocks blind approval when context is incomplete,
 * auto-closes on remote resolution/disconnect/generation change, and dismisses without approving
 * so the user can reopen via transcript rows or banners.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApprovalModalSheet(
    store: BothyStore,
    connectionGeneration: Int,
    pendingId: String,
    sessionId: String? = null,
    isExpanded: Boolean = false,
    onDismiss: () -> Unit = {},
) {
    val state by store.state.collectAsState()
    val approval = state.pendingApprovalById(pendingId, sessionId)
    val isValid = state.connected && state.connectionGeneration == connectionGeneration && approval != null

    LaunchedEffect(isValid) {
        if (!isValid) onDismiss()
    }
    if (approval == null || !isValid) return

    val handleUserDismiss = {
        store.dismissApprovalModal(pendingId, sessionId = approval.threadId.ifEmpty { sessionId })
        onDismiss()
    }
    val colors = LocalBothyColors.current

    if (isExpanded) {
        Dialog(onDismissRequest = handleUserDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                modifier = Modifier.padding(24.dp).widthIn(max = 560.dp).fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = colors.elevated,
                border = BorderStroke(1.dp, colors.border),
            ) {
                ApprovalSheetContent(store, state, connectionGeneration, approval, showHandle = false, onClose = handleUserDismiss)
            }
        }
    } else {
        val sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
        ModalBottomSheet(
            onDismissRequest = handleUserDismiss,
            sheetState = sheetState,
            containerColor = colors.elevated,
            contentColor = colors.text,
            dragHandle = null,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            ApprovalSheetContent(store, state, connectionGeneration, approval, showHandle = true, onClose = handleUserDismiss)
        }
    }
}

/** Reactive body content for an active [PendingApproval]. */
@Composable
fun ApprovalSheetContent(
    store: BothyStore,
    state: BothyState,
    connectionGeneration: Int,
    approval: PendingApproval,
    showHandle: Boolean = true,
    onClose: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val evidence = state.approvalEvidenceFor(approval.threadId, approval.pendingId)
    val reverseReq = state.reverseApprovalFor(approval.threadId, approval.pendingId)
    val summary = remember(evidence, reverseReq, approval) { buildApprovalSummary(state, approval) }
    val key = ApprovalSessionKey(approval.threadId, approval.pendingId)
    var inlineError by remember(key) { mutableStateOf<String?>(null) }
    var refreshing by remember(key) { mutableStateOf(false) }

    ApprovalSheetBody(
        approval = approval,
        summary = summary,
        isResponding = isApprovalResponding(state, key),
        refreshing = refreshing,
        inlineError = inlineError,
        showHandle = showHandle,
        onClose = onClose,
        onRefresh = {
            if (refreshing) return@ApprovalSheetBody
            refreshing = true
            inlineError = null
            scope.launch {
                val res = store.runScopedAction { store.refreshActiveThread() }
                if (!res.value && res.error != null) inlineError = res.error
                refreshing = false
            }
        },
        onDecide = { decision ->
            inlineError = null
            store.submitApprovalDecision(
                pendingId = approval.pendingId,
                decision = decision,
                expectedGeneration = connectionGeneration,
                sessionId = approval.threadId.ifEmpty { null },
            )
        },
    )
}

private fun isApprovalResponding(state: BothyState, key: ApprovalSessionKey): Boolean =
    key in state.scopedRespondingApprovals ||
        (state.scopedRespondingApprovals.isEmpty() && key.approvalId in state.respondingApprovalIds)

@Composable
private fun ApprovalSheetBody(
    approval: PendingApproval,
    summary: ApprovalDisplaySummary,
    isResponding: Boolean,
    refreshing: Boolean,
    inlineError: String?,
    showHandle: Boolean,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onDecide: (ApprovalDecision) -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        if (showHandle) {
            BothySheetHandle()
            Spacer(modifier = Modifier.height(14.dp))
        }
        ApprovalHeaderRow(riskLevel = summary.riskLevel, onClose = onClose)
        Spacer(modifier = Modifier.height(14.dp))
        ApprovalDetailsSection(summary = summary)
        if (!approval.hasEssentialContext) ApprovalMissingContextCard(refreshing = refreshing, onRefresh = onRefresh)
        summary.formattedArgs?.let { ApprovalArgumentsSection(it, expandedByDefault = !summary.hasExtractedDetails) }
        if (approval.alwaysAsk) ApprovalAlwaysAskBanner()
        inlineError?.let {
            Spacer(modifier = Modifier.height(10.dp))
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = colors.danger)
        }
        Spacer(modifier = Modifier.height(18.dp))
        ApprovalActionButtons(
            alwaysAsk = approval.alwaysAsk,
            isResponding = isResponding,
            canApprove = !isResponding && approval.hasEssentialContext,
            onDecide = onDecide,
        )
    }
}

@Composable
private fun ApprovalHeaderRow(riskLevel: String?, onClose: () -> Unit) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(colors.activitySoft)
                .padding(8.dp),
        ) {
            Icon(Icons.Outlined.VerifiedUser, contentDescription = null, tint = colors.activity, modifier = Modifier.size(22.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = strings.approvalTitle, style = MaterialTheme.typography.titleLarge, color = colors.text)
            if (!riskLevel.isNullOrEmpty()) {
                Spacer(modifier = Modifier.height(4.dp))
                RiskLevelBadge(riskLevel = riskLevel)
            }
        }
        IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = strings.close, tint = colors.muted, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun RiskLevelBadge(riskLevel: String) {
    val colors = LocalBothyColors.current
    val upper = riskLevel.uppercase()
    val (bg, fg) = when {
        "HIGH" in upper || "CRITICAL" in upper -> colors.danger.copy(alpha = 0.14f) to colors.danger
        "MEDIUM" in upper || "WARN" in upper -> colors.activitySoft to colors.activity
        else -> colors.accentSoft to colors.accent
    }
    BothyBadge(text = riskLevel, containerColor = bg, contentColor = fg)
}

@Composable
private fun ApprovalDetailsSection(summary: ApprovalDisplaySummary) {
    val strings = LocalAppStrings.current
    val isZh = strings.isZh
    if (summary.toolName.isNotEmpty()) BothyInfoLine(strings.approvalToolLabel, summary.toolName)
    if (summary.domain.isNotEmpty()) BothyInfoLine(strings.approvalDomainLabel, summary.domain)
    summary.description?.let { BothyInfoLine(if (isZh) "说明" else "Reason", it) }
    summary.command?.let { BothyInfoLine(if (isZh) "命令" else "Command", it) }
    summary.path?.let { BothyInfoLine(if (isZh) "路径" else "Path", it) }
}

@Composable
private fun ApprovalMissingContextCard(refreshing: Boolean, onRefresh: () -> Unit) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Spacer(modifier = Modifier.height(10.dp))
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.danger.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, colors.danger.copy(alpha = 0.35f)),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = colors.danger, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = strings.approvalContextUnavailable, style = MaterialTheme.typography.bodySmall, color = colors.text)
            }
            Spacer(modifier = Modifier.height(6.dp))
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                TextButton(onClick = onRefresh, enabled = !refreshing) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(text = strings.refresh)
                }
            }
        }
    }
}

@Composable
private fun ApprovalArgumentsSection(formattedArgs: String, expandedByDefault: Boolean) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val copyToClipboard = rememberCopyToClipboard()
    var expanded by remember(formattedArgs) { mutableStateOf(expandedByDefault) }
    var copied by remember(formattedArgs) { mutableStateOf(false) }

    Spacer(modifier = Modifier.height(10.dp))
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(strings.toolArguments, style = MaterialTheme.typography.labelMedium, color = colors.muted, modifier = Modifier.weight(1f))
        IconButton(onClick = { copyToClipboard(formattedArgs); copied = true }, modifier = Modifier.size(28.dp)) {
            Icon(Icons.Rounded.ContentCopy, contentDescription = strings.copy, tint = if (copied) colors.accent else colors.muted, modifier = Modifier.size(15.dp))
        }
        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null, tint = colors.muted, modifier = Modifier.size(20.dp))
    }
    if (expanded) ApprovalJsonCodeBox(formattedArgs = formattedArgs)
}

@Composable
private fun ApprovalJsonCodeBox(formattedArgs: String) {
    val colors = LocalBothyColors.current
    Spacer(modifier = Modifier.height(6.dp))
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
        shape = RoundedCornerShape(12.dp),
        color = colors.codeBg,
        border = BorderStroke(1.dp, colors.border),
    ) {
        SelectionContainer {
            Text(
                text = formattedArgs,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp),
                color = colors.text,
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp),
            )
        }
    }
}

@Composable
private fun ApprovalAlwaysAskBanner() {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Spacer(modifier = Modifier.height(12.dp))
    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), color = colors.activitySoft) {
        Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.Info, contentDescription = null, tint = colors.activity, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = strings.approvalAlwaysAskNote, style = MaterialTheme.typography.bodySmall, color = colors.text)
        }
    }
}

@Composable
private fun ApprovalActionButtons(
    alwaysAsk: Boolean,
    isResponding: Boolean,
    canApprove: Boolean,
    onDecide: (ApprovalDecision) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val allowOnceLabel = when {
        isResponding -> strings.approvalSubmitting
        alwaysAsk -> strings.approvalApprove
        strings.isZh -> "仅此次允许"
        else -> "Allow Once"
    }
    val allowAlwaysLabel = if (strings.isZh) "始终允许" else "Allow Always"

    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { onDecide(ApprovalDecision.DENY) },
                enabled = !isResponding,
                border = BorderStroke(1.dp, if (!isResponding) colors.danger else colors.border),
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(if (isResponding) strings.approvalSubmitting else strings.approvalDeny, color = if (!isResponding) colors.danger else colors.muted)
            }
            Button(
                onClick = { onDecide(ApprovalDecision.APPROVE_ONCE) },
                enabled = canApprove,
                contentPadding = PaddingValues(vertical = 13.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(allowOnceLabel)
            }
        }
        if (!alwaysAsk) {
            FilledTonalButton(
                onClick = { onDecide(ApprovalDecision.APPROVE_SESSION) },
                enabled = canApprove,
                contentPadding = PaddingValues(vertical = 12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (isResponding) strings.approvalSubmitting else allowAlwaysLabel)
            }
        }
    }
}
