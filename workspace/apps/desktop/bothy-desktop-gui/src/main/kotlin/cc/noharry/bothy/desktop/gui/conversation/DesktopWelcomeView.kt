package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.VerticalScrollbar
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ManageSearch
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

private data class StarterPromptCardSpec(
    val icon: ImageVector,
    val titleEn: String,
    val titleZh: String,
    val descEn: String,
    val descZh: String,
    val promptEn: String,
    val promptZh: String,
)

private val DESKTOP_STARTER_PROMPTS: List<StarterPromptCardSpec> = listOf(
    StarterPromptCardSpec(
        icon = Icons.Outlined.Code,
        titleEn = "Architecture overview",
        titleZh = "梳理项目架构",
        descEn = "Summarize repository architecture & key modules",
        descZh = "总结仓库整体架构、核心模块与主要入口",
        promptEn = "Summarize the repository architecture, key modules, and main entry points.",
        promptZh = "请总结当前仓库的整体架构、核心模块以及主要入口。",
    ),
    StarterPromptCardSpec(
        icon = Icons.Outlined.Difference,
        titleEn = "Review git changes",
        titleZh = "审查 Git 变更",
        descEn = "Review uncommitted git changes & spot risks",
        descZh = "检查未提交改动、边界问题与潜在风险",
        promptEn = "Review uncommitted git changes, spot potential bugs or risks, and suggest fixes.",
        promptZh = "请审查当前未提交的 Git 变更，指出潜在风险与改进建议。",
    ),
    StarterPromptCardSpec(
        icon = Icons.Outlined.BugReport,
        titleEn = "Run & diagnose tests",
        titleZh = "运行并排查测试",
        descEn = "Run test suite and diagnose any failures",
        descZh = "执行测试套件并定位失败用例根因",
        promptEn = "Run the relevant test suite and diagnose any failures with root causes.",
        promptZh = "请运行相关测试套件，如果有失败请定位根因并提出修复方案。",
    ),
    StarterPromptCardSpec(
        icon = Icons.AutoMirrored.Outlined.ManageSearch,
        titleEn = "Explain a module",
        titleZh = "搜索并讲解模块",
        descEn = "Search codebase and explain a module",
        descZh = "搜索代码库并端到端梳理核心调用链路",
        promptEn = "Search the codebase and explain how the core module works end-to-end.",
        promptZh = "请搜索代码库并端到端讲解核心模块的实现与调用链路。",
    ),
)

/**
 * Centered desktop-native engineering welcome view (max 760dp) displaying active workspace,
 * clickable git branch/changes status pill, unconfigured-model callout, and 2x2 starter cards.
 */
@Composable
fun DesktopWelcomeView(
    state: BothyState,
    workspaceName: String,
    gitBranch: String,
    changedFilesCount: Int,
    onOpenChangesTab: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onSelectStarterPrompt: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    val colors = LocalBothyColors.current

    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 28.dp, vertical = 32.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                WelcomeWorkspaceHero(
                    workspaceName = workspaceName,
                    gitBranch = gitBranch,
                    changedFilesCount = changedFilesCount,
                    onOpenChangesTab = onOpenChangesTab,
                )
                if (!state.hasModelReady && state.connectionPhase != ConnectionPhase.CONNECTING) {
                    WelcomeModelSetupCallout(onOpenModelSettings = onOpenModelSettings)
                }
                WelcomeStarterPromptGrid(onSelectPrompt = onSelectStarterPrompt)
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scrollState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 3.dp, top = 8.dp, bottom = 8.dp),
            style = desktopScrollbarStyle(colors),
        )
    }
}

@Composable
private fun WelcomeWorkspaceHero(
    workspaceName: String,
    gitBranch: String,
    changedFilesCount: Int,
    onOpenChangesTab: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val displayWorkspace = workspaceName.trim().ifEmpty { if (isZh) "当前工作区" else "Workspace" }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(colors.accentSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = colors.accent, modifier = Modifier.size(17.dp))
            }
            Text(
                text = displayWorkspace,
                style = MaterialTheme.typography.headlineMedium,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            WelcomeGitStatusPill(gitBranch = gitBranch, changedFilesCount = changedFilesCount, onClick = onOpenChangesTab)
        }
        Text(
            text = if (isZh) {
                "使用 / 快捷命令、@ 引用工作区文件，或 ⌘+/⌘- 随时调整字号。"
            } else {
                "Use / commands, @ to reference files, or ⌘+/⌘- to scale typography."
            },
            style = MaterialTheme.typography.bodySmall,
            color = colors.muted,
        )
    }
}

@Composable
private fun WelcomeGitStatusPill(
    gitBranch: String,
    changedFilesCount: Int,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val branchLabel = gitBranch.trim()
    if (branchLabel.isEmpty() && changedFilesCount <= 0) return

    val changesText = if (isZh) "$changedFilesCount 处变更" else "$changedFilesCount changed"
    val shape = RoundedCornerShape(999.dp)
    Surface(
        modifier = Modifier.clip(shape).clickable(onClick = onClick),
        shape = shape,
        color = colors.panel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Rounded.AccountTree, contentDescription = null, tint = colors.accent, modifier = Modifier.size(13.dp))
            if (branchLabel.isNotEmpty()) {
                Text(
                    text = branchLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(text = "·", style = MaterialTheme.typography.labelSmall, color = colors.tertiary)
            }
            Text(
                text = changesText,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (changedFilesCount > 0) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (changedFilesCount > 0) colors.activity else colors.muted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun WelcomeModelSetupCallout(onOpenModelSettings: () -> Unit) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.activitySoft.copy(alpha = if (colors.isDark) 0.55f else 0.70f),
        border = BorderStroke(1.dp, colors.activity.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = colors.activity,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isZh) "尚未配置可用模型" else "Model provider not configured yet",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.text,
                )
                Text(
                    text = if (isZh) {
                        "配置 API Key 或选择服务商预设后，即可在当前工作区发起对话与代码任务。"
                    } else {
                        "Add an API key or pick a provider preset to start running coding tasks in this workspace."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.inkSoft,
                )
            }
            Button(
                onClick = onOpenModelSettings,
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = if (isZh) "配置模型" else "Configure Model")
            }
        }
    }
}

@Composable
private fun WelcomeStarterPromptGrid(onSelectPrompt: (String) -> Unit) {
    val isZh = LocalAppStrings.current.isZh
    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        DESKTOP_STARTER_PROMPTS.chunked(2).forEach { rowSpecs ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rowSpecs.forEach { spec ->
                    WelcomeStarterCard(
                        spec = spec,
                        isZh = isZh,
                        onClick = { onSelectPrompt(if (isZh) spec.promptZh else spec.promptEn) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeStarterCard(
    spec: StarterPromptCardSpec,
    isZh: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(10.dp)
    Surface(
        modifier = modifier.clip(shape).hoverable(interaction).clickable(onClick = onClick),
        shape = shape,
        color = if (hovered) colors.panel else colors.elevated,
        border = BorderStroke(1.dp, if (hovered) colors.border else colors.borderSubtle),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(
                    imageVector = spec.icon,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = if (isZh) spec.titleZh else spec.titleEn,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                    color = colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = if (isZh) spec.descZh else spec.descEn,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
