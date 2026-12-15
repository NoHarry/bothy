package cc.noharry.bothy.mobile

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import cc.noharry.bothy.mobile.server.BothyMobileServer
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MobileDeviceChannelTest {
    @Test
    fun rejectsConcurrentPermissionRequestsAcrossTypes() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        val requested = mutableListOf<Pair<Int, List<String>>>()
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            permissionRequester = { _, perms, code -> requested += code to perms.toList() },
        )

        val first = RecordingResult()
        val second = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_CALENDAR, null), first)
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_NOTIFICATION, null), second)

        assertEquals(1, requested.size)
        assertEquals(MobileDeviceChannel.REQUEST_CODE_CALENDAR, requested.single().first)
        assertEquals(MobileDeviceChannel.ERROR_IN_PROGRESS, second.errorCode)
        assertFalse(first.completed)

        // Unknown request code must not consume the active slot.
        assertFalse(channel.onRequestPermissionsResult(9999, emptyArray(), IntArray(0)))
        assertFalse(first.completed)

        shadowOf(activity.application).grantPermissions(
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
        )
        assertTrue(
            channel.onRequestPermissionsResult(
                MobileDeviceChannel.REQUEST_CODE_CALENDAR,
                arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                intArrayOf(PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_GRANTED),
            ),
        )
        assertEquals(true, first.successValue)
    }

    @Test
    fun emptyGrantResultsOrPartialCalendarGrantResolvesFalseFromVerifiedStatus() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            permissionRequester = { _, _, _ -> },
        )

        // Empty grantResults (user dismissed dialog) -> verified status is false.
        val cancelled = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_CALENDAR, null), cancelled)
        assertTrue(channel.onRequestPermissionsResult(MobileDeviceChannel.REQUEST_CODE_CALENDAR, emptyArray(), IntArray(0)))
        assertEquals(false, cancelled.successValue)

        // Partial grant (READ only, missing WRITE) -> verified status must still be false!
        val partial = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_CALENDAR, null), partial)
        shadowOf(activity.application).grantPermissions(Manifest.permission.READ_CALENDAR)
        assertTrue(
            channel.onRequestPermissionsResult(
                MobileDeviceChannel.REQUEST_CODE_CALENDAR,
                arrayOf(Manifest.permission.READ_CALENDAR),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            ),
        )
        assertEquals(false, partial.successValue)
    }

    @Test
    fun rejectsDestroyedOrFinishingActivityBeforePromptOrSettings() {
        val controller = Robolectric.buildActivity(Activity::class.java).create().resume()
        val activity = controller.get()
        controller.pause().stop().destroy()

        var requestedCount = 0
        var startedCount = 0
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            permissionRequester = { _, _, _ -> requestedCount++ },
            settingsStarter = { _, _ -> startedCount++ },
        )

        val calResult = RecordingResult()
        val notifResult = RecordingResult()
        val settingsResult = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_CALENDAR, null), calResult)
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_NOTIFICATION, null), notifResult)
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_OPEN_ACCESSIBILITY, null), settingsResult)

        assertEquals(MobileDeviceChannel.ERROR_ACTIVITY_UNAVAILABLE, calResult.errorCode)
        assertEquals(MobileDeviceChannel.ERROR_ACTIVITY_UNAVAILABLE, notifResult.errorCode)
        assertEquals(MobileDeviceChannel.ERROR_ACTIVITY_UNAVAILABLE, settingsResult.errorCode)
        assertEquals(0, requestedCount)
        assertEquals(0, startedCount)
    }

    @Test
    @Config(sdk = [32])
    fun api32NotificationPermissionImmediatelySucceedsWithoutPrompt() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        var promptCalls = 0
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            permissionRequester = { _, _, _ -> promptCalls++ },
        )

        val result = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_NOTIFICATION, null), result)
        assertEquals(true, result.successValue)
        assertEquals(0, promptCalls)
        assertTrue(BothyMobileServer.deviceCapabilityStatus(activity).notificationPermissionGranted)
    }

    @Test
    @Config(sdk = [34])
    fun api33PlusAndApi35NotificationPermissionPromptsAndVerifiesActualGrant() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        val prompts = mutableListOf<List<String>>()
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            sdkIntProvider = { 35 },
            permissionRequester = { _, perms, _ -> prompts += perms.toList() },
        )

        val result = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_NOTIFICATION, null), result)
        assertEquals(listOf(listOf(Manifest.permission.POST_NOTIFICATIONS)), prompts)

        shadowOf(activity.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(
            channel.onRequestPermissionsResult(
                MobileDeviceChannel.REQUEST_CODE_NOTIFICATION,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                intArrayOf(PackageManager.PERMISSION_GRANTED),
            ),
        )
        assertEquals(true, result.successValue)
    }

    @Test
    fun thrownRequestPermissionsClearsSlotAndReportsError() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        var shouldThrow = true
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            permissionRequester = { _, _, _ ->
                if (shouldThrow) throw IllegalStateException("permission dialog boom")
            },
        )

        val first = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_CALENDAR, null), first)
        assertEquals(MobileDeviceChannel.ERROR_REQUEST_FAILED, first.errorCode)

        // Slot must be cleared so a retry succeeds cleanly.
        shouldThrow = false
        val retry = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_REQUEST_CALENDAR, null), retry)
        assertFalse(retry.completed)
        channel.detach()
        assertEquals(MobileDeviceChannel.ERROR_DETACHED, retry.errorCode)
    }

    @Test
    fun openSettingsDelegatesToSettingsStarterWhenActivityIsUsable() {
        val activity = Robolectric.buildActivity(Activity::class.java).create().resume().get()
        val launched = mutableListOf<Intent>()
        val channel = MobileDeviceChannel(
            activity = activity,
            channel = null,
            settingsStarter = { _, intent -> launched += intent },
        )

        val result = RecordingResult()
        channel.onMethodCall(MethodCall(MobileDeviceChannel.METHOD_OPEN_NOTIFICATION_LISTENER, null), result)
        assertEquals(true, result.successValue)
        assertEquals(1, launched.size)
    }

    private class RecordingResult : MethodChannel.Result {
        var successValue: Any? = null
        var errorCode: String? = null
        var errorMessage: String? = null
        var notImplementedCalled = false
        var completed = false

        override fun success(result: Any?) {
            completed = true
            successValue = result
        }

        override fun error(errorCode: String, errorMessage: String?, errorDetails: Any?) {
            completed = true
            this.errorCode = errorCode
            this.errorMessage = errorMessage
        }

        override fun notImplemented() {
            completed = true
            notImplementedCalled = true
        }
    }
}
