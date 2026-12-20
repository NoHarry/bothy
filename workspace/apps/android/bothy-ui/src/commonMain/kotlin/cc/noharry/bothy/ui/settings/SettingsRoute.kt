package cc.noharry.bothy.ui.settings

import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.bothy.client.state.BothyState

/**
 * Navigation routes inside the Settings flow across Compact (stack drill-down)
 * and Expanded (master-detail split pane) layouts.
 */
enum class SettingsRoute {
    Home,
    Models,
    ToolsMcpSkills,
    DeviceControl,
    Memory,
    UsageData,
    AppearanceLanguage,
}

/** Whether Device & Screen Control should appear in Settings navigation for [state]. */
internal fun shouldShowDeviceSettings(state: BothyState): Boolean =
    state.isDeviceControlVisible(state.deviceStatus)

/** Whether Memory management should appear in Settings navigation for [state]. */
internal fun shouldShowMemorySettings(state: BothyState): Boolean =
    ServerFeatures.MEMORY in state.features || state.memory.memories.isNotEmpty()

/** Ordered category destinations shown in the Settings Home screen and Expanded rail. */
internal fun visibleSettingsCategories(state: BothyState): List<SettingsRoute> = buildList {
    add(SettingsRoute.Models)
    if (shouldShowDeviceSettings(state)) add(SettingsRoute.DeviceControl)
    add(SettingsRoute.ToolsMcpSkills)
    if (shouldShowMemorySettings(state)) add(SettingsRoute.Memory)
    add(SettingsRoute.UsageData)
    add(SettingsRoute.AppearanceLanguage)
}

/** Resolves the active detail route for Expanded two-pane layout (never blank Home). */
internal fun resolveExpandedRoute(current: SettingsRoute, state: BothyState): SettingsRoute {
    if (current != SettingsRoute.Home) return current
    return visibleSettingsCategories(state).firstOrNull() ?: SettingsRoute.Models
}

/** Pushes [route] onto compact [stack] without duplicating the current top entry. */
internal fun pushSettingsRoute(stack: List<SettingsRoute>, route: SettingsRoute): List<SettingsRoute> {
    if (stack.lastOrNull() == route) return stack
    return stack + route
}

/** Pops top route from [stack], returning `null` when popping should close Settings. */
internal fun popSettingsRoute(stack: List<SettingsRoute>): List<SettingsRoute>? =
    if (stack.size <= 1) null else stack.dropLast(1)
