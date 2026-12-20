package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import java.nio.file.Path

/** Git Changes tab showing branch summary, changed-file list with status badges, and inline diff viewer. */
@Composable
fun InspectorChangesTab(
    workspaceRoot: Path,
    gitSummary: GitWorkspaceSummary,
    selectedFilePath: String?,
    onSelectFile: (String?) -> Unit,
    onInsertFileMention: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    if (!gitSummary.isGitRepo) {
        InspectorEmptyState(
            title = if (isZh) "当前目录不是 Git 仓库" else "Not a Git repository",
            subtitle = workspaceRoot.toAbsolutePath().normalize().toString(),
            modifier = modifier,
        )
        return
    }
    val activePath = remember(gitSummary.changes, selectedFilePath) {
        selectedFilePath?.takeIf { sel -> gitSummary.changes.any { it.path == sel } }
            ?: gitSummary.changes.firstOrNull()?.path
    }
    Column(modifier = modifier.fillMaxSize()) {
        ChangesBranchHeader(gitSummary = gitSummary)
        BothyDivider()
        if (gitSummary.changes.isEmpty()) {
            InspectorEmptyState(
                title = if (isZh) "工作区很干净" else "Working tree clean",
                subtitle = if (isZh) "暂无未提交的更改" else "No uncommitted changes detected",
                modifier = Modifier.weight(1f),
            )
            return
        }
        ChangesSplitContent(
            workspaceRoot = workspaceRoot,
            changes = gitSummary.changes,
            activePath = activePath,
            onSelectFile = onSelectFile,
            onInsertFileMention = onInsertFileMention,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ChangesBranchHeader(gitSummary: GitWorkspaceSummary) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Rounded.AccountTree, contentDescription = null, tint = colors.accent, modifier = Modifier.size(14.dp))
        Text(
            text = gitSummary.branch.ifBlank { "HEAD" },
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (gitSummary.ahead > 0) {
            TrackingBadge(text = "↑${gitSummary.ahead}", color = colors.success)
        }
        if (gitSummary.behind > 0) {
            TrackingBadge(text = "↓${gitSummary.behind}", color = colors.warning)
        }
        val countLabel = if (isZh) "${gitSummary.changes.size} 项变更" else "${gitSummary.changes.size} changed"
        Text(text = countLabel, style = MaterialTheme.typography.labelSmall, color = colors.muted)
    }
}

@Composable
private fun TrackingBadge(text: String, color: Color) {
    Surface(shape = RoundedCornerShape(6.dp), color = color.copy(alpha = 0.14f)) {
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            color = color,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

@Composable
private fun ChangesSplitContent(
    workspaceRoot: Path,
    changes: List<GitFileChange>,
    activePath: String?,
    onSelectFile: (String?) -> Unit,
    onInsertFileMention: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    var diffLines by remember(workspaceRoot, activePath) { mutableStateOf<List<DiffLine>>(emptyList()) }
    var loadingDiff by remember(workspaceRoot, activePath) { mutableStateOf(false) }

    LaunchedEffect(workspaceRoot, activePath, changes) {
        if (activePath == null) {
            diffLines = emptyList()
            return@LaunchedEffect
        }
        loadingDiff = true
        diffLines = runCatching { readFileDiff(workspaceRoot, activePath) }.getOrDefault(emptyList())
        loadingDiff = false
    }

    Column(modifier = modifier.fillMaxSize()) {
        InspectorScrollableList(
            contentPadding = PaddingValues(vertical = 4.dp),
            modifier = Modifier.fillMaxWidth().weight(0.34f),
        ) {
            items(changes, key = { it.path }) { change ->
                GitChangeRow(change = change, selected = change.path == activePath, onClick = { onSelectFile(change.path) })
            }
        }
        BothyDivider()
        if (activePath != null) {
            PathActionHeader(relativePath = activePath, onInsertFileMention = onInsertFileMention)
            BothyDivider()
        }
        val emptyMsg = when {
            loadingDiff -> if (isZh) "正在读取差异…" else "Loading diff…"
            else -> if (isZh) "无可显示的文本差异" else "No textual diff to display"
        }
        UnifiedDiffViewer(lines = diffLines, emptyMessage = emptyMsg, modifier = Modifier.fillMaxWidth().weight(0.66f))
    }
}

@Composable
private fun GitChangeRow(
    change: GitFileChange,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val rowBg = if (selected) colors.accentSoft.copy(alpha = 0.6f) else Color.Transparent
    val fileName = change.path.substringAfterLast('/')
    val parentDir = change.path.substringBeforeLast('/', missingDelimiterValue = "")
    Row(
        modifier = Modifier.fillMaxWidth().background(rowBg).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GitChangeBadge(badgeChar = gitChangeBadgeChar(change))
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = fileName,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (parentDir.isNotEmpty()) {
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = parentDir,
                style = MaterialTheme.typography.labelSmall,
                color = colors.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(modifier = Modifier.weight(1f))
        }
        if (change.staged) {
            Text(
                text = "S",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.accent,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

@Composable
private fun GitChangeBadge(badgeChar: Char) {
    val (badgeBg, badgeFg) = gitChangeBadgePalette(badgeChar, LocalBothyColors.current)
    Box(
        modifier = Modifier.size(18.dp).clip(RoundedCornerShape(4.dp)).background(badgeBg),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = badgeChar.toString(),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            color = badgeFg,
        )
    }
}

internal fun gitChangeBadgeChar(change: GitFileChange): Char = when {
    change.untracked -> '?'
    change.indexStatus == 'A' || change.workTreeStatus == 'A' -> 'A'
    change.indexStatus == 'D' || change.workTreeStatus == 'D' -> 'D'
    change.indexStatus == 'R' || change.workTreeStatus == 'R' -> 'R'
    change.indexStatus == 'M' || change.workTreeStatus == 'M' -> 'M'
    change.workTreeStatus != ' ' -> change.workTreeStatus
    else -> change.indexStatus
}

private fun gitChangeBadgePalette(badge: Char, colors: BothyColors): Pair<Color, Color> = when (badge) {
    '?', 'A' -> colors.accentSoft to colors.success
    'D' -> colors.danger.copy(alpha = 0.16f) to colors.danger
    else -> colors.activitySoft to colors.warning
}
