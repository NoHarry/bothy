package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.RuntimeSkillView
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.refreshMcpStatus
import cc.noharry.bothy.client.state.refreshPlugins
import cc.noharry.bothy.client.state.setFileEditEnabled
import cc.noharry.bothy.client.state.setShellEnabled
import cc.noharry.bothy.client.state.setSkillEnabled
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * Native desktop Tools, Plugins, MCP & Skills pane displaying real loaded runtime plugins
 * (`plugins/list`), built-in workspace capabilities (`shellEnabled`, `fileEditEnabled`),
 * configured MCP servers (`mcp/status`), and loaded skills.
 */
@Composable
internal fun DesktopToolsPluginsPane(
    store: BothyStore,
    discoveredSkills: List<DesktopSkillItemDto> = emptyList(),
    onReloadSkills: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val isZh = LocalAppStrings.current.isZh
    val scope = rememberCoroutineScope()
    var feedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val runToggle: (suspend () -> Boolean) -> Unit = { action ->
        scope.launch {
            val res = store.runScopedAction(action)
            if (!res.value) feedback = (res.error ?: (if (isZh) "更新失败" else "Update failed")) to true
        }
    }

    LaunchedEffect(state.connected) {
        if (state.connected) { store.refreshPlugins(); store.refreshMcpStatus() }
    }

    DesktopSettingsScrollContainer(modifier = modifier) {
        ToolsPluginsHeader(isZh = isZh, connected = state.connected) {
            scope.launch { store.refreshPlugins(); store.refreshMcpStatus() }
            onReloadSkills()
        }
        feedback?.let { (msg, err) -> DesktopFeedbackStrip(message = msg, isError = err) }
        LoadedPluginsSection(plugins = state.plugins, isZh = isZh)
        DesktopAcpSettingsSection(store = store, state = state, isZh = isZh) { msg, err -> feedback = msg to err }
        BuiltInCapabilitiesSection(
            state = state,
            isZh = isZh,
            onToggleShell = { on -> runToggle { store.setShellEnabled(on) } },
            onToggleFileEdit = { on -> runToggle { store.setFileEditEnabled(on) } },
        )
        ConfiguredMcpSection(state = state, isZh = isZh)
        DiscoveredDesktopSkillsSection(discoveredSkills, state.connected, isZh, onReloadSkills)
        if (state.preferences.runtimeSkills.isNotEmpty()) {
            DesktopSkillsSection(state.preferences.runtimeSkills, state.connected, isZh) { id, on ->
                scope.launch { store.setSkillEnabled(id, on) }
            }
        }
    }
}

@Composable
private fun ToolsPluginsHeader(
    isZh: Boolean,
    connected: Boolean,
    onRefresh: () -> Unit,
) {
    DesktopSettingsPageHeader(
        title = if (isZh) "工具与插件" else "Tools & Plugins",
        subtitle = if (isZh) "查看当前运行的桌面插件、内置工作区能力与已挂载的 MCP 服务器。" else "Inspect active runtime plugins, built-in workspace tools, and configured MCP servers.",
        trailing = {
            DesktopActionButton(
                label = if (isZh) "刷新" else "Refresh",
                icon = Icons.Rounded.Refresh,
                enabled = connected,
                subtle = true,
                onClick = onRefresh,
            )
        },
    )
}

@Composable
private fun LoadedPluginsSection(plugins: List<PluginView>, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DesktopSettingsSectionLabel(
            text = if (isZh) "已加载插件" else "Loaded Plugins",
            subtitle = if (isZh) "当前桌面服务进程中注册并运行的扩展插件" else "Active plugins registered in the desktop runtime host",
        )
        if (plugins.isEmpty()) {
            DesktopSettingsCard(contentPadding = PaddingValues(14.dp)) {
                Text(
                    text = if (isZh) "未检测到已加载的运行时插件。" else "No loaded runtime plugins reported.",
                    fontSize = 12.5.sp,
                    color = colors.muted,
                )
            }
            return
        }
        DesktopSettingsCard(contentPadding = PaddingValues(0.dp)) {
            plugins.forEachIndexed { idx, plugin ->
                if (idx > 0) HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
                PluginItemRow(plugin = plugin, isZh = isZh)
            }
        }
    }
}

@Composable
private fun PluginItemRow(plugin: PluginView, isZh: Boolean) {
    val colors = LocalBothyColors.current
    val meta = describeDesktopPlugin(plugin.id, isZh)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (plugin.running && plugin.enabled) colors.success else colors.tertiary),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text = meta.first, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.text)
                Text(text = plugin.id, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.tertiary)
            }
            Text(text = meta.second, fontSize = 12.sp, color = colors.muted)
        }
        DesktopMetaBadge(
            text = if (plugin.running) (if (isZh) "运行中" else "Running") else (if (isZh) "已停用" else "Stopped"),
            accent = plugin.running,
        )
        if (plugin.required) {
            DesktopMetaBadge(text = if (isZh) "核心" else "Core")
        }
    }
}

@Composable
private fun BuiltInCapabilitiesSection(
    state: BothyState,
    isZh: Boolean,
    onToggleShell: (Boolean) -> Unit,
    onToggleFileEdit: (Boolean) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DesktopSettingsSectionLabel(
            text = if (isZh) "内置工作区工具" else "Built-in Workspace Tools",
            modifier = Modifier.padding(bottom = 8.dp),
        )
        DesktopHairlineSettingRow(
            title = if (isZh) "终端命令执行 (Shell)" else "Terminal Execution (Shell)",
            subtitle = if (isZh) "允许 Agent 在当前工作区内运行命令、构建与测试" else "Allow agent to run shell commands, builds, and tests in workspace",
        ) {
            DesktopToggleSwitch(checked = state.shellEnabled, enabled = state.connected, onCheckedChange = onToggleShell)
        }
        DesktopHairlineSettingRow(
            title = if (isZh) "文件编辑与补丁 (File Edit)" else "File Editing & Patching",
            subtitle = if (isZh) "允许 Agent 读写工作区代码文件并应用补丁" else "Allow agent to modify workspace files and apply patches",
        ) {
            DesktopToggleSwitch(checked = state.fileEditEnabled, enabled = state.connected, onCheckedChange = onToggleFileEdit)
        }
    }
}

@Composable
private fun ConfiguredMcpSection(state: BothyState, isZh: Boolean) {
    val colors = LocalBothyColors.current
    val mcpIds = remember(state.mcpStatus, state.mcpProviders) {
        (state.mcpStatus.titles.keys + state.mcpProviders.map { it.id }).distinct()
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DesktopSettingsSectionLabel(
            text = if (isZh) "MCP 服务器" else "MCP Servers",
            subtitle = if (isZh) "在 ~/.bothy/config.json 的 \"mcp\" 节点配置外部 HTTP/Stdio MCP 服务器" else "Configured via the \"mcp\" section in ~/.bothy/config.json",
        )
        if (mcpIds.isEmpty()) {
            DesktopSettingsCard(contentPadding = PaddingValues(14.dp)) {
                Text(
                    text = if (isZh) "尚未配置外部 MCP 服务器。你可以在 ~/.bothy/config.json 中添加 HTTP 或 Stdio MCP 服务。" else "No external MCP servers configured yet. Add HTTP or Stdio servers in ~/.bothy/config.json.",
                    fontSize = 12.5.sp,
                    color = colors.muted,
                )
            }
            return
        }
        DesktopSettingsCard(contentPadding = PaddingValues(0.dp)) {
            mcpIds.forEachIndexed { idx, id ->
                if (idx > 0) HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
                val title = state.mcpStatus.titles[id] ?: id
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(colors.success))
                    Text(text = title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = colors.text, modifier = Modifier.weight(1f))
                    DesktopMetaBadge(text = "MCP", accent = true)
                }
            }
        }
    }
}

@Composable
private fun DiscoveredDesktopSkillsSection(
    skills: List<DesktopSkillItemDto>,
    connected: Boolean,
    isZh: Boolean,
    onReload: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DesktopSettingsSectionLabel(
                text = if (isZh) "工作区与全局技能 (SKILL.md)" else "Workspace & Global Skills (SKILL.md)",
                subtitle = if (isZh) "输入 /<skill-name> 直接触发，或点击重新扫描磁盘" else "Invoke via /<skill-name> [args] in the composer, or reload from disk",
                modifier = Modifier.weight(1f),
            )
            DesktopActionButton(
                label = if (isZh) "重载技能" else "Reload",
                icon = Icons.Rounded.Refresh,
                enabled = connected,
                subtle = true,
                onClick = onReload,
            )
        }
        if (skills.isEmpty()) {
            DesktopSettingsCard(contentPadding = PaddingValues(14.dp)) {
                Text(
                    text = if (isZh) "未发现 SKILL.md（支持 .agents/skills、.claude/skills、.bothy/skills 与 ~/.agents/skills）。" else "No SKILL.md files found (.agents/skills, .claude/skills, .bothy/skills, or ~/.agents/skills).",
                    fontSize = 12.5.sp,
                    color = colors.muted,
                )
            }
            return
        }
        DesktopSettingsCard(contentPadding = PaddingValues(0.dp)) {
            skills.forEachIndexed { idx, skill ->
                if (idx > 0) HorizontalDivider(thickness = 1.dp, color = colors.borderSubtle)
                DiscoveredSkillRow(skill = skill, isZh = isZh)
            }
        }
    }
}

@Composable
private fun DiscoveredSkillRow(skill: DesktopSkillItemDto, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text = "/${skill.name}", fontFamily = FontFamily.Monospace, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = colors.text)
                Text(text = skill.path, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = colors.tertiary)
            }
            Text(text = skill.description, fontSize = 12.sp, color = colors.muted)
        }
        val scopeLabel = if (skill.scope == "workspace") (if (isZh) "工作区" else "workspace") else (if (isZh) "全局" else "global")
        DesktopMetaBadge(text = scopeLabel, accent = skill.scope == "workspace")
    }
}

@Composable
private fun DesktopSkillsSection(
    skills: List<RuntimeSkillView>,
    connected: Boolean,
    isZh: Boolean,
    onToggle: (String, Boolean) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DesktopSettingsSectionLabel(
            text = if (isZh) "已发现技能 (Skills)" else "Skills",
            modifier = Modifier.padding(bottom = 8.dp),
        )
        skills.forEach { skill ->
            DesktopHairlineSettingRow(
                title = skill.label.ifBlank { skill.id },
                subtitle = skill.description.takeIf { it.isNotBlank() },
            ) {
                DesktopToggleSwitch(checked = skill.enabled, enabled = connected, onCheckedChange = { onToggle(skill.id, it) })
            }
        }
    }
}

internal fun describeDesktopPlugin(pluginId: String, isZh: Boolean): Pair<String, String> = when (pluginId) {
    "models" -> if (isZh) "模型路由与目录" to "负责模型协议适配、远端拉取与配置解析" else "Model Routing & Catalog" to "Handles provider wire protocols, model listing, and config resolution"
    "desktop-checkpoint", "desktop-checkpoints" -> if (isZh) "文件检查点与撤销" to "自动记录每轮代码修改，支持一键回滚" else "Checkpoints & Undo" to "Snapshots turn file mutations for one-click rollback"
    "desktop-kit" -> if (isZh) "桌面研发套件" to "提供代码验证钩子、Markdown 长期记忆、上下文压缩与子 Agent 协作" else "Desktop Agent Kit" to "Coding verification, Markdown memory, tiered compaction, and subagents"
    "desktop-worktrees" -> if (isZh) "Git 工作树隔离" to "为并行多 Agent 分配独立 Git Worktree 并支持差异合并" else "Git Worktree Isolation" to "Provisions isolated Git worktrees for parallel agent swarms"
    "desktop-console-support" -> if (isZh) "桌面控制台桥接" to "提供多服务商管理、历史用量聚合、记忆读写与数据清理" else "Desktop Console Bridge" to "Multi-provider registry, usage aggregation, memory, and data cleanup"
    "desktop-acp" -> if (isZh) "ACP 双向协议桥接" to "提供标准 ACP v1 外部代理调度、流式观测与权限审批" else "ACP Protocol Bridge" to "Standard ACP v1 external agent runner, live streaming, and interactive approvals"
    else -> pluginId to if (isZh) "桌面运行时扩展插件" else "Desktop runtime extension plugin"
}
