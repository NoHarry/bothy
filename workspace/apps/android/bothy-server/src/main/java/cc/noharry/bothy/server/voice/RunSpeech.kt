@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import cc.noharry.agent.session.TurnEvent
import cc.noharry.bothy.server.voice.realtime.RealtimeWaits
import cc.noharry.bothy.server.voice.realtime.realtimeToolResult

/**
 * What a run says aloud as it goes. A run the card's X closed while it worked says nothing more
 * ([VoiceController.closedByHand]). In 端到端 豆包 speaks for 小博: a result no ask_xiaobo waits for is told to it
 * ([RealtimeVoice.tellLate]), or said by 小博 when no conversation is on air.
 */
internal object RunSpeech {
    private val silenced = ArrayDeque<String>()

    @Synchronized
    fun silence(requestId: String) {
        silenced.addLast(requestId)
        if (silenced.size > MAX_SILENCED) silenced.removeFirst()
    }

    @Synchronized
    private fun isSilenced(requestId: String): Boolean = requestId in silenced

    fun speak(event: TurnEvent, requestId: String, owns: () -> Boolean, say: () -> Unit) {
        if (isSilenced(requestId)) return
        routeRunSpeech(
            event = event,
            owns = owns,
            realtimeSpeaks = VoiceController.realtimeSpeaks,
            waiting = RealtimeWaits.waiting,
            hold = { reply -> RealtimeWaits.hold(requestId, reply) },
            tell = { text, speak -> VoiceController.tellRealtime(text, speak) },
            say = say,
        )
    }

    private const val MAX_SILENCED = 8
}

/** The same terminal reply reaches either an outstanding realtime call or the live voice conversation. */
internal fun routeRunSpeech(
    event: TurnEvent,
    owns: () -> Boolean,
    realtimeSpeaks: Boolean,
    waiting: Boolean,
    hold: (String) -> Unit,
    tell: (String, () -> Unit) -> Boolean,
    say: () -> Unit,
) {
    if (!realtimeSpeaks) return say()
    if (!owns()) return
    val reply = when (event) {
        is TurnEvent.TurnCompleted -> event.result.finalResponse.trim()
        is TurnEvent.TurnFailed -> runtimeFailureFeedback()
        else -> return
    }.takeIf(String::isNotBlank) ?: return
    if (waiting) hold(reply) else if (!tell(realtimeToolResult(reply), say)) say()
}

internal fun runtimeFailureFeedback(): String =
    if (java.util.Locale.getDefault().language.startsWith("zh", ignoreCase = true)) "这次没能完成，请查看屏幕上的结果。"
    else "I couldn't complete this request. Please check the screen."
