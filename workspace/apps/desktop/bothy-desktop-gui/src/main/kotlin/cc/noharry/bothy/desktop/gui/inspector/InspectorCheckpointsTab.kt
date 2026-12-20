package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Close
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
import cc.noharry.bothy.client.protocol.CheckpointSummaryDto
import cc.noharry.bothy.client.protocol.TurnUndoParams
import cc.noharry.bothy.client.protocol.TurnUndoResult
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.refreshCheckpoints
import cc.noharry.bothy.client.state.undoTurn
import cc.noharry.bothy.ui.design.BothyBadge
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.launch

private val CHECKPOINT_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

private data class PendingUndoConfirm(
    val checkpoint: CheckpointSummaryDto,
    val confirmationToken: String? = null,
    val unattributedPaths: List<String> = emptyList(),
)

/** Checkpoints tab displaying per-turn file snapshots and 1-click Undo with confirmation. */
@Composable
fun InspectorCheckpointsTab(
    store: BothyStore,
    state: BothyState,
    onOpenFile: (String) -> Unit,
    onRefreshGit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val isZh = LocalAppStrings.current.isZh
    var busyTurnId by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var pendingUndo by remember { mutableStateOf<PendingUndoConfirm?>(null) }

    LaunchedEffect(state.connected, state.focusedSessionId) {
        if (state.connected) store.refreshCheckpoints()
    }

    pendingUndo?.let { request ->
        UndoCheckpointDialog(request = request, onDismiss = { pendingUndo = null }) {
            pendingUndo = null
            scope.launch {
                busyTurnId = request.checkpoint.turnId
                executeCheckpointUndo(store, request, isZh, onRefreshGit, { pendingUndo = it }, { feedback = it })
                busyTurnId = null
            }
        }
    }

    CheckpointsTabBody(
        checkpoints = state.checkpoints,
        isRunning = state.isRunning,
        busyTurnId = busyTurnId,
        feedback = feedback,
        onClearFeedback = { feedback = null },
        onOpenFile = onOpenFile,
        onRequestUndo = { pendingUndo = PendingUndoConfirm(checkpoint = it) },
        modifier = modifier,
    )
}

private suspend fun executeCheckpointUndo(
    store: BothyStore,
    request: PendingUndoConfirm,
    isZh: Boolean,
    onRefreshGit: () -> Unit,
    onRequireExtraConfirm: (PendingUndoConfirm) -> Unit,
    onFeedback: (String) -> Unit,
) {
    val result = store.undoTurn(
        TurnUndoParams(
            sessionId = request.checkpoint.sessionId,
            turnId = request.checkpoint.turnId,
            confirmationToken = request.confirmationToken,
            confirmedPaths = request.unattributedPaths,
        ),
    )
    var succeeded = false
    handleUndoOutcome(request.checkpoint, result, isZh, onRequireExtraConfirm, onFeedback) { succeeded = true }
    if (succeeded) {
        store.refreshCheckpoints()
        store.refreshActiveThread()
        onRefreshGit()
    }
}

private fun handleUndoOutcome(
    checkpoint: CheckpointSummaryDto,
    result: TurnUndoResult?,
    isZh: Boolean,
    onRequireExtraConfirm: (PendingUndoConfirm) -> Unit,
    onFeedback: (String) -> Unit,
    onSucceeded: () -> Unit,
) {
    if (result == null) {
        onFeedback(if (isZh) "撤销操作失败" else "Undo failed")
        return
    }
    if (!result.ok && !result.confirmationToken.isNullOrBlank() && result.unattributedPaths.isNotEmpty()) {
        onRequireExtraConfirm(
            PendingUndoConfirm(
                checkpoint = checkpoint,
                confirmationToken = result.confirmationToken,
                unattributedPaths = result.unattributedPaths,
            ),
        )
        return
    }
    if (result.ok) {
        val count = result.restoredFiles.size + result.deletedFiles.size
        onFeedback(if (isZh) "已撤销 $count 项文件改动" else "Reverted $count file change(s)")
        onSucceeded()
    } else {
        onFeedback(result.message.ifBlank { if (isZh) "撤销未能完成" else "Undo did not complete" })
    }
}

@Composable
private fun CheckpointsTabBody(
    checkpoints: List<CheckpointSummaryDto>,
    isRunning: Boolean,
    busyTurnId: String?,
    feedback: String?,
    onClearFeedback: () -> Unit,
    onOpenFile: (String) -> Unit,
    onRequestUndo: (CheckpointSummaryDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    Column(modifier = modifier.fillMaxSize()) {
        if (!feedback.isNullOrBlank()) {
            CheckpointFeedbackBanner(message = feedback, onDismiss = onClearFeedback)
            BothyDivider()
        }
        if (checkpoints.isEmpty()) {
            InspectorEmptyState(
                title = if (isZh) "暂无回滚检查点" else "No checkpoints yet",
                subtitle = if (isZh) "助手修改文件后将自动记录可回滚快照" else "Turn snapshots appear here after file edits",
                modifier = Modifier.weight(1f),
            )
            return
        }
        InspectorScrollableList(
            contentPadding = PaddingValues(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            items(checkpoints, key = { "${it.sessionId}:${it.turnId}" }) { cp ->
                CheckpointCard(
                    checkpoint = cp,
                    canUndo = !cp.undone && !isRunning && busyTurnId == null,
                    onOpenFile = onOpenFile,
                    onRequestUndo = { onRequestUndo(cp) },
                )
            }
        }
    }
}

@Composable
private fun CheckpointCard(
    checkpoint: CheckpointSummaryDto,
    canUndo: Boolean,
    onOpenFile: (String) -> Unit,
    onRequestUndo: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.elevated,
        border = BorderStroke(1.dp, colors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = checkpoint.turnId.take(12),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.text,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = formatCheckpointTimestamp(checkpoint.createdAtEpochMillis),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.tertiary,
                )
                if (checkpoint.undone) {
                    BothyBadge(
                        text = if (isZh) "已撤销" else "Undone",
                        containerColor = colors.codeBg,
                        contentColor = colors.muted,
                    )
                } else {
                    InspectorChipButton(
                        icon = Icons.AutoMirrored.Rounded.Undo,
                        label = if (isZh) "撤销" else "Undo",
                        enabled = canUndo,
                        accent = true,
                        onClick = onRequestUndo,
                    )
                }
            }
            CheckpointFileList(files = checkpoint.files, onOpenFile = onOpenFile)
        }
    }
}

@Composable
private fun CheckpointFileList(files: List<String>, onOpenFile: (String) -> Unit) {
    val colors = LocalBothyColors.current
    if (files.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        files.take(6).forEach { filePath ->
            Text(
                text = filePath,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = colors.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable { onOpenFile(filePath) }.padding(vertical = 1.dp),
            )
        }
        if (files.size > 6) {
            Text(
                text = "+${files.size - 6} more",
                style = MaterialTheme.typography.labelSmall,
                color = colors.tertiary,
            )
        }
    }
}

@Composable
private fun CheckpointFeedbackBanner(message: String, onDismiss: () -> Unit) {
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
private fun UndoCheckpointDialog(
    request: PendingUndoConfirm,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val isZh = LocalAppStrings.current.isZh
    val colors = LocalBothyColors.current
    val paths = request.unattributedPaths.ifEmpty { request.checkpoint.files }
    val body = if (request.unattributedPaths.isNotEmpty()) {
        if (isZh) "检测到以下未归属改动，确认一并回滚？" else "Unattributed edits detected. Revert these files as well?"
    } else {
        if (isZh) "确认将本轮修改的文件恢复到检查点状态？" else "Restore files touched in this turn back to the checkpoint?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isZh) "撤销检查点" else "Undo checkpoint") },
        text = {
            Column {
                Text(text = body, style = MaterialTheme.typography.bodySmall)
                if (paths.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    paths.take(8).forEach { path ->
                        Text(text = "• $path", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.muted)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(if (isZh) "确认撤销" else "Undo", color = colors.accent)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(LocalAppStrings.current.cancel)
            }
        },
    )
}

private fun formatCheckpointTimestamp(epochMillis: Long): String {
    if (epochMillis <= 0L) return ""
    return runCatching {
        Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).format(CHECKPOINT_TIME_FORMATTER)
    }.getOrDefault("")
}
