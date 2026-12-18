package cc.noharry.bothy.mobile

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import androidx.annotation.UiThread
import androidx.core.app.ActivityCompat
import cc.noharry.bothy.mobile.server.BothyMobileServer
import cc.noharry.bothy.mobile.server.MobileDeviceStatus
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Handles Android device capability queries, settings navigation, and serialized runtime permission
 * prompts over the `cc.noharry.bothy.mobile/device` [MethodChannel].
 */
class MobileDeviceChannel internal constructor(
    private val activity: Activity,
    private val channel: MethodChannel?,
    private val statusProvider: (Activity) -> MobileDeviceStatus = BothyMobileServer::deviceCapabilityStatus,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val permissionRequester: (Activity, Array<String>, Int) -> Unit = ActivityCompat::requestPermissions,
    private val settingsStarter: (Activity, Intent) -> Unit = { target, intent -> target.startActivity(intent) },
) : MethodChannel.MethodCallHandler {
    @UiThread
    constructor(
        activity: Activity,
        messenger: BinaryMessenger,
    ) : this(
        activity = activity,
        channel = MethodChannel(messenger, CHANNEL_NAME),
    )

    private var pendingRequest: PendingPermissionRequest? = null

    init {
        channel?.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            METHOD_GET_DEVICE_STATUS -> result.success(buildDeviceStatusMap())
            METHOD_OPEN_ACCESSIBILITY -> openSettings(BothyMobileServer.accessibilitySettingsIntent(), result)
            METHOD_OPEN_NOTIFICATION_LISTENER -> openSettings(BothyMobileServer.notificationListenerSettingsIntent(), result)
            METHOD_REQUEST_CALENDAR -> requestPermission(PermissionKind.CALENDAR, result)
            METHOD_REQUEST_NOTIFICATION -> requestPermission(PermissionKind.NOTIFICATION, result)
            else -> result.notImplemented()
        }
    }

    /**
     * Forwards [Activity.onRequestPermissionsResult] to the single active Flutter permission request
     * and re-reads verified grant state from [BothyMobileServer.deviceCapabilityStatus].
     */
    fun onRequestPermissionsResult(
        requestCode: Int,
        @Suppress("UNUSED_PARAMETER") permissions: Array<out String>,
        @Suppress("UNUSED_PARAMETER") grantResults: IntArray,
    ): Boolean {
        val pending = pendingRequest ?: return false
        if (pending.requestCode != requestCode) return false
        pendingRequest = null
        val granted = isPermissionGranted(pending.kind)
        pending.result.success(granted)
        return true
    }

    /** Detaches the method handler and settles any pending permission callback cleanly. */
    @UiThread
    fun detach() {
        channel?.setMethodCallHandler(null)
        val pending = pendingRequest
        pendingRequest = null
        pending?.result?.error(ERROR_DETACHED, "Activity detached before permission result.", null)
    }

    private fun buildDeviceStatusMap(): Map<String, Any> {
        val status = statusProvider(activity)
        return mapOf(
            "platform" to "android",
            "embeddedRuntime" to true,
            "androidUseSupported" to true,
            "deviceToolsSupported" to true,
            "accessibilityEnabled" to status.accessibilityEnabled,
            "accessibilityConnected" to status.accessibilityConnected,
            "notificationListenerEnabled" to status.notificationListenerEnabled,
            "calendarPermissionGranted" to status.calendarPermissionGranted,
            "notificationPermissionGranted" to status.notificationPermissionGranted,
            "androidApiLevel" to status.androidApiLevel,
        )
    }

    private fun openSettings(intent: Intent, result: MethodChannel.Result) {
        if (!isActivityUsable()) {
            result.error(ERROR_ACTIVITY_UNAVAILABLE, "Activity is finishing or destroyed.", null)
            return
        }
        try {
            settingsStarter(activity, intent)
            result.success(true)
        } catch (error: ActivityNotFoundException) {
            result.error(ERROR_SETTINGS_UNAVAILABLE, error.message ?: "Settings activity unavailable.", null)
        } catch (error: SecurityException) {
            result.error(ERROR_SETTINGS_UNAVAILABLE, error.message ?: "Settings activity denied.", null)
        }
    }

    private fun requestPermission(kind: PermissionKind, result: MethodChannel.Result) {
        if (!isActivityUsable()) {
            result.error(ERROR_ACTIVITY_UNAVAILABLE, "Activity is finishing or destroyed.", null)
            return
        }
        if (pendingRequest != null) {
            result.error(ERROR_IN_PROGRESS, "A permission request is already in progress.", null)
            return
        }
        if (isPermissionGranted(kind)) {
            result.success(true)
            return
        }
        val requestCode = kind.requestCode
        pendingRequest = PendingPermissionRequest(requestCode = requestCode, kind = kind, result = result)
        try {
            permissionRequester(activity, kind.permissions, requestCode)
        } catch (error: Throwable) {
            if (pendingRequest?.requestCode == requestCode) {
                pendingRequest = null
            }
            result.error(ERROR_REQUEST_FAILED, error.message ?: "Failed to launch permission prompt.", null)
        }
    }

    private fun isActivityUsable(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun isPermissionGranted(kind: PermissionKind): Boolean {
        val status = statusProvider(activity)
        return when (kind) {
            PermissionKind.CALENDAR -> status.calendarPermissionGranted
            PermissionKind.NOTIFICATION ->
                sdkIntProvider() < Build.VERSION_CODES.TIRAMISU || status.notificationPermissionGranted
        }
    }

    internal enum class PermissionKind(
        val requestCode: Int,
        val permissions: Array<String>,
    ) {
        CALENDAR(
            requestCode = REQUEST_CODE_CALENDAR,
            permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
        ),
        NOTIFICATION(
            requestCode = REQUEST_CODE_NOTIFICATION,
            permissions = arrayOf(Manifest.permission.POST_NOTIFICATIONS),
        ),
    }

    private data class PendingPermissionRequest(
        val requestCode: Int,
        val kind: PermissionKind,
        val result: MethodChannel.Result,
    )

    companion object {
        const val CHANNEL_NAME = "cc.noharry.bothy.mobile/device"
        internal const val METHOD_GET_DEVICE_STATUS = "getDeviceStatus"
        internal const val METHOD_OPEN_ACCESSIBILITY = "openAccessibilitySettings"
        internal const val METHOD_OPEN_NOTIFICATION_LISTENER = "openNotificationListenerSettings"
        internal const val METHOD_REQUEST_CALENDAR = "requestCalendarPermissions"
        internal const val METHOD_REQUEST_NOTIFICATION = "requestNotificationPermission"
        internal const val REQUEST_CODE_CALENDAR = 4101
        internal const val REQUEST_CODE_NOTIFICATION = 4102
        internal const val ERROR_DETACHED = "DETACHED"
        internal const val ERROR_IN_PROGRESS = "PERMISSION_IN_PROGRESS"
        internal const val ERROR_ACTIVITY_UNAVAILABLE = "ACTIVITY_UNAVAILABLE"
        internal const val ERROR_REQUEST_FAILED = "PERMISSION_REQUEST_FAILED"
        internal const val ERROR_SETTINGS_UNAVAILABLE = "SETTINGS_UNAVAILABLE"
    }
}
