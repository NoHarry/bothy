package cc.noharry.bothy.mobile.server

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import cc.noharry.agent.androiduse.AndroidUseAccessibility
import cc.noharry.agent.androiduse.appserver.loadAndroidUseEnabled
import cc.noharry.agent.appserver.AndroidAppServerHost
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.agent.device.DeviceMediaListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * Process-level facade for the standalone Bothy Mobile app server (KMP 1.0 `AndroidAppServerHost`).
 *
 * The Compose Multiplatform Android host (`:bothy-mobile-android`) imports only this package and talks
 * to the runtime exclusively through the JSON-RPC [MessageChannel] returned by [connect].
 */
object BothyMobileServer {
    private const val ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

    @Volatile
    private var installedApp: Application? = null

    @Volatile
    private var activeHost: AndroidAppServerHost? = null

    /**
     * Installs and starts the mobile [AndroidAppServerHost] once per [Application] instance.
     * Repeated calls for the same process are no-ops.
     */
    fun install(app: Application) {
        if (installedApp === app && activeHost != null) return
        synchronized(this) {
            if (installedApp === app && activeHost != null) return
            val host = installMobileHost(app)
            runBlocking(Dispatchers.Default) { host.start() }
            activeHost = host
            installedApp = app
        }
    }

    /** Opens a new in-process JSON-RPC [MessageChannel] to the server, starting it on first connect. */
    fun connect(context: Context): MessageChannel = ensureHost(context).openInProcessChannel()

    /** Starts the server without attaching a UI client; no-op when already running. */
    fun wakeUp(context: Context) {
        ensureHost(context)
    }

    /** Drains active turns and closes `.flog`/`.lock` descriptors when entering background. */
    fun prepareForBackground(timeoutMillis: Long = 5_000L): Boolean {
        val host = activeHost ?: return true
        return runBlocking(Dispatchers.Default) { host.prepareForBackground(timeoutMillis) }
    }

    /** Re-opens turn admission after returning to foreground. */
    fun resumeFromBackground() {
        activeHost?.resumeFromBackground()
    }

    /** Reads current accessibility, Android Use switch, notification-listener, and permission states. */
    fun deviceCapabilityStatus(context: Context): MobileDeviceStatus = MobileDeviceStatus(
        accessibilityEnabled = AndroidUseAccessibility.isEnabled(context),
        accessibilityConnected = AndroidUseAccessibility.isConnected(),
        notificationListenerEnabled = isNotificationListenerEnabled(context),
        calendarPermissionGranted = hasCalendarPermissions(context),
        notificationPermissionGranted = hasNotificationPermission(context),
        androidApiLevel = Build.VERSION.SDK_INT,
        androidUseEnabled = loadAndroidUseEnabled(context),
    )

    /** Returns an [Intent] opening Android Accessibility settings so the user can enable Android Use. */
    fun accessibilitySettingsIntent(): Intent = AndroidUseAccessibility.settingsIntent()

    /** Returns an [Intent] opening Android Notification Access settings for media session control. */
    fun notificationListenerSettingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Clears the process-level install latch for Robolectric tests after `AppServerTesting.reset()`. */
    internal fun resetForTests() {
        val previous = synchronized(this) {
            installedApp = null
            activeHost.also { activeHost = null }
        }
        if (previous != null) {
            runBlocking(Dispatchers.Default) { runCatching { previous.shutdown() } }
        }
    }

    private fun ensureHost(context: Context): AndroidAppServerHost {
        activeHost?.let { return it }
        val app = context.applicationContext as? Application
            ?: error("BothyMobileServer requires an Application context.")
        install(app)
        return checkNotNull(activeHost) { "BothyMobileServer host failed to initialize." }
    }

    private fun isNotificationListenerEnabled(context: Context): Boolean {
        val listener = ComponentName(context, DeviceMediaListenerService::class.java)
        val enabled = Settings.Secure.getString(context.contentResolver, ENABLED_NOTIFICATION_LISTENERS).orEmpty()
        return enabled.split(':').any { entry ->
            entry.isNotBlank() && ComponentName.unflattenFromString(entry.trim()) == listener
        }
    }

    private fun hasCalendarPermissions(context: Context): Boolean =
        hasPermission(context, Manifest.permission.READ_CALENDAR) &&
            hasPermission(context, Manifest.permission.WRITE_CALENDAR)

    private fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
