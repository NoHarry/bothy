package cc.noharry.bothy.mobile

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import cc.noharry.bothy.client.transport.DeviceBridgeException
import cc.noharry.bothy.client.transport.DeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.mobile.server.BothyMobileServer
import cc.noharry.bothy.mobile.server.MobileDeviceStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-Kotlin Android [DeviceCapabilitiesBridge] replacing Flutter's `MobileDeviceChannel`.
 *
 * Must be constructed during [ComponentActivity.onCreate] so [ActivityResultLauncher] instances
 * are registered before `STARTED`. Handles calendar and notification runtime permissions via
 * `ActivityResultContracts`, plus Android Accessibility and Notification Listener settings intents.
 */
class AndroidDeviceCapabilitiesBridge internal constructor(
    private val activity: ComponentActivity,
    private val statusProvider: (Context) -> MobileDeviceStatus = BothyMobileServer::deviceCapabilityStatus,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val settingsStarter: (ComponentActivity, Intent) -> Unit = { target, intent -> target.startActivity(intent) },
    calendarLauncherFactory: ((Map<String, Boolean>) -> Unit) -> ActivityResultLauncher<Array<String>>,
    notificationLauncherFactory: ((Boolean) -> Unit) -> ActivityResultLauncher<String>,
) : DeviceCapabilitiesBridge {
    private val requestMutex = Mutex()

    @Volatile
    private var pendingCalendar: CompletableDeferred<Boolean>? = null

    @Volatile
    private var pendingNotification: CompletableDeferred<Boolean>? = null

    private val calendarLauncher: ActivityResultLauncher<Array<String>> =
        calendarLauncherFactory { onCalendarPermissionResult() }

    private val notificationLauncher: ActivityResultLauncher<String> =
        notificationLauncherFactory { onNotificationPermissionResult() }

    constructor(activity: ComponentActivity) : this(
        activity = activity,
        calendarLauncherFactory = { callback ->
            activity.registerForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions(),
                callback,
            )
        },
        notificationLauncherFactory = { callback ->
            activity.registerForActivityResult(
                ActivityResultContracts.RequestPermission(),
                callback,
            )
        },
    )

    /** Synchronously reads current accessibility, notification-listener, calendar, and notification grant states. */
    fun currentDeviceStatus(): DeviceStatus {
        val status = statusProvider(activity)
        return DeviceStatus(
            platform = "android",
            embeddedRuntime = true,
            androidUseSupported = true,
            deviceToolsSupported = true,
            accessibilityEnabled = status.accessibilityEnabled,
            accessibilityConnected = status.accessibilityConnected,
            notificationListenerEnabled = status.notificationListenerEnabled,
            calendarPermissionGranted = status.calendarPermissionGranted,
            notificationPermissionGranted = status.notificationPermissionGranted,
            androidApiLevel = status.androidApiLevel,
            androidUseEnabled = status.androidUseEnabled,
        )
    }

    override suspend fun getDeviceStatus(): DeviceStatus = currentDeviceStatus()

    /** Launches Android Accessibility settings so the user can enable Android Use. */
    override suspend fun openAccessibilitySettings(): Boolean =
        openSettings(BothyMobileServer.accessibilitySettingsIntent())

    /** Launches Android Notification Access settings for media session control. */
    override suspend fun openNotificationListenerSettings(): Boolean =
        openSettings(BothyMobileServer.notificationListenerSettingsIntent())

    /** Requests `READ_CALENDAR` and `WRITE_CALENDAR` permissions and returns verified grant state. */
    override suspend fun requestCalendarPermissions(): Boolean = requestMutex.withLock {
        if (!isActivityUsable()) {
            throw DeviceBridgeException(ERROR_ACTIVITY_UNAVAILABLE, "Activity is finishing or destroyed.")
        }
        if (statusProvider(activity).calendarPermissionGranted) return@withLock true
        val deferred = CompletableDeferred<Boolean>()
        pendingCalendar = deferred
        try {
            calendarLauncher.launch(CALENDAR_PERMISSIONS)
            deferred.await()
        } catch (cancelled: CancellationException) {
            if (pendingCalendar === deferred) pendingCalendar = null
            throw cancelled
        } catch (error: Throwable) {
            if (pendingCalendar === deferred) pendingCalendar = null
            throw DeviceBridgeException(ERROR_REQUEST_FAILED, error.message ?: "Failed to launch calendar permission prompt.")
        }
    }

    /** Requests `POST_NOTIFICATIONS` on Android 13+ (returns true immediately below API 33). */
    override suspend fun requestNotificationPermission(): Boolean = requestMutex.withLock {
        if (!isActivityUsable()) {
            throw DeviceBridgeException(ERROR_ACTIVITY_UNAVAILABLE, "Activity is finishing or destroyed.")
        }
        if (sdkIntProvider() < Build.VERSION_CODES.TIRAMISU) return@withLock true
        if (statusProvider(activity).notificationPermissionGranted) return@withLock true
        val deferred = CompletableDeferred<Boolean>()
        pendingNotification = deferred
        try {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            deferred.await()
        } catch (cancelled: CancellationException) {
            if (pendingNotification === deferred) pendingNotification = null
            throw cancelled
        } catch (error: Throwable) {
            if (pendingNotification === deferred) pendingNotification = null
            throw DeviceBridgeException(ERROR_REQUEST_FAILED, error.message ?: "Failed to launch notification permission prompt.")
        }
    }

    /** Completes any pending permission request as false when the host activity is destroyed. */
    fun detach() {
        pendingCalendar?.complete(false)
        pendingCalendar = null
        pendingNotification?.complete(false)
        pendingNotification = null
    }

    private fun onCalendarPermissionResult() {
        val deferred = pendingCalendar ?: return
        pendingCalendar = null
        deferred.complete(statusProvider(activity).calendarPermissionGranted)
    }

    private fun onNotificationPermissionResult() {
        val deferred = pendingNotification ?: return
        pendingNotification = null
        val granted = sdkIntProvider() < Build.VERSION_CODES.TIRAMISU ||
            statusProvider(activity).notificationPermissionGranted
        deferred.complete(granted)
    }

    private fun openSettings(intent: Intent): Boolean {
        if (!isActivityUsable()) {
            throw DeviceBridgeException(ERROR_ACTIVITY_UNAVAILABLE, "Activity is finishing or destroyed.")
        }
        return try {
            settingsStarter(activity, intent)
            true
        } catch (error: ActivityNotFoundException) {
            throw DeviceBridgeException(ERROR_SETTINGS_UNAVAILABLE, error.message ?: "Settings activity unavailable.")
        } catch (error: SecurityException) {
            throw DeviceBridgeException(ERROR_SETTINGS_UNAVAILABLE, error.message ?: "Settings activity denied.")
        }
    }

    private fun isActivityUsable(): Boolean = !activity.isFinishing && !activity.isDestroyed

    companion object {
        val CALENDAR_PERMISSIONS: Array<String> = arrayOf(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        )
        internal const val ERROR_ACTIVITY_UNAVAILABLE = "ACTIVITY_UNAVAILABLE"
        internal const val ERROR_REQUEST_FAILED = "PERMISSION_REQUEST_FAILED"
        internal const val ERROR_SETTINGS_UNAVAILABLE = "SETTINGS_UNAVAILABLE"
    }
}
