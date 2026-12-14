package cc.noharry.bothy.mobile

import android.app.Application
import cc.noharry.bothy.mobile.server.BothyMobileServer

/** Application entry point installing the standalone Bothy Mobile app server on process startup. */
class BothyMobileApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        BothyMobileServer.install(this)
    }
}
