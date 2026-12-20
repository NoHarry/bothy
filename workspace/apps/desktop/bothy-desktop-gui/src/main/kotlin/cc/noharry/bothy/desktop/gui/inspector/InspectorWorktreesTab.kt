package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.MergeType
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.WorktreeDiffResult
import cc.noharry.bothy.client.protocol.WorktreeIntegrateResult
import cc.noharry.bothy.client.protocol.WorktreeSummaryDto
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.diffWorktree
import cc.noharry.bothy.client.state.discardWorktree
import cc.noharry.bothy.client.state.integrateWorktree
import cc.noharry.bothy.client.state.refreshWorktrees
import cc.noharry.bothy.ui.design.BothyBadge
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/** Pending explicit user confirmation state returned when `integrateWorktree(confirm = false)` requires review. */
internal data class PendingWorktreeIntegration(
    val worktree: WorktreeSummaryDto,
    val message: String,
    val conflicts: List<String> = emptyList(),
    val changedFiles: List<String> = worktree.changedFiles,
)

/** Structured outcome of one worktree integration attempt. */
internal sealed interface WorktreeIntegrateOutcome {
    data class Completed(val notice: String, val refreshGit: Boolean) : WorktreeIntegrateOutcome
    data class NeedsConfirmation(val pending: PendingWorktreeIntegration) : WorktreeIntegrateOutcome
    data class Failed(val notice: String) : WorktreeIntegrateOutcome
}

/**
 * Executes a single worktree integration RPC step. Call with `confirm = false` first so dirty or
 * protected worktrees return [WorktreeIntegrateOutcome.NeedsConfirmation] before committing.
 */
internal suspend fun runWorktreeIntegrateAttempt(
    worktree: WorktreeSummaryDto,
    confirm: Boolean,
    isZh: Boolean,
    integrate: suspend (String, Boolean) -> WorktreeIntegrateResult?,
): WorktreeIntegrateOutcome {
    val res = integrate(worktree.workspaceId, confirm)
        ?: return WorktreeIntegrateOutcome.Failed(formatIntegrateMessage(worktree.memberId, false, null, null, emptyList(), isZh))
    if (!confirm && res.requiresConfirmation) {
        return WorktreeIntegrateOutcome.NeedsConfirmation(
            PendingWorktreeIntegration(
                worktree = worktree,
                message = res.message,
                conflicts = res.conflicts,
                changedFiles = worktree.changedFiles,
            ),
        )
    }
    val notice = formatIntegrateMessage(worktree.memberId, res.ok, res.mergedSha, res.message, res.conflicts, isZh)
    return if (res.ok) WorktreeIntegrateOutcome.Completed(notice, refreshGit = true) else WorktreeIntegrateOutcome.Failed(notice)
}

private class WorktreesTabUiState {
    var activeDiff by mutableStateOf<WorktreeDiffResult?>(null)
    var busyWorktreeId by mutableStateOf<String?>(null)
    var statusNotice by mutableStateOf<String?>(null)
    var pendingDiscard by mutableStateOf<WorktreeSummaryDto?>(null)
    var pendingIntegrate by mutableStateOf<PendingWorktreeIntegration?>(null)

    fun applyIntegrateOutcome(wt: WorktreeSummaryDto, outcome: WorktreeIntegrateOutcome, onRefreshGit: () -> Unit) {
        when (outcome) {
            is WorktreeIntegrateOutcome.NeedsConfirmation -> pendingIntegrate = outcome.pending
            is WorktreeIntegrateOutcome.Completed -> {
                if (activeDiff?.workspaceId == wt.workspaceId) activeDiff = null
                statusNotice = outcome.notice
                if (outcome.refreshGit) onRefreshGit()
            }
            is WorktreeIntegrateOutcome.Failed -> statusNotice = outcome.notice
        }
    }
}

/** Worktrees inspector tab for reviewing worktree diffs, integrating, or discarding with confirmation. */
@Composable
fun InspectorWorktreesTab(
    store: BothyStore,
    state: BothyState,
    onRefreshGit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val isZh = LocalAppStrings.current.isZh
    val ui = remember { WorktreesTabUiState() }

    LaunchedEffect(state.connected) { if (state.connected) store.refreshWorktrees() }

    WorktreesConfirmationDialogs(
        pendingDiscard = ui.pendingDiscard,
        pendingIntegrate = ui.pendingIntegrate,
        onDismissDiscard = { ui.pendingDiscard = null },
        onConfirmDiscard = { target ->
            ui.pendingDiscard = null
            scope.launch { performDiscardWorktree(store, ui, target, isZh, onRefreshGit) }
        },
        onDismissIntegrate = { ui.pendingIntegrate = null },
        onConfirmIntegrate = { target ->
            ui.pendingIntegrate = null
            scope.launch { performIntegrateWorktree(store, ui, target.worktree, confirm = true, isZh, onRefreshGit) }
        },
    )

    WorktreesTabBody(
        worktrees = state.worktrees,
        activeDiff = ui.activeDiff,
        busyWorktreeId = ui.busyWorktreeId,
        statusNotice = ui.statusNotice,
        onClearNotice = { ui.statusNotice = null },
        onCloseDiff = { ui.activeDiff = null },
        onViewDiff = { wt -> scope.launch { ui.busyWorktreeId = wt.workspaceId; ui.activeDiff = store.diffWorktree(wt.workspaceId); ui.busyWorktreeId = null } },
        onIntegrate = { wt -> scope.launch { performIntegrateWorktree(store, ui, wt, confirm = false, isZh, onRefreshGit) } },
        onRequestDiscard = { ui.pendingDiscard = it },
        modifier = modifier,
    )
}

private suspend fun performDiscardWorktree(
    store: BothyStore,
    ui: WorktreesTabUiState,
    target: WorktreeSummaryDto,
    isZh: Boolean,
    onRefreshGit: () -> Unit,
) {
    ui.busyWorktreeId = target.workspaceId
    val ok = store.discardWorktree(target.workspaceId, confirm = true)
    if (ok && ui.activeDiff?.workspaceId == target.workspaceId) ui.activeDiff = null
    ui.statusNotice = formatDiscardMessage(target.memberId, ok, isZh)
    ui.busyWorktreeId = null
    if (ok) onRefreshGit()
}

private suspend fun performIntegrateWorktree(
    store: BothyStore,
    ui: WorktreesTabUiState,
    worktree: WorktreeSummaryDto,
    confirm: Boolean,
    isZh: Boolean,
    onRefreshGit: () -> Unit,
) {
    ui.busyWorktreeId = worktree.workspaceId
    val outcome = runWorktreeIntegrateAttempt(worktree, confirm = confirm, isZh = isZh, integrate = store::integrateWorktree)
    ui.applyIntegrateOutcome(worktree, outcome, onRefreshGit)
    ui.busyWorktreeId = null
}

@Composable
private fun WorktreesConfirmationDialogs(
    pendingDiscard: WorktreeSummaryDto?,
    pendingIntegrate: PendingWorktreeIntegration?,
    onDismissDiscard: () -> Unit,
    onConfirmDiscard: (WorktreeSummaryDto) -> Unit,
    onDismissIntegrate: () -> Unit,
    onConfirmIntegrate: (PendingWorktreeIntegration) -> Unit,
) {
    pendingDiscard?.let { target ->
        DiscardWorktreeConfirmDialog(
            worktree = target,
            onDismiss = onDismissDiscard,
            onConfirm = { onConfirmDiscard(target) },
        )
    }
    pendingIntegrate?.let { target ->
        IntegrateWorktreeConfirmDialog(
            pending = target,
            onDismiss = onDismissIntegrate,
            onConfirm = { onConfirmIntegrate(target) },
        )
    }
}

@Composable
private fun WorktreesTabBody(
    worktrees: List<WorktreeSummaryDto>,
    activeDiff: WorktreeDiffResult?,
    busyWorktreeId: String?,
    statusNotice: String?,
    onClearNotice: () -> Unit,
    onCloseDiff: () -> Unit,
    onViewDiff: (WorktreeSummaryDto) -> Unit,
    onIntegrate: (WorktreeSummaryDto) -> Unit,
    onRequestDiscard: (WorktreeSummaryDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    Column(modifier = modifier.fillMaxSize()) {
        if (!statusNotice.isNullOrBlank()) {
            WorktreeStatusBanner(message = statusNotice, onDismiss = onClearNotice)
            BothyDivider()
        }
        if (worktrees.isEmpty()) {
            InspectorEmptyState(
                title = if (isZh) "暂无活动工作树" else "No active worktrees",
                subtitle = if (isZh) "并行协作任务创建隔离分支后会显示在这里" else "Isolated task worktrees appear here when created",
                modifier = Modifier.weight(1f),
            )
            return
        }
        InspectorScrollableList(
            contentPadding = PaddingValues(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().weight(if (activeDiff != null) 0.45f else 1f),
        ) {
            items(worktrees, key = { it.workspaceId }) { wt ->
                WorktreeCard(
                    worktree = wt,
                    busy = busyWorktreeId == wt.workspaceId,
                    selected = activeDiff?.workspaceId == wt.workspaceId,
                    onViewDiff = { onViewDiff(wt) },
                    onIntegrate = { onIntegrate(wt) },
                    onRequestDiscard = { onRequestDiscard(wt) },
                )
            }
        }
        if (activeDiff != null) {
            BothyDivider()
            WorktreeDiffSection(diff = activeDiff, onClose = onCloseDiff, modifier = Modifier.fillMaxWidth().weight(0.55f))
        }
    }
}

@Composable
private fun WorktreeCard(
    worktree: WorktreeSummaryDto,
    busy: Boolean,
    selected: Boolean,
    onViewDiff: () -> Unit,
    onIntegrate: () -> Unit,
    onRequestDiscard: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val meta = formatWorktreeMeta(worktree, isZh)
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.elevated,
        border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            WorktreeCardHeader(worktree = worktree)
            Text(
                text = meta,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            WorktreeCardActions(busy = busy, onViewDiff = onViewDiff, onIntegrate = onIntegrate, onRequestDiscard = onRequestDiscard)
        }
    }
}

@Composable
private fun WorktreeCardActions(
    busy: Boolean,
    onViewDiff: () -> Unit,
    onIntegrate: () -> Unit,
    onRequestDiscard: () -> Unit,
) {
    val isZh = LocalAppStrings.current.isZh
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        InspectorChipButton(icon = Icons.Rounded.Difference, label = if (isZh) "差异" else "Diff", enabled = !busy, onClick = onViewDiff)
        InspectorChipButton(icon = Icons.Rounded.MergeType, label = if (isZh) "合并" else "Integrate", enabled = !busy, accent = true, onClick = onIntegrate)
        InspectorChipButton(icon = Icons.Rounded.DeleteOutline, label = if (isZh) "丢弃" else "Discard", enabled = !busy, danger = true, onClick = onRequestDiscard)
    }
}

private fun formatWorktreeMeta(worktree: WorktreeSummaryDto, isZh: Boolean): String = buildString {
    append(worktree.branch ?: worktree.workspaceId.take(12))
    if (worktree.changedFiles.isNotEmpty()) {
        append(" · ")
        append(if (isZh) "${worktree.changedFiles.size} 文件变更" else "${worktree.changedFiles.size} changed")
    }
}

private fun formatDiscardMessage(memberId: String, ok: Boolean, isZh: Boolean): String = when {
    ok -> if (isZh) "已丢弃工作树 $memberId" else "Discarded worktree $memberId"
    else -> if (isZh) "丢弃工作树失败" else "Failed to discard worktree"
}

@Composable
private fun WorktreeCardHeader(worktree: WorktreeSummaryDto) {
    val colors = LocalBothyColors.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = worktree.memberId,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (worktree.role.isNotBlank()) {
            BothyBadge(text = worktree.role, containerColor = colors.codeBg, contentColor = colors.muted)
        }
        val stateBg = if (worktree.dirty) colors.activitySoft else colors.accentSoft
        val stateFg = if (worktree.dirty) colors.activity else colors.accent
        BothyBadge(text = worktree.state, containerColor = stateBg, contentColor = stateFg)
    }
}

@Composable
private fun WorktreeDiffSection(
    diff: WorktreeDiffResult,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val lines = remember(diff.diff) { parseUnifiedDiff(diff.diff) }
    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = diff.branch ?: diff.workspaceId,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (diff.truncated) {
                Text(
                    text = if (isZh) "已截断" else "Truncated",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.warning,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
            IconButton(onClick = onClose, modifier = Modifier.size(22.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.dp))
            }
        }
        BothyDivider()
        val emptyMsg = diff.message.ifBlank { if (isZh) "工作树暂无差异" else "No diff in worktree" }
        UnifiedDiffViewer(lines = lines, emptyMessage = emptyMsg, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun WorktreeStatusBanner(message: String, onDismiss: () -> Unit) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = message, style = MaterialTheme.typography.bodySmall, color = colors.text, modifier = Modifier.weight(1f))
        IconButton(onClick = onDismiss, modifier = Modifier.size(20.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.muted, modifier = Modifier.size(13.dp))
        }
    }
}

@Composable
private fun DiscardWorktreeConfirmDialog(
    worktree: WorktreeSummaryDto,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val isZh = LocalAppStrings.current.isZh
    val colors = LocalBothyColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isZh) "丢弃工作树？" else "Discard worktree?") },
        text = {
            Column {
                Text(
                    text = if (isZh) {
                        "将永久删除工作树 ${worktree.memberId} 中的未合并改动，此操作无法恢复。"
                    } else {
                        "This will permanently remove uncommitted and unmerged changes in ${worktree.memberId}."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = worktree.checkoutPath,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = colors.muted,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(if (isZh) "确认丢弃" else "Discard", color = colors.danger)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(LocalAppStrings.current.cancel)
            }
        },
    )
}

@Composable
private fun IntegrateWorktreeConfirmDialog(
    pending: PendingWorktreeIntegration,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val isZh = LocalAppStrings.current.isZh
    val colors = LocalBothyColors.current
    val wt = pending.worktree
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isZh) "确认合并工作树？" else "Confirm worktree integration?") },
        text = { IntegrateWorktreeDialogBody(pending = pending, isZh = isZh) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(if (isZh) "确认合并" else "Integrate", color = colors.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(LocalAppStrings.current.cancel)
            }
        },
    )
}

@Composable
private fun IntegrateWorktreeDialogBody(
    pending: PendingWorktreeIntegration,
    isZh: Boolean,
) {
    val colors = LocalBothyColors.current
    val wt = pending.worktree
    val detail = pending.message.ifBlank {
        if (isZh) "即将把工作树 ${wt.memberId} 的更改合并到当前工作区。" else "Integrate changes from ${wt.memberId} into the primary workspace."
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text = detail, style = MaterialTheme.typography.bodySmall, color = colors.text)
        Text(
            text = wt.branch ?: wt.workspaceId,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = colors.muted,
        )
        if (pending.changedFiles.isNotEmpty()) {
            val previewFiles = pending.changedFiles.take(8)
            val remaining = pending.changedFiles.size - previewFiles.size
            val fileList = buildString {
                previewFiles.forEach { append("• ").append(it).append('\n') }
                if (remaining > 0) append(if (isZh) "… 另有 $remaining 个文件" else "… and $remaining more")
            }.trimEnd()
            Text(text = fileList, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.inkSoft)
        }
        if (pending.conflicts.isNotEmpty()) {
            Text(
                text = (if (isZh) "潜在冲突: " else "Conflicts: ") + pending.conflicts.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.danger,
            )
        }
    }
}

private fun formatIntegrateMessage(
    memberId: String,
    ok: Boolean,
    mergedSha: String?,
    message: String?,
    conflicts: List<String>,
    isZh: Boolean,
): String = when {
    ok && !mergedSha.isNullOrBlank() ->
        if (isZh) "已合并 $memberId (${mergedSha.take(8)})" else "Integrated $memberId (${mergedSha.take(8)})"
    ok -> if (isZh) "已合并 $memberId" else "Integrated $memberId"
    conflicts.isNotEmpty() -> {
        val base = message?.takeIf { it.isNotBlank() } ?: if (isZh) "合并 $memberId 存在冲突" else "Merge conflicts in $memberId"
        "$base (${conflicts.joinToString(", ")})"
    }
    !message.isNullOrBlank() -> message
    else -> if (isZh) "合并 $memberId 失败" else "Failed to integrate $memberId"
}
