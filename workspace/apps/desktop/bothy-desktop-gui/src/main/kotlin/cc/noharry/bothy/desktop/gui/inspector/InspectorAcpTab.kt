@file:OptIn(ExperimentalLayoutApi::class)

package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.DesktopAcpAgentDto
import cc.noharry.bothy.client.protocol.DesktopAcpPendingPermissionDto
import cc.noharry.bothy.client.protocol.DesktopAcpRunDto
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.cancelAcpRun
import cc.noharry.bothy.client.state.refreshAcpAgents
import cc.noharry.bothy.ui.design.BreathingStatusDot
import cc.noharry.bothy.client.state.refreshAcpRuns
import cc.noharry.bothy.client.state.respondAcpPermission
import cc.noharry.bothy.client.state.startAcpRun
import cc.noharry.bothy.ui.chat.MarkdownMessage
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Right Inspector tab for live standard ACP v1 runs, multi-turn resume, and interactive approvals. */
@Composable
internal fun InspectorAcpTab(
    store: BothyStore,
    state: BothyState,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    val scope = rememberCoroutineScope()
    val enabledAgents = remember(state.acpAgents) { state.acpAgents.filter { it.enabled } }
    var selectedAgentId by remember(enabledAgents) { mutableStateOf(enabledAgents.firstOrNull()?.id.orEmpty()) }
    var promptText by remember { mutableStateOf("") }
    var resumePrevious by remember { mutableStateOf(true) }
    val hasRunning = remember(state.acpRuns) { state.acpRuns.any { it.status == "RUNNING" } }

    LaunchedEffect(state.connected) { if (state.connected) { store.refreshAcpAgents(); store.refreshAcpRuns() } }
    LaunchedEffect(hasRunning, state.connected) { while (state.connected && hasRunning) { delay(350L); store.refreshAcpRuns() } }
    val submitPrompt: () -> Unit = {
        val sid = if (resumePrevious) state.acpRuns.firstOrNull { it.agentId == selectedAgentId && !it.acpSessionId.isNullOrBlank() }?.acpSessionId else null
        val prompt = promptText.trim()
        if (selectedAgentId.isNotEmpty() && prompt.isNotEmpty()) {
            promptText = ""
            scope.launch { store.startAcpRun(agentId = selectedAgentId, prompt = prompt, sessionId = sid) }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AcpComposerCard(
            enabledAgents, selectedAgentId, promptText, resumePrevious, state.connected, isZh,
            { selectedAgentId = it }, { promptText = it }, { resumePrevious = !resumePrevious }, submitPrompt,
        )
        AcpRunsFeed(store = store, runs = state.acpRuns, isZh = isZh)
    }
}

@Composable
private fun AcpComposerCard(
    agents: List<DesktopAcpAgentDto>,
    selectedAgentId: String,
    promptText: String,
    resumePrevious: Boolean,
    connected: Boolean,
    isZh: Boolean,
    onSelectAgent: (String) -> Unit,
    onPromptChange: (String) -> Unit,
    onToggleResume: () -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (agents.isEmpty()) {
                Text(
                    text = if (isZh) "暂无外部 ACP 代理。请前往「工具与插件」添加 agy acp、codex-acp 或自定义 ACP 命令。" else "No ACP agents configured. Add one under Tools & Plugins settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.muted,
                )
                return@Column
            }
            AcpAgentSelectorChips(agents, selectedAgentId, onSelectAgent)
            AcpPromptBox(promptText, onPromptChange, isZh)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = if (resumePrevious) (if (isZh) "✓ 续接同代理上次会话" else "✓ Resume last session") else (if (isZh) "新开 ACP 会话" else "New ACP session"),
                    fontSize = 11.5.sp,
                    color = if (resumePrevious) colors.accent else colors.muted,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onToggleResume).padding(horizontal = 4.dp, vertical = 2.dp),
                )
                AcpRunButton(enabled = connected && selectedAgentId.isNotEmpty() && promptText.isNotBlank(), isZh = isZh, onClick = onSubmit)
            }
        }
    }
}

@Composable
private fun AcpAgentSelectorChips(
    agents: List<DesktopAcpAgentDto>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        agents.forEach { agent ->
            val selected = agent.id == selectedId
            val shape = RoundedCornerShape(6.dp)
            Surface(
                modifier = Modifier.clip(shape).clickable { onSelect(agent.id) },
                shape = shape,
                color = if (selected) colors.accentSoft else colors.bg,
                border = BorderStroke(1.dp, if (selected) colors.accent.copy(alpha = 0.45f) else colors.borderSubtle),
            ) {
                Text(
                    text = agent.label.ifBlank { agent.id },
                    fontSize = 11.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) colors.accent else colors.text,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun AcpPromptBox(text: String, onTextChange: (String) -> Unit, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp, max = 120.dp),
        shape = RoundedCornerShape(8.dp),
        color = colors.bg,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Box(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
            if (text.isEmpty()) {
                Text(
                    text = if (isZh) "向所选外部 ACP 代理发送独立指令…" else "Send a direct prompt to the selected ACP agent…",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.tertiary,
                )
            }
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                textStyle = MaterialTheme.typography.bodySmall.copy(color = colors.text),
                cursorBrush = SolidColor(colors.accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AcpRunButton(enabled: Boolean, isZh: Boolean, onClick: () -> Unit) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(7.dp)
    Surface(
        modifier = Modifier.clip(shape).clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = if (enabled) colors.accent else colors.borderSubtle,
    ) {
        Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = if (enabled) colors.bg else colors.muted, modifier = Modifier.size(14.dp))
            Text(text = if (isZh) "运行" else "Run", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = if (enabled) colors.bg else colors.muted)
        }
    }
}

@Composable
private fun AcpRunsFeed(store: BothyStore, runs: List<DesktopAcpRunDto>, isZh: Boolean) {
    if (runs.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        runs.forEach { run -> AcpRunCard(store = store, run = run, isZh = isZh) }
    }
}

@Composable
private fun AcpRunCard(store: BothyStore, run: DesktopAcpRunDto, isZh: Boolean) {
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = colors.panel.copy(alpha = 0.7f),
        border = BorderStroke(1.dp, if (run.pendingPermission != null) colors.warning else colors.borderSubtle),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AcpRunCardHeader(run, isZh) { scope.launch { store.cancelAcpRun(run.runId) } }
            Text(text = run.prompt, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium), color = colors.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
            run.pendingPermission?.let { perm ->
                AcpPermissionDock(perm, isZh) { optionId, cancelled ->
                    scope.launch { store.respondAcpPermission(run.runId, perm.requestId, optionId, cancelled) }
                }
            }
            if (run.toolCalls.isNotEmpty()) {
                Text(
                    text = run.toolCalls.joinToString(" · ") { "${it.title.ifBlank { it.callId }} (${it.status.ifBlank { "…" }})" },
                    fontSize = 11.sp,
                    color = colors.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (run.outputText.isNotBlank()) {
                HorizontalDivider(color = colors.borderSubtle)
                SelectionContainer { MarkdownMessage(data = run.outputText, textStyle = MaterialTheme.typography.bodySmall) }
            }
            run.error?.takeIf { it.isNotBlank() }?.let { err ->
                Text(text = err, style = MaterialTheme.typography.bodySmall, color = colors.danger)
            }
        }
    }
}

@Composable
private fun AcpRunCardHeader(run: DesktopAcpRunDto, isZh: Boolean, onCancel: () -> Unit) {
    val colors = LocalBothyColors.current
    val running = run.status == "RUNNING"
    val statusText = when (run.status) {
        "RUNNING" -> if (isZh) "运行中" else "Running"
        "COMPLETED" -> if (isZh) "已完成" else "Done"
        "CANCELLED" -> if (isZh) "已取消" else "Cancelled"
        else -> if (isZh) "失败" else "Failed"
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (running) BreathingStatusDot(color = colors.accent, size = 7.dp)
        Text(text = run.agentLabel.ifBlank { run.agentId }, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        run.acpSessionId?.takeIf { it.isNotBlank() }?.let { sid ->
            Text(text = sid.take(10), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = colors.tertiary)
        }
        Text(text = statusText, fontSize = 11.sp, color = if (run.status == "FAILED") colors.danger else colors.muted)
        if (running) {
            Box(
                modifier = Modifier.size(22.dp).clip(RoundedCornerShape(6.dp)).background(colors.danger.copy(alpha = 0.14f)).clickable(onClick = onCancel),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.Stop, contentDescription = null, tint = colors.danger, modifier = Modifier.size(13.dp)) }
        }
    }
}

@Composable
private fun AcpPermissionDock(
    perm: DesktopAcpPendingPermissionDto,
    isZh: Boolean,
    onRespond: (optionId: String?, cancelled: Boolean) -> Unit,
) {
    val colors = LocalBothyColors.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        color = colors.bg,
        border = BorderStroke(1.dp, colors.warning.copy(alpha = 0.55f)),
    ) {
        Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = (if (isZh) "权限请求：" else "Permission: ") + perm.title.ifBlank { perm.toolName.ifBlank { perm.kind } },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = colors.text,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                perm.options.forEach { opt ->
                    val isReject = "reject" in opt.kind.lowercase() || "deny" in opt.optionId.lowercase()
                    val shape = RoundedCornerShape(6.dp)
                    Surface(
                        modifier = Modifier.clip(shape).clickable { onRespond(opt.optionId, false) },
                        shape = shape,
                        color = if (isReject) colors.panel else colors.accentSoft,
                        border = BorderStroke(1.dp, if (isReject) colors.border else colors.accent.copy(alpha = 0.45f)),
                    ) {
                        Text(text = opt.name, fontSize = 11.5.sp, color = if (isReject) colors.text else colors.accent, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
            }
        }
    }
}
