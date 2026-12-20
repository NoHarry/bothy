package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.desktop.gui.settings.DesktopGeneralSettingsPane
import cc.noharry.bothy.desktop.gui.settings.DesktopModelsSettingsPane
import cc.noharry.bothy.desktop.gui.settings.DesktopSettingsRail
import cc.noharry.bothy.desktop.gui.settings.DesktopSettingsSection
import cc.noharry.bothy.desktop.gui.settings.DesktopShortcutsSettingsPane
import cc.noharry.bothy.desktop.gui.settings.DesktopToolsPluginsPane
import cc.noharry.bothy.desktop.gui.settings.toDesktopSettingsSection
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.settings.MemoryScreen
import cc.noharry.bothy.ui.settings.SettingsRoute
import cc.noharry.bothy.ui.settings.UsageDataScreen

private const val SETTINGS_MODAL_MAX_WIDTH_DP: Float = 880f
private const val SETTINGS_MODAL_MAX_HEIGHT_DP: Float = 620f
private const val SETTINGS_MODAL_VIEWPORT_RATIO: Float = 0.90f

/**
 * Centered elevated desktop Settings modal (`920.dp x 660.dp`, max 90% viewport) matching
 * DSH (`ui-settings-models`) & Antigravity/Codex desktop ergonomics: searchable `216.dp` left rail,
 * hairline-divided right pane with `VerticalScrollbar`, and a single subtle `×` close button.
 */
@Composable
fun DesktopSettingsModal(
    store: BothyStore,
    preferences: AppPreferences,
    initialRoute: SettingsRoute = SettingsRoute.Home,
    onClose: () -> Unit,
    discoveredSkills: List<DesktopSkillItemDto> = emptyList(),
    onReloadSkills: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    var activeSection by remember(initialRoute) { mutableStateOf(initialRoute.toDesktopSettingsSection()) }
    var railQuery by remember { mutableStateOf("") }
    val backdropInteraction = remember { MutableInteractionSource() }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.46f))
            .clickable(interactionSource = backdropInteraction, indication = null, onClick = onClose),
        contentAlignment = Alignment.Center,
    ) {
        val modalWidth = minOf(SETTINGS_MODAL_MAX_WIDTH_DP, maxWidth.value * SETTINGS_MODAL_VIEWPORT_RATIO).dp
        val modalHeight = minOf(SETTINGS_MODAL_MAX_HEIGHT_DP, maxHeight.value * SETTINGS_MODAL_VIEWPORT_RATIO).dp
        DesktopSettingsModalCard(
            width = modalWidth,
            height = modalHeight,
            activeSection = activeSection,
            railQuery = railQuery,
            onRailQueryChange = { railQuery = it },
            onSelectSection = { activeSection = it },
            state = state,
            store = store,
            preferences = preferences,
            discoveredSkills = discoveredSkills,
            onReloadSkills = onReloadSkills,
            onClose = onClose,
        )
    }
}

@Composable
private fun DesktopSettingsModalCard(
    width: androidx.compose.ui.unit.Dp,
    height: androidx.compose.ui.unit.Dp,
    activeSection: DesktopSettingsSection,
    railQuery: String,
    onRailQueryChange: (String) -> Unit,
    onSelectSection: (DesktopSettingsSection) -> Unit,
    state: cc.noharry.bothy.client.state.BothyState,
    store: BothyStore,
    preferences: AppPreferences,
    discoveredSkills: List<DesktopSkillItemDto>,
    onReloadSkills: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val cardInteraction = remember { MutableInteractionSource() }
    Surface(
        modifier = Modifier
            .width(width)
            .height(height)
            .clickable(interactionSource = cardInteraction, indication = null, onClick = {}),
        shape = RoundedCornerShape(16.dp),
        color = colors.bg,
        border = BorderStroke(1.dp, colors.border),
        shadowElevation = 24.dp,
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            DesktopSettingsRail(activeSection, railQuery, onRailQueryChange, onSelectSection, state)
            VerticalDivider(thickness = 1.dp, color = colors.borderSubtle)
            DesktopSettingsContentHost(activeSection, store, preferences, discoveredSkills, onReloadSkills, onClose, Modifier.weight(1f).fillMaxHeight())
        }
    }
}

@Composable
private fun DesktopSettingsContentHost(
    section: DesktopSettingsSection,
    store: BothyStore,
    preferences: AppPreferences,
    discoveredSkills: List<DesktopSkillItemDto>,
    onReloadSkills: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val wrappedModifier = Modifier.fillMaxSize().padding(start = 12.dp, end = 48.dp)
    Box(modifier = modifier.background(LocalBothyColors.current.bg)) {
        when (section) {
            DesktopSettingsSection.GENERAL ->
                DesktopGeneralSettingsPane(store = store, preferences = preferences, modifier = Modifier.fillMaxSize())
            DesktopSettingsSection.MODELS ->
                DesktopModelsSettingsPane(store = store, preferences = preferences, modifier = Modifier.fillMaxSize())
            DesktopSettingsSection.TOOLS_MCP ->
                DesktopToolsPluginsPane(
                    store = store,
                    discoveredSkills = discoveredSkills,
                    onReloadSkills = onReloadSkills,
                    modifier = Modifier.fillMaxSize(),
                )
            DesktopSettingsSection.MEMORY ->
                MemoryScreen(store = store, onBack = null, modifier = wrappedModifier)
            DesktopSettingsSection.USAGE_DATA ->
                UsageDataScreen(store = store, onBack = null, modifier = wrappedModifier)
            DesktopSettingsSection.SHORTCUTS ->
                DesktopShortcutsSettingsPane(modifier = Modifier.fillMaxSize())
        }
        SettingsModalCloseButton(
            onClick = onClose,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 18.dp, end = 16.dp),
        )
    }
}

@Composable
private fun SettingsModalCloseButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = modifier
            .size(30.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Close,
            contentDescription = strings.close,
            tint = colors.muted,
            modifier = Modifier.size(17.dp),
        )
    }
}
