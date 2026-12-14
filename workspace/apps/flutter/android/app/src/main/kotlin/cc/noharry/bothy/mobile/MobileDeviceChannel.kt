package cc.noharry.bothy.mobile

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import cc.noharry.bothy.mobile.server.BothyMobileServer
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * Handles Android device capability queries, settings navigation, and runtime permission prompts
 * over the `cc.noharry.bothy.mobile/device` [MethodChannel].
 */
class MobileDeviceChannel(
    private val activity: Activity,
    messenger: BinaryMessenger,
) : MethodChannel.MethodCallHandler {
    private val channel = MethodChannel(messenger, CHANNEL_NAME)
    private var pendingCalendarResult: MethodChannel.Result? = null
    private var pendingNotificationResult: MethodChannel.Result? = null

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            METHOD_GET_DEVICE_STATUS -> result.success(buildDeviceStatusMap())
            METHOD_OPEN_ACCESSIBILITY -> openSettings(BothyMobileServer.accessibilitySettingsIntent(), result)
            METHOD_OPEN_NOTIFICATION_LISTENER -> openSettings(BothyMobileServer.notificationListenerSettingsIntent(), result)
            METHOD_REQUEST_CALENDAR -> requestCalendarPermissions(result)
            METHOD_REQUEST_NOTIFICATION -> requestNotificationPermission(result)
            else -> result.notImplemented()
        }
    }

    /** Forwards [Activity.onRequestPermissionsResult] to pending Flutter permission requests. */
    fun onRequestPermissionsResult(
        requestCode: Int,
        grantResults: IntArray,
    ): Boolean {
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        return when (requestCode) {
            REQUEST_CODE_CALENDAR -> {
                pendingCalendarResult?.success(granted)
                pendingCalendarResult = null
                true
            }
            REQUEST_CODE_NOTIFICATION -> {
                pendingNotificationResult?.success(granted)
                pendingNotificationResult = null
                true
            }
            else -> false
        }
    }

    /** Detaches the method handler and settles any pending permission callbacks cleanly. */
    fun detach() {
        channel.setMethodCallHandler(null)
        pendingCalendarResult?.error(ERROR_DETACHED, "Activity detached before permission result.", null)
        pendingCalendarResult = null
        pendingNotificationResult?.error(ERROR_DETACHED, "Activity detached before permission result.", null)
        pendingNotificationResult = null
    }

    private fun buildDeviceStatusMap(): Map<String, Any> {
        val status = BothyMobileServer.deviceCapabilityStatus(activity)
        return mapOf(
            "platform" to "android",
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
        try {
            activity.startActivity(intent)
            result.success(true)
        } catch (error: ActivityNotFoundException) {
            result.error(ERROR_SETTINGS_UNAVAILABLE, error.message ?: "Settings activity unavailable.", null)
        }
    }

    private fun requestCalendarPermissions(result: MethodChannel.Result) {
        if (BothyMobileServer.deviceCapabilityStatus(activity).calendarPermissionGranted) {
            result.success(true)
            return
        }
        if (pendingCalendarResult != null) {
            result.error(ERROR_IN_PROGRESS, "Calendar permission request already in progress.", null)
            return
        }
        pendingCalendarResult = result
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
            REQUEST_CODE_CALENDAR,
        )
    }

    private fun requestNotificationPermission(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            BothyMobileServer.deviceCapabilityStatus(activity).notificationPermissionGranted
        ) {
            result.success(true)
            return
        }
        if (pendingNotificationResult != null) {
            result.error(ERROR_IN_PROGRESS, "Notification permission request already in progress.", null)
            return
        }
        pendingNotificationResult = result
        ActivityCompat.requestPermissions(
            activity,
            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            REQUEST_CODE_NOTIFICATION,
        )
    }

    companion object {
        const val CHANNEL_NAME = "cc.noharry.bothy.mobile/device"
        private const val METHOD_GET_DEVICE_STATUS = "getDeviceStatus"
        private const val METHOD_OPEN_ACCESSIBILITY = "openAccessibilitySettings"
        private const val METHOD_OPEN_NOTIFICATION_LISTENER = "openNotificationListenerSettings"
        private const val METHOD_REQUEST_CALENDAR = "requestCalendarPermissions"
        private const val METHOD_REQUEST_NOTIFICATION = "requestNotificationPermission"
        private const val REQUEST_CODE_CALENDAR = 4101
        private const val REQUEST_CODE_NOTIFICATION = 4102
        private const val ERROR_DETACHED = "DETACHED"
        private const val ERROR_IN_PROGRESS = "PERMISSION_IN_PROGRESS"
        private const val ERROR_SETTINGS_UNAVAILABLE = "SETTINGS_UNAVAILABLE"
    }
}
