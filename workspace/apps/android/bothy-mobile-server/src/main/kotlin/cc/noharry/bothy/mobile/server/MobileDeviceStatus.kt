package cc.noharry.bothy.mobile.server

/**
 * Snapshot of Android device capabilities and runtime permissions used by Bothy Mobile's
 * screen-automation (`agent-kit` `AndroidUsePlugin`) and device-tool (`agent-device-capabilities`) plugins.
 */
data class MobileDeviceStatus(
    val accessibilityEnabled: Boolean,
    val accessibilityConnected: Boolean,
    val notificationListenerEnabled: Boolean,
    val calendarPermissionGranted: Boolean,
    val notificationPermissionGranted: Boolean,
    val androidApiLevel: Int,
    val androidUseEnabled: Boolean = true,
)
