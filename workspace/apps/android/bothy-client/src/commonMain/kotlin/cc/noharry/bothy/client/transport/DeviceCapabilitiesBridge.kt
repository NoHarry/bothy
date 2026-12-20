package cc.noharry.bothy.client.transport

/** Snapshot of host platform device capabilities and permissions. */
data class DeviceStatus(
    val platform: String = "unknown",
    val embeddedRuntime: Boolean = false,
    val androidUseSupported: Boolean = false,
    val deviceToolsSupported: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val notificationListenerEnabled: Boolean = false,
    val calendarPermissionGranted: Boolean = false,
    val notificationPermissionGranted: Boolean = false,
    val androidApiLevel: Int? = null,
    val androidUseEnabled: Boolean? = null,
) {
    val isAndroid: Boolean get() = platform.equals("android", ignoreCase = true)
    val isIos: Boolean get() = platform.equals("ios", ignoreCase = true)
    val isDesktop: Boolean get() = platform.equals("desktop", ignoreCase = true) ||
        platform.equals("jvm", ignoreCase = true)

    companion object {
        /** Parses a raw platform map (such as `BothyIosMobileBridge.deviceStatus()`) into [DeviceStatus]. */
        fun fromMap(raw: Map<String, Any?>): DeviceStatus = DeviceStatus(
            platform = raw["platform"]?.toString() ?: "unknown",
            embeddedRuntime = raw["embeddedRuntime"] == true,
            androidUseSupported = raw["androidUseSupported"] == true,
            deviceToolsSupported = raw["deviceToolsSupported"] == true,
            accessibilityEnabled = raw["accessibilityEnabled"] == true,
            accessibilityConnected = raw["accessibilityConnected"] == true,
            notificationListenerEnabled = raw["notificationListenerEnabled"] == true,
            calendarPermissionGranted = raw["calendarPermissionGranted"] == true,
            notificationPermissionGranted = raw["notificationPermissionGranted"] == true,
            androidApiLevel = (raw["androidApiLevel"] as? Number)?.toInt(),
            androidUseEnabled = raw["androidUseEnabled"] as? Boolean,
        )
    }
}

/** Raised when a native device settings intent or permission request fails at the platform layer. */
class DeviceBridgeException(
    val code: String,
    override val message: String,
) : Exception(message.trim().ifEmpty { "Device action failed ($code)." })

/**
 * Pure-KMP bridge interface for querying host device capabilities and triggering OS-level
 * permission prompts / system settings screens (implemented on Android by `:bothy-mobile-android`).
 */
interface DeviceCapabilitiesBridge {
    suspend fun getDeviceStatus(): DeviceStatus
    suspend fun openAccessibilitySettings(): Boolean
    suspend fun openNotificationListenerSettings(): Boolean
    suspend fun requestCalendarPermissions(): Boolean
    suspend fun requestNotificationPermission(): Boolean
}

/** Default no-op [DeviceCapabilitiesBridge] used on iOS, Desktop, and tests. */
class NoOpDeviceCapabilitiesBridge(
    private val defaultStatus: DeviceStatus = DeviceStatus(),
) : DeviceCapabilitiesBridge {
    override suspend fun getDeviceStatus(): DeviceStatus = defaultStatus
    override suspend fun openAccessibilitySettings(): Boolean = false
    override suspend fun openNotificationListenerSettings(): Boolean = false
    override suspend fun requestCalendarPermissions(): Boolean = false
    override suspend fun requestNotificationPermission(): Boolean = false
}
