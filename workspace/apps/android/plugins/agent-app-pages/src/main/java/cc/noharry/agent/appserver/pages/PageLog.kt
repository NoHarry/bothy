package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.store.SessionStore
import java.io.File

/** Android factory wiring [PageLog] to disk cache restoration via [restoreDrawnPage] and `.flog` recovery. */
internal fun PageLog(
    app: Context,
    bridge: PluginRuntimeBridge?,
    storeProvider: () -> SessionStore? = { null },
): PageLog {
    val appContext = app.applicationContext ?: app
    return PageLog(
        bridge = bridge,
        storeProvider = storeProvider,
        onRestore = { reference, sessionId, html ->
            val token = pageCacheToken(appContext, sessionId)
            restoreDrawnPage(File(appContext.filesDir, reference), html, token)
        },
    )
}
