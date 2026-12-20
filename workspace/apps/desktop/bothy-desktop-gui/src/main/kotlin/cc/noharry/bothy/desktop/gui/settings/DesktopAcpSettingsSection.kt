@file:OptIn(ExperimentalLayoutApi::class)

package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.DesktopAcpAgentDto
import cc.noharry.bothy.client.protocol.DesktopAcpAgentSaveParams
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.deleteAcpAgent
import cc.noharry.bothy.client.state.refreshAcpAgents
import cc.noharry.bothy.client.state.saveAcpAgent
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class AcpPresetSpec(
    val id: String,
    val label: String,
    val commandText: String,
    val mode: String = "",
)

private val BUILTIN_ACP_PRESETS = listOf(
    AcpPresetSpec("antigravity", "Antigravity (agy acp)", "agy acp", ""),
    AcpPresetSpec("codex", "Codex ACP", "npx -y @zed-industries/codex-acp", ""),
    AcpPresetSpec("bothy-self", "Bothy ACP", "bothy-desktop-server --acp", "ask"),
)

/** Settings section for Bothy's ACP v1 Server command and external ACP v1 Client agents. */
@Composable
internal fun DesktopAcpSettingsSection(
    store: BothyStore,
    state: BothyState,
    isZh: Boolean,
    onFeedback: (String, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var addOpen by remember { mutableStateOf(false) }

    LaunchedEffect(state.connected) {
        if (state.connected) store.refreshAcpAgents()
    }

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AcpSectionHeaderRow(isZh, state.connected, addOpen) { addOpen = !addOpen }
        if (state.acpServerCommandHint.isNotBlank()) {
            AcpServerCommandCard(commandHint = state.acpServerCommandHint, isZh = isZh)
        }
        if (addOpen) {
            AcpAddAgentCard(
                store = store,
                connected = state.connected,
                isZh = isZh,
                onSaved = { id -> addOpen = false; onFeedback(if (isZh) "已保存 ACP 代理 $id" else "Saved ACP agent $id", false) },
                onCancel = { addOpen = false },
            )
        }
        AcpConfiguredAgentsList(
            agents = state.acpAgents,
            connected = state.connected,
            isZh = isZh,
            onDelete = { id ->
                scope.launch {
                    val res = store.runScopedAction { store.deleteAcpAgent(id) }
                    if (res.value) onFeedback(if (isZh) "已删除 ACP 代理 $id" else "Removed ACP agent $id", false)
                    else onFeedback(res.error ?: (if (isZh) "删除失败" else "Delete failed"), true)
                }
            },
        )
    }
}

@Composable
private fun AcpSectionHeaderRow(isZh: Boolean, connected: Boolean, addOpen: Boolean, onToggleAdd: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DesktopSettingsSectionLabel(
            text = if (isZh) "ACP 协议（Agent Client Protocol v1）" else "ACP (Agent Client Protocol v1)",
            subtitle = if (isZh) "对外作为标准 ACP 服务端被编辑器调用，或作为客户端直连外部 ACP 代理" else "Expose Bothy as a standard ACP v1 server or connect to external ACP agents",
            modifier = Modifier.weight(1f),
        )
        DesktopActionButton(
            label = if (isZh) "添加 ACP 代理" else "Add ACP Agent",
            icon = Icons.Rounded.Add,
            enabled = connected,
            primary = !addOpen,
            onClick = onToggleAdd,
        )
    }
}

@Composable
private fun AcpServerCommandCard(commandHint: String, isZh: Boolean) {
    val colors = LocalBothyColors.current
    val copy = rememberCopyToClipboard()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_200L); copied = false } }

    DesktopSettingsCard(contentPadding = PaddingValues(14.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = if (isZh) "Bothy ACP 服务端启动命令（供 Zed / JetBrains / 外部客户端接入）" else "Bothy ACP Server Command (for Zed / JetBrains / ACP clients)",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.muted,
                )
                Text(
                    text = commandHint,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    color = colors.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DesktopActionButton(
                label = if (copied) (if (isZh) "已复制" else "Copied") else (if (isZh) "复制" else "Copy"),
                icon = if (copied) Icons.Rounded.Check else Icons.Outlined.ContentCopy,
                subtle = true,
                onClick = { copy(commandHint); copied = true },
            )
        }
    }
}

@Composable
private fun AcpAddAgentCard(
    store: BothyStore,
    connected: Boolean,
    isZh: Boolean,
    onSaved: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val scope = rememberCoroutineScope()
    var id by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var commandText by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    DesktopSettingsCard(borderColor = colors.accent.copy(alpha = 0.35f), contentPadding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AcpPresetChipsRow(isZh, connected && !saving) { preset ->
                id = preset.id; label = preset.label; commandText = preset.commandText; mode = preset.mode; error = null
            }
            AcpAddFields(id, { id = it; error = null }, label, { label = it }, commandText, { commandText = it; error = null }, mode, { mode = it }, connected && !saving, isZh)
            if (commandText.trim().startsWith("agy ")) {
                Text(
                    text = if (isZh) "合规提示：直连 agy acp 仅发送你的原始指令，不注入外层系统提示词；个人 OAuth 请仅用于人工交互，深度自动化请配 GEMINI_API_KEY。" else "Compliance note: agy acp runs standalone without system-prompt wrapping; use GEMINI_API_KEY for automated loops.",
                    fontSize = 11.5.sp,
                    color = colors.muted,
                )
            }
            error?.let { DesktopFeedbackStrip(message = it, isError = true) }
            AcpAddFooter(saving, connected && !saving, isZh, onCancel) {
                val tokens = splitShellCommandTokens(commandText)
                if (id.trim().isEmpty() || tokens.isEmpty()) {
                    error = if (isZh) "请填写代理 ID 与启动命令。" else "Enter agent ID and command."
                } else {
                    saving = true
                    scope.launch {
                        val res = store.runScopedAction {
                            store.saveAcpAgent(DesktopAcpAgentSaveParams(id.trim(), label.trim(), tokens, mode = mode.trim().ifEmpty { null }))
                        }
                        saving = false
                        if (res.value) onSaved(id.trim()) else error = res.error ?: (if (isZh) "保存失败" else "Save failed")
                    }
                }
            }
        }
    }
}

@Composable
private fun AcpPresetChipsRow(isZh: Boolean, enabled: Boolean, onSelect: (AcpPresetSpec) -> Unit) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(text = if (isZh) "快捷预设" else "Quick Presets", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = colors.muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BUILTIN_ACP_PRESETS.forEach { preset ->
                val shape = RoundedCornerShape(7.dp)
                Surface(
                    modifier = Modifier.clip(shape).clickable(enabled = enabled) { onSelect(preset) },
                    shape = shape,
                    color = colors.panel,
                    border = BorderStroke(1.dp, colors.borderSubtle),
                ) {
                    Text(text = preset.label, fontSize = 12.sp, color = colors.text, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun AcpAddFields(
    id: String,
    onId: (String) -> Unit,
    label: String,
    onLabel: (String) -> Unit,
    command: String,
    onCommand: (String) -> Unit,
    mode: String,
    onMode: (String) -> Unit,
    enabled: Boolean,
    isZh: Boolean,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        DesktopTextField(value = id, onValueChange = onId, label = if (isZh) "代理 ID" else "Agent ID", placeholder = "antigravity / codex", enabled = enabled, monospace = true, modifier = Modifier.weight(1f))
        DesktopTextField(value = label, onValueChange = onLabel, label = if (isZh) "显示名称" else "Label", placeholder = "Antigravity", enabled = enabled, modifier = Modifier.weight(1f))
    }
    DesktopTextField(value = command, onValueChange = onCommand, label = if (isZh) "Stdio 启动命令" else "Stdio Command", placeholder = "agy acp", enabled = enabled, monospace = true)
    DesktopTextField(value = mode, onValueChange = onMode, label = if (isZh) "默认 ACP 模式（选填）" else "Default Mode (optional)", placeholder = "ask / read-only / workspace-write", enabled = enabled, monospace = true)
}

@Composable
private fun AcpAddFooter(saving: Boolean, enabled: Boolean, isZh: Boolean, onCancel: () -> Unit, onSubmit: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        DesktopActionButton(label = if (isZh) "取消" else "Cancel", enabled = !saving, subtle = true, onClick = onCancel)
        DesktopActionButton(label = if (saving) (if (isZh) "保存中…" else "Saving…") else (if (isZh) "保存代理" else "Save Agent"), icon = Icons.Rounded.Check, enabled = enabled, primary = true, onClick = onSubmit)
    }
}

@Composable
private fun AcpConfiguredAgentsList(
    agents: List<DesktopAcpAgentDto>,
    connected: Boolean,
    isZh: Boolean,
    onDelete: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    if (agents.isEmpty()) {
        DesktopSettingsCard(contentPadding = PaddingValues(14.dp)) {
            Text(
                text = if (isZh) "尚未配置外部 ACP 代理。添加后可在右侧检查器的「ACP」标签页直接对话与审批。" else "No external ACP agents configured. Add one to run and approve sessions in the right Inspector ACP tab.",
                fontSize = 12.5.sp,
                color = colors.muted,
            )
        }
        return
    }
    DesktopSettingsCard(contentPadding = PaddingValues(0.dp)) {
        agents.forEachIndexed { idx, agent ->
            if (idx > 0) HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(if (agent.enabled) colors.success else colors.tertiary))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(text = agent.label.ifBlank { agent.id }, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = colors.text)
                        DesktopMetaBadge(text = "ACP v1", accent = true)
                    }
                    Text(text = agent.command.joinToString(" "), fontFamily = FontFamily.Monospace, fontSize = 11.5.sp, color = colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DesktopActionButton(label = if (isZh) "移除" else "Remove", icon = Icons.Outlined.DeleteOutline, enabled = connected, subtle = true, onClick = { onDelete(agent.id) })
            }
        }
    }
}

internal fun splitShellCommandTokens(raw: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    for (ch in raw.trim()) {
        when {
            quote != null && ch == quote -> quote = null
            quote == null && (ch == '"' || ch == '\'') -> quote = ch
            quote == null && ch.isWhitespace() -> if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
            else -> cur.append(ch)
        }
    }
    if (cur.isNotEmpty()) out += cur.toString()
    return out
}
