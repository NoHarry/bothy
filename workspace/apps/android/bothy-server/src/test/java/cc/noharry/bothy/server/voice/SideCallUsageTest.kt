@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.voice

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.bothy.voice.*
import java.time.LocalDate
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SideCallUsageTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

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

    @Test fun judgeUsageRecordsIntoPeripheralVoiceUsageStoreAcrossConcurrentCalls() = runBlocking {
        VoiceUsageStore.clear(app)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val judge = usageTrackedJudge(app, "jev-judge") { onUsage ->
            VoiceTurnJudge { request ->
                if (request.snapshot.transcript == "first") { entered.complete(Unit); release.await() }
                withContext(Dispatchers.IO) { onUsage(if (request.snapshot.transcript == "first") 10 else 20, 1) }
                VoiceJudgment(1.0, 0.0, 1.0)
            }
        }
        fun request(text: String) = VoiceJudgeRequest(VoiceTurnSnapshot(1, text, emptyList(), 100, 100, asrFinal = true), emptyList())
        val first = async { judge.judge(request("first")) }
        entered.await()
        judge.judge(request("second"))
        release.complete(Unit)
        first.await()

        val today = LocalDate.now().toString()
        val stored = VoiceUsageStore.read(app)[today]?.get("jev-judge")
        assertEquals(ModelUsage(requests = 2, inputTokens = 30, outputTokens = 2), stored)
        VoiceUsageStore.clear(app)
    }
}
