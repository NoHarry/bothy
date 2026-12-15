package cc.noharry.bothy.mobile

import androidx.annotation.UiThread
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

/**
 * Main Flutter activity hosting the Bothy Mobile UI and attaching the protocol and device channels.
 */
class MainActivity : FlutterActivity() {
    private var channelBridge: MobileChannelBridge? = null
    private var deviceChannel: MobileDeviceChannel? = null

    @UiThread
    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        detachChannels()
        val messenger = flutterEngine.dartExecutor.binaryMessenger
        channelBridge = MobileChannelBridge(this, messenger)
        deviceChannel = MobileDeviceChannel(this, messenger)
    }

    @UiThread
    override fun cleanUpFlutterEngine(flutterEngine: FlutterEngine) {
        detachChannels()
        super.cleanUpFlutterEngine(flutterEngine)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        if (deviceChannel?.onRequestPermissionsResult(requestCode, permissions, grantResults) == true) {
            return
        }
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    @UiThread
    private fun detachChannels() {
        channelBridge?.detach()
        channelBridge = null
        deviceChannel?.detach()
        deviceChannel = null
    }
}
