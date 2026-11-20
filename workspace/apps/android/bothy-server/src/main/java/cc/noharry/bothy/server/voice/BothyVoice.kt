package cc.noharry.bothy.server.voice

import android.content.Context
import cc.noharry.agent.appserver.model.ProviderConfig
import cc.noharry.agent.appserver.runtime.RunAnnouncer
import cc.noharry.agent.appserver.runtime.RuntimeRunScope
import cc.noharry.agent.appserver.runtime.VoicePort
import cc.noharry.agent.ThreadEvent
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
 * 小博's voice for the runtime ([VoicePort]): runs spoken through the configured TTS (MiMo or 豆包), what a run says
 * as [RunSpeech] decides (silenced by the card's X, told to 豆包 in 端到端), and listening again after a report.
 */
internal object BothyVoice : VoicePort {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, error ->
        android.util.Log.w("DebugVoice", "voice port failed: ${error.javaClass.simpleName}")
    })

    /** The TTS settings, loaded off the main thread at start and again when they are saved. */
    @Volatile private var config: TtsConfig? = null
    /** Only active while [cc.noharry.bothy.server.server.VoiceFeature] is running; otherwise every VoicePort call is an inert no-op (D8 / B5). */
    @Volatile private var activePlugin: Boolean = false

    /** From the process's start: the TTS settings load, so the first line is said with them. */
    fun start(context: Context) {
        activePlugin = true
        io.launch { load(context) }
    }

    fun stop() {
        activePlugin = false
        config = null
    }

    override fun deviceAnnouncer(context: Context, scope: CoroutineScope, followsSwitch: Boolean, onStatus: (String) -> Unit): RunAnnouncer? =
        if (!activePlugin) null else TtsRunAnnouncer(deviceTtsAnnouncer(context, scope, onStatus), followsSwitch) { if (activePlugin) config ?: TtsConfig() else TtsConfig() }

    override fun textAnnouncer(scope: CoroutineScope, output: (text: String, final: Boolean) -> Unit): RunAnnouncer =
        TtsRunAnnouncer(TtsAnnouncer(scope, textOutput = output), followsSwitch = false, textOnly = true) { TtsConfig() }

    /**
     * [VoicePort] wired into [cc.noharry.bothy.server.server.bothyConfig]: delegates to [BothyVoice] only while
     * [cc.noharry.bothy.server.server.VoiceFeature] is actively running, and behaves identically to [VoicePort.NONE]
     * (including returning null announcers) if the optional voice plugin failed to start or was stopped (D8 / B5).
     */
    fun asPluginPort(): VoicePort = pluginPort

    private val pluginPort: VoicePort = object : VoicePort {
        override fun deviceAnnouncer(context: Context, scope: CoroutineScope, followsSwitch: Boolean, onStatus: (String) -> Unit): RunAnnouncer? =
            if (!activePlugin) null else BothyVoice.deviceAnnouncer(context, scope, followsSwitch, onStatus)

        override fun textAnnouncer(scope: CoroutineScope, output: (text: String, final: Boolean) -> Unit): RunAnnouncer? =
            if (!activePlugin) null else BothyVoice.textAnnouncer(scope, output)

        override fun speak(event: ThreadEvent, requestId: String, owns: () -> Boolean, say: () -> Unit) {
            if (activePlugin) BothyVoice.speak(event, requestId, owns, say)
        }

        override fun silence(requestId: String) {
            if (activePlugin) BothyVoice.silence(requestId)
        }

        override val active: StateFlow<Boolean> get() = if (activePlugin) BothyVoice.active else VoicePort.NONE.active

        override suspend fun ready(context: Context): Boolean = activePlugin && BothyVoice.ready(context)

        override fun refresh(context: Context) {
            if (activePlugin) BothyVoice.refresh(context)
        }

        override fun chime() {
            if (activePlugin) BothyVoice.chime()
        }

        override fun listenAfterReport(context: Context, since: Long) {
            if (activePlugin) BothyVoice.listenAfterReport(context, since)
        }
    }

    override fun speak(event: ThreadEvent, requestId: String, owns: () -> Boolean, say: () -> Unit) {
        if (!activePlugin) return
        RunSpeech.speak(event, requestId, owns, say)
    }

    override fun silence(requestId: String) = RunSpeech.silence(requestId)

    override val active: StateFlow<Boolean> get() = TtsActivity.active

    override suspend fun ready(context: Context): Boolean = activePlugin && (config ?: load(context)).ready

    override fun refresh(context: Context) {
        if (!activePlugin) return
        // 小博's wake answer follows the voice too, from the next wake on.
        WakeAck.prepare(context.applicationContext)
        io.launch { load(context) }
    }

    override fun chime() {
        if (!activePlugin) return
        VoiceFeedback.planDue(null)
    }

    override fun listenAfterReport(context: Context, since: Long) {
        if (!activePlugin) return
        if (!VoiceController.closedSince(since)) VoiceController.followUp(context.applicationContext)
    }

    private suspend fun load(context: Context): TtsConfig =
        withContext(Dispatchers.IO) { ProviderConfig.load(context.applicationContext).ttsConfig() }.also { config = it }
}

/**
 * A [TtsAnnouncer] as a [RunAnnouncer]: a run is said when TTS is on ([followsSwitch]: the 播报 switch, else whenever
 * TTS is set up); a text-only one hands every line on.
 */
private class TtsRunAnnouncer(
    private val tts: TtsAnnouncer,
    private val followsSwitch: Boolean,
    private val textOnly: Boolean = false,
    private val config: () -> TtsConfig,
) : RunAnnouncer {
    override val busy: Boolean get() = tts.busy

    override fun observe(runScope: RuntimeRunScope, event: ThreadEvent, ownsUi: (RuntimeRunScope) -> Boolean) {
        val current = config()
        if (textOnly || current.enabled) tts.observe(runScope, event, current, ownsUi)
    }

    override fun announce(text: String): Boolean = speakable()?.let { tts.announce(it, text); true } ?: false

    override fun announceFirst(text: String): Boolean = speakable()?.let { tts.announceFirst(it, text); true } ?: false

    override fun speakWireSpeech(taskId: String, text: String, final: Boolean) {
        speakable()?.let { tts.speakWireSpeech(it, taskId, text, final) }
    }

    override fun stop() = tts.stop()

    /** The settings to speak with now, or null when nothing can be said. */
    private fun speakable(): TtsConfig? = config().takeIf { it.ready && (!followsSwitch || it.enabled) }
}
