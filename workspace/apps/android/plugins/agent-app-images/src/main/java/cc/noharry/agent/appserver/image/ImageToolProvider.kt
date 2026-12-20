package cc.noharry.agent.appserver.image

import android.content.Context
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge

internal fun ImageToolProvider(
    context: Context,
    shownOn: String?,
    board: () -> Boolean,
    bridge: PluginRuntimeBridge?,
): ImageToolProvider {
    val app = context.applicationContext ?: context
    return ImageToolProvider(
        ready = { loadImageModelConfig(app).ready },
        shownOn = shownOn,
        board = board,
        generate = { prompt, sessionId ->
            ImageGenerator(app).generate(loadImageModelConfig(app), prompt, sessionId).also { result ->
                if (result is ImageResult.Success) recordGeneratedPicture(bridge, sessionId, prompt, result.image)
            }
        },
    )
}
