package cc.noharry.bothy.server.voice

import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.bothy.server.server.ServerLink
import cc.noharry.bothy.voice.VoiceTurnJudge
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext

/** Capture the conversation at each judge request, preserving it across IO and concurrent requests. */
internal fun usageTrackedJudge(
    model: String,
    purpose: String,
    owner: () -> String? = ServerLink::currentThread,
    account: (String?, ModelUsage) -> Unit = { thread, usage -> ServerLink.recordUsage(purpose, model, usage, thread) },
    create: ((Int, Int) -> Unit) -> VoiceTurnJudge,
): VoiceTurnJudge {
    val thread = ThreadLocal<String?>()
    val judge = create { input, output ->
        account(thread.get(), ModelUsage(1, input.toLong(), outputTokens = output.toLong()))
    }
    return VoiceTurnJudge { request -> withContext(thread.asContextElement(owner())) { judge.judge(request) } }
}
