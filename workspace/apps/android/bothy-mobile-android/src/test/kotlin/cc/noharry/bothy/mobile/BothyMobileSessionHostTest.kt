package cc.noharry.bothy.mobile

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.InMemoryPreferencesStorage
import cc.noharry.bothy.client.transport.DeviceBridgeException
import cc.noharry.bothy.mobile.server.MobileDeviceStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BothyMobileSessionHostTest {
    @Test
    fun rotationRetainsSingleStoreAndReattachesBridgeWithoutLeak() = runTest {
        val (host, retainedBridge) = createTestHost()
        try {
            val storeBeforeRotation = host.store
            val firstStarted = mutableListOf<Intent>()
            val secondStarted = mutableListOf<Intent>()
            val firstBridge = createBridge(firstStarted)
            val secondBridge = createBridge(secondStarted)

            host.attachActivity(firstBridge)
            assertSame(firstBridge, retainedBridge.currentAttachedForTest())

            // Simulate rotation: new Activity attaches before old Activity finishes onDestroy.
            host.attachActivity(secondBridge)
            host.detachActivity(firstBridge)

            assertSame("Store must be retained across rotation", storeBeforeRotation, host.store)
            assertSame("Detaching old bridge must not clear new bridge", secondBridge, retainedBridge.currentAttachedForTest())
            assertTrue(retainedBridge.openAccessibilitySettings())
            assertTrue(firstStarted.isEmpty())
            assertEquals(listOf(Settings.ACTION_ACCESSIBILITY_SETTINGS), secondStarted.map { it.action })
        } finally {
            host.dispose()
        }
    }

    @Test
    fun detachedBridgeFallsBackToAppContextStatusAndRejectsActivityPrompts() = runTest {
        val (host, retainedBridge) = createTestHost()
        try {
            val bridge = createBridge(mutableListOf())
            host.attachActivity(bridge)
            host.detachActivity(bridge)

            assertNull("Detaching active bridge releases Activity reference", retainedBridge.currentAttachedForTest())
            val detachedStatus = retainedBridge.getDeviceStatus()
            assertEquals("android", detachedStatus.platform)
            assertEquals(false, detachedStatus.androidUseEnabled)

            val failure = runCatching { retainedBridge.openAccessibilitySettings() }.exceptionOrNull()
            assertTrue(failure is DeviceBridgeException)
            assertEquals(
                AndroidDeviceCapabilitiesBridge.ERROR_ACTIVITY_UNAVAILABLE,
                (failure as DeviceBridgeException).code,
            )
        } finally {
            host.dispose()
        }
    }

    private fun createTestHost(): Pair<BothyMobileSessionHost, RetainedAndroidDeviceCapabilitiesBridge> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fallbackStatus = MobileDeviceStatus(
            accessibilityEnabled = false,
            accessibilityConnected = false,
            notificationListenerEnabled = false,
            calendarPermissionGranted = false,
            notificationPermissionGranted = false,
            androidApiLevel = 34,
            androidUseEnabled = false,
        )
        val retainedBridge = RetainedAndroidDeviceCapabilitiesBridge(
            appContext = context,
            fallbackStatusProvider = { fallbackStatus },
        )
        val host = BothyMobileSessionHost(
            appContext = context,
            appPreferences = AppPreferences(InMemoryPreferencesStorage()),
            deviceBridge = retainedBridge,
        )
        return host to retainedBridge
    }

    private fun createBridge(started: MutableList<Intent>): AndroidDeviceCapabilitiesBridge {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).create().get()
        return AndroidDeviceCapabilitiesBridge(
            activity = activity,
            statusProvider = {
                MobileDeviceStatus(
                    accessibilityEnabled = true,
                    accessibilityConnected = true,
                    notificationListenerEnabled = false,
                    calendarPermissionGranted = true,
                    notificationPermissionGranted = true,
                    androidApiLevel = 34,
                )
            },
            sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE },
            settingsStarter = { _, intent -> started += intent },
            calendarLauncherFactory = { NoOpLauncher(ActivityResultContracts.RequestMultiplePermissions()) },
            notificationLauncherFactory = { NoOpLauncher(ActivityResultContracts.RequestPermission()) },
        )
    }

    private class NoOpLauncher<I, O>(
        private val contractInstance: ActivityResultContract<I, O>,
    ) : ActivityResultLauncher<I>() {
        override val contract: ActivityResultContract<I, O> get() = contractInstance
        override fun launch(input: I, options: ActivityOptionsCompat?) {}
        override fun unregister() {}
    }
}
