package cc.noharry.bothy.server.voice

import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.spi.model.ModelEvent

/** One response's usage snapshots become one side-call record, including a cancelled response that reported usage. */
internal class SideCallUsage(private val record: (ModelUsage) -> Unit) {
    private var latest: ModelUsage? = null
    private var completed = false
    private var recorded = false

    fun observe(event: ModelEvent) {
        when (event) {
            is ModelEvent.UsageDelta -> latest = ModelUsage(1, event.inputTokens.toLong(), event.cacheReadTokens.toLong(),
                event.cacheWriteTokens.toLong(), event.outputTokens.toLong())
            ModelEvent.Completed -> completed = true
            else -> Unit
        }
    }

    fun finish() {
        if (recorded) return
        recorded = true
        (latest ?: ModelUsage(requests = 1).takeIf { completed })?.let(record)
    }
}
