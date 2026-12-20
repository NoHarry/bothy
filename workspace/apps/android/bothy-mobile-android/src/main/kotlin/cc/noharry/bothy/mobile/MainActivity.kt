package cc.noharry.bothy.mobile

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import cc.noharry.bothy.client.state.AndroidPreferencesContext
import cc.noharry.bothy.client.state.AppPreferences
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.mobile.server.BothyMobileServer
import cc.noharry.bothy.ui.BothyApp

/**
 * Thin Compose Multiplatform activity hosting [BothyApp] over the application-retained
 * [BothyMobileSessionHost], attaching and detaching [AndroidDeviceCapabilitiesBridge] per
 * Activity instance so configuration changes keep active streams alive with zero Activity leaks.
 *
 * Foreground/background transitions only notify `app/inFront` (`true`/`false`), keeping active
 * turns alive when Android Use switches to other apps.
 */
class MainActivity : ComponentActivity() {
    private var ownsSessionHost: Boolean = false
    private lateinit var sessionHost: BothyMobileSessionHost

    lateinit var deviceCapabilitiesBridge: AndroidDeviceCapabilitiesBridge
        private set
    val appPreferences: AppPreferences
        get() = sessionHost.appPreferences
    val store: BothyStore
        get() = sessionHost.store

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AndroidPreferencesContext.init(this)
        BothyMobileServer.wakeUp(this)

        val appHost = (application as? BothyMobileApplication)?.sessionHost
        if (appHost != null) {
            sessionHost = appHost
            ownsSessionHost = false
        } else {
            sessionHost = BothyMobileSessionHost(applicationContext)
            ownsSessionHost = true
        }

        deviceCapabilitiesBridge = AndroidDeviceCapabilitiesBridge(this)
        sessionHost.attachActivity(deviceCapabilitiesBridge)
        sessionHost.ensureConnected()

        setContent {
            BothyApp(
                store = store,
                preferences = appPreferences,
                onReconnectTransport = { store.connect() },
            )
        }
    }

    override fun onStart() {
        super.onStart()
        sessionHost.onActivityStarted()
    }

    override fun onStop() {
        sessionHost.onActivityStopped()
        super.onStop()
    }

    override fun onDestroy() {
        sessionHost.detachActivity(deviceCapabilitiesBridge)
        if (ownsSessionHost) {
            sessionHost.dispose()
        }
        super.onDestroy()
    }
}
