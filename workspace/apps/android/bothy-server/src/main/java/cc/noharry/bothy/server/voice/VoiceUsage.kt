package cc.noharry.bothy.server.voice

import android.content.Context
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.bothy.voice.VoiceTurnJudge

/**
 * Tracks Jev voice-turn judge token usage in Bothy's peripheral [VoiceUsageStore] (D11 / B5).
 * Never touches the core `.flog` session store, conversation sessions, or `ServerLink.recordUsage`.
 */
internal fun usageTrackedJudge(
    context: Context,
    model: String,
    account: (ModelUsage) -> Unit = { usage -> VoiceUsageStore.record(context, model, usage) },
    create: ((Int, Int) -> Unit) -> VoiceTurnJudge,
): VoiceTurnJudge = create { input, output ->
    account(ModelUsage(1, input.toLong(), outputTokens = output.toLong()))
}
