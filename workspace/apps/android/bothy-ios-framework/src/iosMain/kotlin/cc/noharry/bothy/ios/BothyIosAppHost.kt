package cc.noharry.bothy.ios

import cc.noharry.bothy.client.protocol.BothyClient
import cc.noharry.bothy.client.protocol.ClientInitPolicy
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.transport.InProcessJsonRpcTransport
import cc.noharry.bothy.mobile.core.ios.BothyIosMobileBridge
import cc.noharry.bothy.ui.MainViewController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.UIKit.UIViewController

/**
 * Narrow Swift-facing iOS host facade assembling `:bothy-ui`, `:bothy-client`, and `:bothy-mobile-core`
 * without exporting raw runtime, server, or client internals into the `BothyMobileUi` Swift ABI.
 */
class BothyIosAppHost(
    profileRoot: String,
    keychainService: String = DEFAULT_KEYCHAIN_SERVICE,
    keychainAccessGroup: String? = null,
    allowKeychainFallback: Boolean = false,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bridge = BothyIosMobileBridge(
        profileRoot = profileRoot,
        keychainService = keychainService,
        keychainAccessGroup = keychainAccessGroup,
        allowKeychainFallback = allowKeychainFallback,
    )
    private val preferences = AppPreferences().apply { load() }
    private val store = BothyStore(
        transportFactory = { createIosTransport(bridge, preferences) },
        deviceBridge = createIosDeviceBridge(),
        preferences = preferences,
    )

    /** Creates the root UIKit view controller hosting production [cc.noharry.bothy.ui.BothyApp]. */
    fun createRootViewController(): UIViewController = MainViewController(
        store = store,
        preferences = preferences,
        onReconnectTransport = { store.connect() },
    )

    /** Starts the embedded iOS runtime host and connects [BothyStore] (idempotent). */
    fun start(completion: (String?) -> Unit) {
        bridge.start { error ->
            if (error == null) {
                scope.launch {
                    runCatching { store.connect() }
                }
            }
            completion(error)
        }
    }

    /** Notifies the runtime whether the iOS scene is currently in the foreground. */
    fun setAppInFront(inFront: Boolean) {
        scope.launch { store.setAppInFront(inFront) }
    }

    /** Drains active turns and closes `.flog`/`.lock` file descriptors before iOS suspends (`0xdead10cc`). */
    fun prepareForBackground(
        timeoutMillis: Long = DEFAULT_BACKGROUND_DRAIN_TIMEOUT_MS,
        completion: (Boolean) -> Unit,
    ) {
        setAppInFront(false)
        bridge.prepareForBackground(timeoutMillis, completion)
    }

    /** Re-opens turn admission after the iOS scene returns to the foreground. */
    fun resumeFromBackground() {
        bridge.resumeFromBackground()
        setAppInFront(true)
    }

    /** Reports iOS platform capability status without exposing bridge internals. */
    fun deviceStatus(): Map<String, Any> = bridge.deviceStatus()

    /**
     * Verifies zero-serialization Protocol v3 `initialize` and `session/create` round-trip
     * against the embedded iOS runtime host.
     */
    fun probeRuntimeRoundTrip(completion: (String?, String?) -> Unit) {
        scope.launch {
            val transport = InProcessJsonRpcTransport.fromChannelFactory {
                bridge.openInProcessChannel(connectionId = "ios-probe")
            }
            val client = BothyClient(transport = transport, initPolicy = ClientInitPolicy.MOBILE)
            try {
                transport.connect()
                val handshake = client.startHandshake(deferLiveNotifications = true)
                client.finishHandshake(inFront = true)
                val session = client.createSession(title = "iOS Simulator Probe")
                val summary = "${handshake.initializeResult.serverName}:${session.sessionId}"
                completion(summary, null)
            } catch (error: Throwable) {
                completion(null, error.message ?: error::class.simpleName ?: "probe failed")
            } finally {
                runCatching { client.close() }
            }
        }
    }

    /** Disposes the client store and shuts down the embedded iOS host cleanly. */
    fun shutdown(completion: () -> Unit) {
        store.dispose()
        bridge.shutdown {
            scope.cancel()
            completion()
        }
    }

    companion object {
        const val DEFAULT_KEYCHAIN_SERVICE: String = BothyIosMobileBridge.DEFAULT_KEYCHAIN_SERVICE
        const val DEFAULT_BACKGROUND_DRAIN_TIMEOUT_MS: Long = 4_500L
    }
}
