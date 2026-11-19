package cc.noharry.bothy.server.voice

import cc.noharry.agent.appserver.server.PluginContext

/** Registers voice provider API keys with the server redaction filter so keys never enter logs. */
internal object VoiceCredentials {
    fun attach(ctx: PluginContext) {
        val app = ctx.app
        ctx.redact {
            listOf(
                loadDashscopeKey(app),
                loadJevKey(app),
                cc.noharry.bothy.server.voice.tts.loadTtsKey(app),
                cc.noharry.bothy.server.voice.tts.loadDoubaoTtsKey(app),
                cc.noharry.bothy.server.voice.realtime.realtimeKey(app),
            ).filter(String::isNotBlank)
        }
    }
}
