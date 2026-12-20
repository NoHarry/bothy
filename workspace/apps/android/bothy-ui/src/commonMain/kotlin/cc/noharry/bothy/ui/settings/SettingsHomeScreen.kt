package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.settingsAppearanceSubtitle
import cc.noharry.bothy.client.l10n.settingsAppearanceTitle
import cc.noharry.bothy.client.l10n.settingsDeviceSubtitle
import cc.noharry.bothy.client.l10n.settingsDeviceTitle
import cc.noharry.bothy.client.l10n.settingsMemorySubtitle
import cc.noharry.bothy.client.l10n.settingsMemoryTitle
import cc.noharry.bothy.client.l10n.settingsModelsSubtitle
import cc.noharry.bothy.client.l10n.settingsModelsTitle
import cc.noharry.bothy.client.l10n.settingsToolsSubtitle
import cc.noharry.bothy.client.l10n.settingsToolsTitle
import cc.noharry.bothy.client.l10n.settingsUsageSubtitle
import cc.noharry.bothy.client.l10n.settingsUsageTitle
import cc.noharry.bothy.client.protocol.BOTHY_CLIENT_VERSION
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/** Grouped Stitch settings home screen matching `settings_home_screen.dart`. */
@Composable
fun SettingsHomeScreen(
    store: BothyStore,
    onSelectRoute: (SettingsRoute) -> Unit,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    val strings = LocalAppStrings.current
    val snackbarHostState = remember { SnackbarHostState() }

    SettingsPageScaffold(
        title = strings.settings,
        snackbarHostState = snackbarHostState,
        showBack = onBack != null,
        onBack = onBack,
        modifier = modifier,
    ) {
        SettingsCategoryGroups(
            state = state,
            strings = strings,
            selectedRoute = null,
            showChevrons = true,
            onSelectRoute = onSelectRoute,
        )
        SettingsVersionFooter(state = state)
    }
}

@Composable
internal fun SettingsCategoryGroups(
    state: BothyState,
    strings: AppStrings,
    selectedRoute: SettingsRoute?,
    showChevrons: Boolean,
    onSelectRoute: (SettingsRoute) -> Unit,
) {
    val primaryGroup = buildPrimaryEntries(state, strings)
    val secondaryGroup = buildSecondaryEntries(state, strings)
    SettingsCategoryCard(
        entries = primaryGroup,
        selectedRoute = selectedRoute,
        showChevrons = showChevrons,
        onSelectRoute = onSelectRoute,
    )
    SettingsCategoryCard(
        entries = secondaryGroup,
        selectedRoute = selectedRoute,
        showChevrons = showChevrons,
        onSelectRoute = onSelectRoute,
    )
}

@Composable
internal fun SettingsVersionFooter(state: BothyState, modifier: Modifier = Modifier) {
    val serverSuffix = state.serverInfo.name.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    Text(
        text = "Bothy · v$BOTHY_CLIENT_VERSION$serverSuffix",
        style = MaterialTheme.typography.bodySmall,
        color = LocalBothyColors.current.muted,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp),
    )
}

private data class SettingsCategoryEntry(
    val route: SettingsRoute,
    val icon: ImageVector,
    val title: String,
    val subtitle: String,
    val trailingText: String? = null,
)

private fun buildPrimaryEntries(state: BothyState, strings: AppStrings): List<SettingsCategoryEntry> = buildList {
    add(
        SettingsCategoryEntry(
            route = SettingsRoute.Models,
            icon = Icons.Outlined.AutoAwesome,
            title = strings.settingsModelsTitle,
            subtitle = strings.settingsModelsSubtitle,
            trailingText = state.configEditor.model.takeIf { it.isNotEmpty() },
        ),
    )
    if (shouldShowDeviceSettings(state)) {
        add(
            SettingsCategoryEntry(
                route = SettingsRoute.DeviceControl,
                icon = Icons.Rounded.PhoneAndroid,
                title = strings.settingsDeviceTitle,
                subtitle = strings.settingsDeviceSubtitle,
            ),
        )
    }
    add(
        SettingsCategoryEntry(
            route = SettingsRoute.ToolsMcpSkills,
            icon = Icons.Outlined.Extension,
            title = strings.settingsToolsTitle,
            subtitle = strings.settingsToolsSubtitle,
        ),
    )
}

private fun buildSecondaryEntries(state: BothyState, strings: AppStrings): List<SettingsCategoryEntry> = buildList {
    if (shouldShowMemorySettings(state)) {
        add(
            SettingsCategoryEntry(
                route = SettingsRoute.Memory,
                icon = Icons.Rounded.BookmarkBorder,
                title = strings.settingsMemoryTitle,
                subtitle = strings.settingsMemorySubtitle,
                trailingText = state.memory.memories.size.takeIf { it > 0 }?.toString(),
            ),
        )
    }
    add(
        SettingsCategoryEntry(
            route = SettingsRoute.UsageData,
            icon = Icons.Rounded.BarChart,
            title = strings.settingsUsageTitle,
            subtitle = strings.settingsUsageSubtitle,
        ),
    )
    add(
        SettingsCategoryEntry(
            route = SettingsRoute.AppearanceLanguage,
            icon = Icons.Outlined.Palette,
            title = strings.settingsAppearanceTitle,
            subtitle = strings.settingsAppearanceSubtitle,
        ),
    )
}

@Composable
private fun SettingsCategoryCard(
    entries: List<SettingsCategoryEntry>,
    selectedRoute: SettingsRoute?,
    showChevrons: Boolean,
    onSelectRoute: (SettingsRoute) -> Unit,
) {
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
        entries.forEachIndexed { index, entry ->
            if (index > 0) BothyDivider()
            SettingsNavRow(
                entry = entry,
                selected = selectedRoute == entry.route,
                showChevron = showChevrons,
                onClick = { onSelectRoute(entry.route) },
            )
        }
    }
}

@Composable
private fun SettingsNavRow(
    entry: SettingsCategoryEntry,
    selected: Boolean,
    showChevron: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val rowBg = if (selected) colors.accentSoft.copy(alpha = 0.55f) else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(if (selected) colors.accentSoft else colors.panel),
            contentAlignment = Alignment.Center,
        ) {
            Icon(imageVector = entry.icon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = entry.title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = entry.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SettingsNavRowTrailing(trailingText = entry.trailingText, showChevron = showChevron)
    }
}

@Composable
private fun SettingsNavRowTrailing(trailingText: String?, showChevron: Boolean) {
    val colors = LocalBothyColors.current
    if (!trailingText.isNullOrEmpty()) {
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = trailingText,
            style = MaterialTheme.typography.labelSmall,
            color = colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 96.dp),
        )
    }
    if (showChevron) {
        Spacer(modifier = Modifier.width(4.dp))
        Icon(imageVector = Icons.Rounded.ChevronRight, contentDescription = null, tint = colors.muted)
    }
}
