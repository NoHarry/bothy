@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.bothy.voice.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SideCallUsageTest {
    @Test fun streamingUsageSnapshotsCountOneCallAndKeepTheLastSnapshotOnCancellation() {
        val written = mutableListOf<ModelUsage>()
        val usage = SideCallUsage { written += it }
        usage.observe(ModelEvent.UsageDelta(inputTokens = 10, outputTokens = 1))
        usage.observe(ModelEvent.UsageDelta(inputTokens = 20, outputTokens = 4, cacheReadTokens = 5))
        usage.finish()
        usage.finish()
        assertEquals(listOf(ModelUsage(1, 20, 5, outputTokens = 4)), written)
    }

    @Test fun anAnsweredZeroTokenCallCountsOnceAndAFailedUnansweredCallDoesNot() {
        val written = mutableListOf<ModelUsage>()
        val answered = SideCallUsage { written += it }
        answered.observe(ModelEvent.Completed)
        answered.finish()
        SideCallUsage { written += it }.finish()
        assertEquals(listOf(ModelUsage(requests = 1)), written)
    }

    @Test fun concurrentJudgeCallsKeepTheirStartingConversationAcrossIoAndSelectionChanges() = runBlocking {
        var selected = "one"
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val written = mutableListOf<Pair<String?, ModelUsage>>()
        val judge = usageTrackedJudge("judge", "voice.judge", owner = { selected }, account = { id, usage -> written += id to usage }) { onUsage ->
            VoiceTurnJudge { request ->
                if (request.snapshot.transcript == "first") { entered.complete(Unit); release.await() }
                withContext(Dispatchers.IO) { onUsage(if (request.snapshot.transcript == "first") 10 else 20, 1) }
                VoiceJudgment(1.0, 0.0, 1.0)
            }
        }
        fun request(text: String) = VoiceJudgeRequest(VoiceTurnSnapshot(1, text, emptyList(), 100, 100, asrFinal = true), emptyList())
        val first = async { judge.judge(request("first")) }
        entered.await()
        selected = "two"
        judge.judge(request("second"))
        selected = "three"
        release.complete(Unit); first.await()
        assertEquals("one", written.single { it.second.inputTokens == 10L }.first)
        assertEquals("two", written.single { it.second.inputTokens == 20L }.first)
    }
}
