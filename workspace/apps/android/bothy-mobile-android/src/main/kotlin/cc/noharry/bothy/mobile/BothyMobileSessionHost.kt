package cc.noharry.bothy.mobile

import android.content.Context
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.BothyTransportFactory
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.client.transport.BothyTransport
import cc.noharry.bothy.client.transport.DeviceBridgeException
import cc.noharry.bothy.client.transport.DeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.client.transport.InProcessJsonRpcTransport
import cc.noharry.bothy.client.transport.TcpLineTransport
import cc.noharry.bothy.mobile.server.BothyMobileServer
import cc.noharry.bothy.mobile.server.MobileDeviceStatus
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Process-scoped delegating [DeviceCapabilitiesBridge] attached to the currently active
 * [MainActivity] and detached on [MainActivity.onDestroy] so a retained [BothyStore] never
 * leaks a destroyed Activity instance across configuration changes.
 */
class RetainedAndroidDeviceCapabilitiesBridge(
    private val appContext: Context,
    private val fallbackStatusProvider: (Context) -> MobileDeviceStatus = BothyMobileServer::deviceCapabilityStatus,
) : DeviceCapabilitiesBridge {
    private val lock = Any()

    @Volatile
    private var current: AndroidDeviceCapabilitiesBridge? = null

    fun attach(bridge: AndroidDeviceCapabilitiesBridge) {
        synchronized(lock) { current = bridge }
    }

    fun detach(bridge: AndroidDeviceCapabilitiesBridge) {
        synchronized(lock) {
            if (current === bridge) current = null
        }
        bridge.detach()
    }

    internal fun currentAttachedForTest(): AndroidDeviceCapabilitiesBridge? = current

    override suspend fun getDeviceStatus(): DeviceStatus {
        current?.let { return it.getDeviceStatus() }
        val status = fallbackStatusProvider(appContext)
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

    override suspend fun openAccessibilitySettings(): Boolean =
        requireAttached().openAccessibilitySettings()

    override suspend fun openNotificationListenerSettings(): Boolean =
        requireAttached().openNotificationListenerSettings()

    override suspend fun requestCalendarPermissions(): Boolean =
        requireAttached().requestCalendarPermissions()

    override suspend fun requestNotificationPermission(): Boolean =
        requireAttached().requestNotificationPermission()

    private fun requireAttached(): AndroidDeviceCapabilitiesBridge = current
        ?: throw DeviceBridgeException(
            AndroidDeviceCapabilitiesBridge.ERROR_ACTIVITY_UNAVAILABLE,
            "No active Activity attached.",
        )
}

/**
 * Application-retained host owning the single [AppPreferences], [RetainedAndroidDeviceCapabilitiesBridge],
 * and [BothyStore] across Activity configuration changes without leaking Activity references.
 */
class BothyMobileSessionHost(
    appContext: Context,
    val appPreferences: AppPreferences = AppPreferences().apply { load() },
    val deviceBridge: RetainedAndroidDeviceCapabilitiesBridge = RetainedAndroidDeviceCapabilitiesBridge(appContext),
    transportFactory: BothyTransportFactory = { createAndroidTransport(appContext, appPreferences) },
    private val hostScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val connectTriggered = AtomicBoolean(false)
    private val startedActivities = AtomicInteger(0)

    val store: BothyStore = BothyStore(
        transportFactory = transportFactory,
        deviceBridge = deviceBridge,
        preferences = appPreferences,
    )

    fun attachActivity(bridge: AndroidDeviceCapabilitiesBridge) {
        deviceBridge.attach(bridge)
    }

    fun detachActivity(bridge: AndroidDeviceCapabilitiesBridge) {
        deviceBridge.detach(bridge)
    }

    fun ensureConnected() {
        if (connectTriggered.compareAndSet(false, true)) {
            hostScope.launch { store.connect() }
        }
    }

    fun onActivityStarted() {
        if (startedActivities.incrementAndGet() == 1) {
            hostScope.launch { store.setAppInFront(true) }
        }
    }

    fun onActivityStopped() {
        val remaining = startedActivities.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            startedActivities.set(0)
            hostScope.launch { store.setAppInFront(false) }
        }
    }

    fun dispose() {
        store.dispose()
        hostScope.cancel()
    }
}

internal fun createAndroidTransport(
    appContext: Context,
    preferences: AppPreferences,
): BothyTransport {
    val snapshot = preferences.current
    return if (snapshot.transportKind == TransportKind.TCP) {
        TcpLineTransport(host = snapshot.tcpHost, port = snapshot.tcpPort)
    } else {
        InProcessJsonRpcTransport.fromChannelFactory { BothyMobileServer.connect(appContext) }
    }
}
