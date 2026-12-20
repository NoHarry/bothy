package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

private data class ShortcutCheatItem(
    val titleZh: String,
    val titleEn: String,
    val descZh: String,
    val descEn: String,
    val keysMac: List<String>,
    val keysOther: List<String>,
)

private val WORKBENCH_SHORTCUTS = listOf(
    ShortcutCheatItem("新建对话", "New conversation", "在当前工作区开始新的对话线程", "Start a new conversation thread in the active workspace", listOf("⌘", "N"), listOf("Ctrl", "N")),
    ShortcutCheatItem("命令面板", "Command palette", "快速搜索工作台操作与近期对话", "Quickly search workbench actions and recent threads", listOf("⌘", "K"), listOf("Ctrl", "K")),
    ShortcutCheatItem("切换左侧栏", "Toggle sidebar", "展开或收起项目与对话侧边栏", "Show or hide the projects and threads sidebar", listOf("⌘", "B"), listOf("Ctrl", "B")),
    ShortcutCheatItem("切换右侧检查器", "Toggle inspector", "展开或收起变更、文件与工作树检查器", "Show or hide the changes, files, and worktrees inspector", listOf("⌘", "\\"), listOf("Ctrl", "\\")),
    ShortcutCheatItem("打开设置", "Open settings", "打开或关闭桌面端设置弹窗", "Open or close the desktop settings modal", listOf("⌘", ","), listOf("Ctrl", ",")),
    ShortcutCheatItem("放大 / 缩小字号", "Zoom font size", "实时微调桌面端字体大小（0.85x–1.25x）", "Scale desktop typography size live (0.85x–1.25x)", listOf("⌘", "+ / -"), listOf("Ctrl", "+ / -")),
    ShortcutCheatItem("重置默认字号", "Reset font size", "恢复桌面端默认 1.0x 字号比例", "Reset desktop typography scale to default 1.0x", listOf("⌘", "0"), listOf("Ctrl", "0")),
)

private val COMPOSER_SHORTCUTS = listOf(
    ShortcutCheatItem("发送消息", "Send message", "提交当前输入框中的消息或中途引导", "Submit the current message or steering instruction", listOf("Enter"), listOf("Enter")),
    ShortcutCheatItem("换行", "New line", "在输入框内插入换行符", "Insert a line break inside the composer", listOf("Shift", "Enter"), listOf("Shift", "Enter")),
    ShortcutCheatItem("关闭弹窗 / 停止生成", "Dismiss / Stop run", "依次关闭命令面板、设置弹窗或中断当前运行", "Dismiss active modal or interrupt the running turn", listOf("Esc"), listOf("Esc")),
)

/** Clean read-only keyboard shortcut reference tab matching Antigravity & Codex desktop settings. */
@Composable
internal fun DesktopShortcutsSettingsPane(modifier: Modifier = Modifier) {
    val isZh = LocalAppStrings.current.isZh
    val isMac = remember { System.getProperty("os.name").orEmpty().lowercase().contains("mac") }

    DesktopSettingsScrollContainer(modifier = modifier) {
        DesktopSettingsPageHeader(
            title = if (isZh) "快捷键" else "Shortcuts",
            subtitle = if (isZh) "工作台导航、窗口面板与对话输入的键盘快捷键一览。" else "Keyboard shortcuts for navigation, panels, and the chat composer.",
        )
        ShortcutCheatGroup(
            heading = if (isZh) "工作台导航" else "Navigation & Panels",
            items = WORKBENCH_SHORTCUTS,
            isZh = isZh,
            isMac = isMac,
        )
        ShortcutCheatGroup(
            heading = if (isZh) "对话输入" else "Chat Composer",
            items = COMPOSER_SHORTCUTS,
            isZh = isZh,
            isMac = isMac,
        )
    }
}

@Composable
private fun ShortcutCheatGroup(
    heading: String,
    items: List<ShortcutCheatItem>,
    isZh: Boolean,
    isMac: Boolean,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        DesktopSettingsSectionLabel(text = heading, modifier = Modifier.padding(bottom = 8.dp))
        items.forEach { item ->
            DesktopHairlineSettingRow(
                title = if (isZh) item.titleZh else item.titleEn,
                subtitle = if (isZh) item.descZh else item.descEn,
            ) {
                ShortcutKeycapsRow(keys = if (isMac) item.keysMac else item.keysOther)
            }
        }
    }
}

@Composable
private fun ShortcutKeycapsRow(keys: List<String>) {
    val colors = LocalBothyColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        keys.forEach { cap ->
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = colors.panel,
                border = BorderStroke(1.dp, colors.border),
            ) {
                Text(
                    text = cap,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.text,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
        }
    }
}
