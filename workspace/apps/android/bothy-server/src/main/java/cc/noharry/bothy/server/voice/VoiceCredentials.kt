package cc.noharry.bothy.server.voice

import android.content.Context

/** Collects voice provider API keys for [cc.noharry.agent.appserver.core.AppServer.registerSecrets] redaction. */
internal object VoiceCredentials {
    fun secrets(context: Context): List<String> {
        val app = context.applicationContext ?: context
        return listOf(
            loadDashscopeKey(app),
            loadJevKey(app),
            cc.noharry.bothy.server.voice.tts.loadTtsKey(app),
            cc.noharry.bothy.server.voice.tts.loadDoubaoTtsKey(app),
            cc.noharry.bothy.server.voice.realtime.realtimeKey(app),
        ).filter(String::isNotBlank)
    }
}
