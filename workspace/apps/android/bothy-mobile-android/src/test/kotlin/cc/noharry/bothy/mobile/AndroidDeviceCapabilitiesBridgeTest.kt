package cc.noharry.bothy.mobile

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import cc.noharry.bothy.client.transport.DeviceBridgeException
import cc.noharry.bothy.mobile.server.MobileDeviceStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AndroidDeviceCapabilitiesBridgeTest {
    @Test
    fun getDeviceStatusMapsMobileServerSnapshot() = runTest {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val bridge = createBridge(
            activity = activity,
            status = MobileDeviceStatus(
                accessibilityEnabled = true,
                accessibilityConnected = false,
                notificationListenerEnabled = true,
                calendarPermissionGranted = true,
                notificationPermissionGranted = false,
                androidApiLevel = 34,
                androidUseEnabled = false,
            ),
        )

        val status = bridge.getDeviceStatus()
        assertEquals("android", status.platform)
        assertTrue(status.embeddedRuntime)
        assertTrue(status.androidUseSupported)
        assertTrue(status.deviceToolsSupported)
        assertTrue(status.accessibilityEnabled)
        assertFalse(status.accessibilityConnected)
        assertTrue(status.notificationListenerEnabled)
        assertTrue(status.calendarPermissionGranted)
        assertFalse(status.notificationPermissionGranted)
        assertEquals(34, status.androidApiLevel)
        assertEquals(false, status.androidUseEnabled)
    }

    @Test
    fun openSettingsLaunchesIntentsAndWrapsFailures() = runTest {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val started = mutableListOf<Intent>()
        val bridge = createBridge(
            activity = activity,
            settingsStarter = { _, intent -> started += intent },
        )

        assertTrue(bridge.openAccessibilitySettings())
        assertTrue(bridge.openNotificationListenerSettings())
        assertEquals(2, started.size)
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, started[0].action)
        assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, started[1].action)

        val failingBridge = createBridge(
            activity = activity,
            settingsStarter = { _, _ -> throw ActivityNotFoundException("missing") },
        )
        val failure = runCatching { failingBridge.openAccessibilitySettings() }.exceptionOrNull()
        assertTrue(failure is DeviceBridgeException)
        assertEquals(AndroidDeviceCapabilitiesBridge.ERROR_SETTINGS_UNAVAILABLE, (failure as DeviceBridgeException).code)
    }

    @Test
    fun requestCalendarPermissionsVerifiesGrantFromStatusProvider() = runTest {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        var calendarGranted = false
        var calendarCallback: ((Map<String, Boolean>) -> Unit)? = null
        var launchedPermissions: Array<String>? = null

        val bridge = AndroidDeviceCapabilitiesBridge(
            activity = activity,
            statusProvider = {
                MobileDeviceStatus(
                    accessibilityEnabled = false,
                    accessibilityConnected = false,
                    notificationListenerEnabled = false,
                    calendarPermissionGranted = calendarGranted,
                    notificationPermissionGranted = false,
                    androidApiLevel = 34,
                )
            },
            sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            settingsStarter = { _, _ -> },
            calendarLauncherFactory = { cb ->
                calendarCallback = cb
                FakeLauncher(ActivityResultContracts.RequestMultiplePermissions()) { input ->
                    launchedPermissions = input
                }
            },
            notificationLauncherFactory = { _ ->
                FakeLauncher(ActivityResultContracts.RequestPermission()) {}
            },
        )

        val pending = async { bridge.requestCalendarPermissions() }
        testScheduler.runCurrent()
        assertArrayEquals(AndroidDeviceCapabilitiesBridge.CALENDAR_PERMISSIONS, launchedPermissions)

        calendarGranted = true
        calendarCallback?.invoke(
            mapOf(
                Manifest.permission.READ_CALENDAR to true,
                Manifest.permission.WRITE_CALENDAR to true,
            ),
        )
        assertTrue(pending.await())
    }

    @Test
    fun requestNotificationPermissionAutoGrantsBelowAndroid13AndCompletesFalseOnDetach() = runTest {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        val preTiramisu = createBridge(activity = activity, sdkInt = Build.VERSION_CODES.S_V2)
        assertTrue(preTiramisu.requestNotificationPermission())

        var launchedPermission: String? = null
        val tiramisuBridge = AndroidDeviceCapabilitiesBridge(
            activity = activity,
            statusProvider = { defaultStatus() },
            sdkIntProvider = { Build.VERSION_CODES.TIRAMISU },
            settingsStarter = { _, _ -> },
            calendarLauncherFactory = { FakeLauncher(ActivityResultContracts.RequestMultiplePermissions()) {} },
            notificationLauncherFactory = {
                FakeLauncher(ActivityResultContracts.RequestPermission()) { input ->
                    launchedPermission = input
                }
            },
        )
        val pending = async { tiramisuBridge.requestNotificationPermission() }
        testScheduler.runCurrent()
        assertEquals(Manifest.permission.POST_NOTIFICATIONS, launchedPermission)
        tiramisuBridge.detach()
        assertFalse(pending.await())
    }

    private fun createBridge(
        activity: ComponentActivity,
        status: MobileDeviceStatus = defaultStatus(),
        sdkInt: Int = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        settingsStarter: (ComponentActivity, Intent) -> Unit = { _, _ -> },
    ): AndroidDeviceCapabilitiesBridge = AndroidDeviceCapabilitiesBridge(
        activity = activity,
        statusProvider = { status },
        sdkIntProvider = { sdkInt },
        settingsStarter = settingsStarter,
        calendarLauncherFactory = { FakeLauncher(ActivityResultContracts.RequestMultiplePermissions()) {} },
        notificationLauncherFactory = { FakeLauncher(ActivityResultContracts.RequestPermission()) {} },
    )

    private fun defaultStatus() = MobileDeviceStatus(
        accessibilityEnabled = false,
        accessibilityConnected = false,
        notificationListenerEnabled = false,
        calendarPermissionGranted = false,
        notificationPermissionGranted = false,
        androidApiLevel = 34,
    )

    private class FakeLauncher<I, O>(
        private val contractInstance: ActivityResultContract<I, O>,
        private val onLaunch: (I) -> Unit,
    ) : ActivityResultLauncher<I>() {
        override val contract: ActivityResultContract<I, O> get() = contractInstance
        override fun launch(input: I, options: ActivityOptionsCompat?) {
            onLaunch(input)
        }

        override fun unregister() {}
    }
}
