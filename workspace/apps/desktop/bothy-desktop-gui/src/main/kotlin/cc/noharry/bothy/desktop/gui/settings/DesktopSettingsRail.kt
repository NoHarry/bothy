package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.protocol.BOTHY_CLIENT_VERSION
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/**
 * Clean `216.dp` left navigation rail matching Antigravity & Codex Settings:
 * live pill search box, muted `Settings` group header, flat monochrome-icon nav rows
 * with borderless soft rounded active highlight, and subtle version footer.
 */
@Composable
internal fun DesktopSettingsRail(
    selectedSection: DesktopSettingsSection,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onSelectSection: (DesktopSettingsSection) -> Unit,
    state: BothyState,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val visibleSections = filterDesktopSettingsSections(searchQuery)

    Column(
        modifier = modifier
            .width(196.dp)
            .fillMaxHeight()
            .background(colors.panel)
            .padding(horizontal = 10.dp, vertical = 12.dp),
    ) {
        SettingsRailSearchPill(query = searchQuery, isZh = isZh, onQueryChange = onSearchQueryChange)
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = if (isZh) "设置" else "Settings",
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = colors.tertiary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
        SettingsRailSectionList(
            sections = visibleSections,
            selectedSection = selectedSection,
            isZh = isZh,
            onSelectSection = onSelectSection,
            modifier = Modifier.weight(1f),
        )
        SettingsRailFooter(state = state)
    }
}

@Composable
private fun SettingsRailSectionList(
    sections: List<DesktopSettingsSection>,
    selectedSection: DesktopSettingsSection,
    isZh: Boolean,
    onSelectSection: (DesktopSettingsSection) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (sections.isEmpty()) {
            Text(
                text = if (isZh) "无匹配设置项" else "No matching settings",
                fontSize = 12.sp,
                color = LocalBothyColors.current.tertiary,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            )
            return
        }
        sections.forEach { section ->
            SettingsRailNavRow(
                section = section,
                selected = section == selectedSection,
                isZh = isZh,
                onClick = { onSelectSection(section) },
            )
        }
    }
}

@Composable
private fun SettingsRailSearchPill(
    query: String,
    isZh: Boolean,
    onQueryChange: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp, color = colors.text)
    val fieldState = rememberSyncedTextFieldState(query, onQueryChange)
    Surface(
        modifier = Modifier.fillMaxWidth().height(32.dp),
        shape = RoundedCornerShape(999.dp),
        color = colors.bg.copy(alpha = if (colors.isDark) 0.55f else 0.90f),
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(14.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (fieldState.text.isEmpty()) {
                    Text(if (isZh) "搜索设置" else "Search settings", style = textStyle.copy(color = colors.tertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                BasicTextField(
                    state = fieldState,
                    lineLimits = TextFieldLineLimits.SingleLine,
                    textStyle = textStyle,
                    cursorBrush = SolidColor(colors.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(13.dp).clickable { onQueryChange("") })
            }
        }
    }
}

@Composable
private fun SettingsRailNavRow(
    section: DesktopSettingsSection,
    selected: Boolean,
    isZh: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(8.dp)
    val bg = when {
        selected && colors.isDark -> colors.elevated
        selected -> colors.text.copy(alpha = 0.08f)
        else -> Color.Transparent
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = sectionIcon(section),
            contentDescription = null,
            tint = if (selected) colors.text else colors.muted,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = sectionTitle(section, isZh),
            fontSize = 12.5.sp,
            lineHeight = 17.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) colors.text else colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SettingsRailFooter(state: BothyState) {
    val colors = LocalBothyColors.current
    val serverLabel = state.serverInfo.version.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    Text(
        text = "Bothy v$BOTHY_CLIENT_VERSION$serverLabel",
        fontSize = 11.sp,
        color = colors.tertiary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

internal fun sectionTitle(section: DesktopSettingsSection, isZh: Boolean): String = when (section) {
    DesktopSettingsSection.GENERAL -> if (isZh) "通用" else "General"
    DesktopSettingsSection.MODELS -> if (isZh) "模型与服务商" else "Models & Providers"
    DesktopSettingsSection.TOOLS_MCP -> if (isZh) "工具与插件" else "Tools & Plugins"
    DesktopSettingsSection.MEMORY -> if (isZh) "记忆" else "Memory"
    DesktopSettingsSection.USAGE_DATA -> if (isZh) "用量与数据" else "Usage & Data"
    DesktopSettingsSection.SHORTCUTS -> if (isZh) "快捷键" else "Shortcuts"
}

private fun sectionIcon(section: DesktopSettingsSection): ImageVector = when (section) {
    DesktopSettingsSection.GENERAL -> Icons.Outlined.Tune
    DesktopSettingsSection.MODELS -> Icons.Outlined.AutoAwesome
    DesktopSettingsSection.TOOLS_MCP -> Icons.Outlined.Extension
    DesktopSettingsSection.MEMORY -> Icons.Rounded.BookmarkBorder
    DesktopSettingsSection.USAGE_DATA -> Icons.Rounded.BarChart
    DesktopSettingsSection.SHORTCUTS -> Icons.Rounded.Keyboard
}
