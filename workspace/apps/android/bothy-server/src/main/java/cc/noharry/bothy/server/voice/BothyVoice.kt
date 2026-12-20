@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.content.Context
import cc.noharry.agent.session.TurnEvent
import cc.noharry.bothy.server.model.ProviderConfig
import cc.noharry.bothy.server.server.BothySpeech
import cc.noharry.bothy.server.voice.tts.TtsActivity
import cc.noharry.bothy.server.voice.tts.TtsAnnouncer
import cc.noharry.bothy.server.voice.tts.TtsConfig
import cc.noharry.bothy.server.voice.tts.deviceTtsAnnouncer
import cc.noharry.bothy.server.voice.tts.ttsConfig
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 小博's voice orchestration: runs spoken through the configured TTS (MiMo, 豆包, or System),
 * routing run completion speech cleanly with realtime voice and wake-word follow-ups.
 */
internal object BothyVoice {
    private val io = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
            android.util.Log.w("DebugVoice", "voice port failed: ${error.javaClass.simpleName}")
        },
    )

    @Volatile
    private var config: TtsConfig? = null

    @Volatile
    private var activePlugin: Boolean = false

    val active: StateFlow<Boolean> get() = TtsActivity.active

    fun start(context: Context) {
        activePlugin = true
        io.launch { load(context) }
    }

    fun stop() {
        activePlugin = false
        config = null
    }

    fun deviceAnnouncer(context: Context, scope: CoroutineScope, onStatus: (String) -> Unit): TtsAnnouncer? =
        if (!activePlugin) null else deviceTtsAnnouncer(context, scope, onStatus)

    fun textAnnouncer(scope: CoroutineScope, onText: (text: String, final: Boolean) -> Unit): TtsAnnouncer =
        TtsAnnouncer(scope, textOutput = onText)

    fun pluginTextAnnouncer(scope: CoroutineScope, onText: (text: String, final: Boolean) -> Unit): TtsAnnouncer? =
        if (!activePlugin) null else textAnnouncer(scope, onText)

    fun speak(event: TurnEvent, requestId: String, owns: () -> Boolean, say: () -> Unit) {
        if (!activePlugin) return
        RunSpeech.speak(event, requestId, owns, say)
    }

    fun silence(requestId: String) = RunSpeech.silence(requestId)

    suspend fun ready(context: Context): Boolean = activePlugin && (config ?: load(context)).ready

    fun refresh(context: Context) {
        if (!activePlugin) return
        WakeAck.prepare(context.applicationContext)
        io.launch { load(context) }
    }

    fun chime() {
        if (!activePlugin) return
        VoiceFeedback.planDue(null)
    }

    fun listenAfterReport(context: Context, since: Long) {
        if (!activePlugin) return
        if (!VoiceController.closedSince(since)) VoiceController.followUp(context.applicationContext)
    }

    fun speechFacade(context: Context): BothySpeech {
        val app = context.applicationContext ?: context
        val announcer = deviceTtsAnnouncer(app, io) { status -> VoiceLog.i("DebugVoice", status) }
        return object : BothySpeech {
            override val speaking: Boolean get() = TtsActivity.active.value

            override fun announceFirst(text: String): Boolean {
                val cfg = config ?: return false
                if (!activePlugin || !cfg.ready) return false
                announcer.announceFirst(cfg, text)
                return true
            }

            override fun preview(text: String, done: (Boolean) -> Unit) {
                io.launch {
                    val cfg = load(app)
                    if (!cfg.ready) {
                        done(false)
                    } else {
                        announcer.announce(cfg, text)
                        done(true)
                    }
                }
            }

            override fun silence() {
                announcer.stop()
                TtsActivity.interrupt()
            }
        }
    }

    private suspend fun load(context: Context): TtsConfig =
        withContext(Dispatchers.IO) { ProviderConfig.load(context.applicationContext).ttsConfig() }.also { config = it }
}
