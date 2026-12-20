package cc.noharry.bothy.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/**
 * Adaptive Settings navigation host supporting both Compact (mobile stack drill-down)
 * and Expanded (tablet/desktop two-pane master-detail) layouts.
 *
 * Pass [initialRoute] = [SettingsRoute.Models] when jumping straight from Chat's
 * "Configure Model" CTA.
 */
@Composable
fun SettingsFlowHost(
    store: BothyStore,
    preferences: AppPreferences,
    isExpanded: Boolean,
    initialRoute: SettingsRoute = SettingsRoute.Home,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by store.state.collectAsState()
    var backStack by remember(initialRoute) { mutableStateOf(listOf(initialRoute)) }
    val currentRoute = backStack.lastOrNull() ?: SettingsRoute.Home

    if (isExpanded) {
        val activeDetail = resolveExpandedRoute(currentRoute, state)
        ExpandedSettingsHost(
            store = store,
            preferences = preferences,
            state = state,
            activeDetail = activeDetail,
            onSelectRoute = { route -> backStack = listOf(route) },
            onClose = onClose,
            modifier = modifier,
        )
    } else {
        CompactSettingsHost(
            store = store,
            preferences = preferences,
            currentRoute = currentRoute,
            onSelectRoute = { route -> backStack = pushSettingsRoute(backStack, route) },
            onBack = {
                val popped = popSettingsRoute(backStack)
                if (popped == null) onClose() else backStack = popped
            },
            modifier = modifier,
        )
    }
}

@Composable
private fun CompactSettingsHost(
    store: BothyStore,
    preferences: AppPreferences,
    currentRoute: SettingsRoute,
    onSelectRoute: (SettingsRoute) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (currentRoute == SettingsRoute.Home) {
        SettingsHomeScreen(
            store = store,
            onSelectRoute = onSelectRoute,
            onBack = onBack,
            modifier = modifier,
        )
    } else {
        SettingsDetailRouteContent(
            route = currentRoute,
            store = store,
            preferences = preferences,
            showBack = true,
            onBack = onBack,
            modifier = modifier,
        )
    }
}

@Composable
private fun ExpandedSettingsHost(
    store: BothyStore,
    preferences: AppPreferences,
    state: BothyState,
    activeDetail: SettingsRoute,
    onSelectRoute: (SettingsRoute) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(modifier = modifier.fillMaxSize().background(colors.bg)) {
        Column(modifier = Modifier.width(300.dp).fillMaxHeight().background(colors.panel)) {
            SettingsTopBar(title = strings.settings, showBack = true, onBack = onClose)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SettingsCategoryGroups(
                    state = state,
                    strings = strings,
                    selectedRoute = activeDetail,
                    showChevrons = false,
                    onSelectRoute = onSelectRoute,
                )
                SettingsVersionFooter(state = state)
            }
        }
        VerticalDivider(thickness = 1.dp, color = colors.borderSubtle)
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            SettingsDetailRouteContent(
                route = activeDetail,
                store = store,
                preferences = preferences,
                showBack = false,
                onBack = null,
            )
        }
    }
}

@Composable
private fun SettingsDetailRouteContent(
    route: SettingsRoute,
    store: BothyStore,
    preferences: AppPreferences,
    showBack: Boolean,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val effectiveBack = if (showBack) onBack else null
    when (route) {
        SettingsRoute.Home, SettingsRoute.Models ->
            ModelSettingsScreen(store = store, onBack = effectiveBack, modifier = modifier)
        SettingsRoute.ToolsMcpSkills ->
            ToolsMcpSkillsScreen(store = store, onBack = effectiveBack, modifier = modifier)
        SettingsRoute.DeviceControl ->
            DeviceControlScreen(store = store, onBack = effectiveBack, modifier = modifier)
        SettingsRoute.Memory ->
            MemoryScreen(store = store, onBack = effectiveBack, modifier = modifier)
        SettingsRoute.UsageData ->
            UsageDataScreen(store = store, onBack = effectiveBack, modifier = modifier)
        SettingsRoute.AppearanceLanguage ->
            AppearanceLanguageScreen(
                store = store,
                preferences = preferences,
                onBack = effectiveBack,
                modifier = modifier,
            )
    }
}
