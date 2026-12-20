package cc.noharry.bothy.mobile

import android.app.Application
import cc.noharry.bothy.client.state.AndroidPreferencesContext
import cc.noharry.bothy.mobile.server.BothyMobileServer

/**
 * Application entry point installing the standalone in-process [BothyMobileServer] and
 * the single process-retained [BothyMobileSessionHost] shared across Activity rotations.
 */
class BothyMobileApplication : Application() {
    lateinit var sessionHost: BothyMobileSessionHost
        private set

    override fun onCreate() {
        super.onCreate()
        AndroidPreferencesContext.init(this)
        BothyMobileServer.install(this)
        sessionHost = BothyMobileSessionHost(applicationContext)
    }
}
