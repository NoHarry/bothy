package cc.noharry.bothy.playground
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import cc.noharry.bothy.playground.headunit.HeadUnitModes
import cc.noharry.bothy.playground.link.Assistant
import cc.noharry.bothy.playground.link.open
import cc.noharry.bothy.playground.mcp.BenchControl
import cc.noharry.bothy.playground.mcp.McpHttpServer
import cc.noharry.bothy.playground.mcp.playgroundEndpoints
import cc.noharry.bothy.playground.nav.AMapNavEngine
import cc.noharry.bothy.playground.nav.AmapApp
import cc.noharry.bothy.playground.nav.AmapKey
import cc.noharry.bothy.playground.nav.NavController
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the MCP server and the world's clock running while Bothy is in front: in a demo the playground sits behind
 * Bothy's floating card or beside it in split screen, and the activity alone would be stopped there.
 */
class PlaygroundService : Service() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguages.wrap(newBase))
    }

    private var server: McpHttpServer? = null
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
            android.util.Log.w("PlaygroundService", "playground service coroutine failed: ${error.javaClass.simpleName}", error)
        },
    )

    override fun onCreate() {
        super.onCreate()
        startInForeground()
        val store = Playground.store
        HeadUnitModes.load(this)
        // The key typed in the head unit goes to the SDK before any part of it starts.
        AmapKey.apply(this)
        val engine = AMapNavEngine(this, store, AmapKey.configured(this)).apply { realNav = HeadUnitModes.realNav }
        val navigation = NavController(
            store, engine, focus = { Playground.mapCues.tryEmit(it) }, mapWatching = { Playground.mapShowing }, app = AmapApp(this),
        )
        Playground.engine = engine
        Playground.navigation = navigation
        if (HeadUnitModes.realNav) navigation.setSimulated(false)
        val bench = if (BuildConfig.DEBUG) BenchControl(store) else null
        server = McpHttpServer(McpHttpServer.DEFAULT_PORT, playgroundEndpoints(store, navigation), bench = bench).also { mcp ->
            try {
                mcp.start()
                store.setServer(ServerState(ServerStatus.RUNNING, "http://127.0.0.1:${mcp.boundPort}"))
                // Bothy may hold the tools of the other mode from before this start: told once the server answers.
                Assistant.toolsChanged(this)
            } catch (taken: IOException) {
                val problem = getString(R.string.playground_port_taken, McpHttpServer.DEFAULT_PORT, taken.message)
                store.setServer(ServerState(ServerStatus.FAILED, problem = problem))
            }
        }
        scope.launch {
            var last = System.nanoTime()
            while (isActive) {
                delay(TICK_MS)
                val now = System.nanoTime()
                store.tick((now - last) / 1e9, this@PlaygroundService)
                last = now
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        server?.close()
        super.onDestroy()
    }

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = getString(R.string.playground_channel)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, name, NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, PlaygroundActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(getString(R.string.playground_notification_title))
            .setContentText(getString(R.string.playground_notification_text, McpHttpServer.DEFAULT_PORT))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL = "playground"
        private const val NOTIFICATION_ID = 1
        private const val TICK_MS = 500L

        fun start(context: Context) {
            val intent = Intent(context, PlaygroundService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
        }
    }
}
