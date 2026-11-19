package cc.noharry.bothy.app.usage

import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.UsageDays
import org.junit.Assert.assertEquals
import org.junit.Test

class UsageMergeTest {
    @Test
    fun mergesCoreAndPeripheralVoiceUsagePerDayAndModel() {
        val core: UsageDays = mapOf(
            "2026-11-19" to mapOf(
                "deepseek-chat" to ModelUsage(requests = 3, inputTokens = 1000, cacheReadTokens = 200, outputTokens = 300),
                "shared-model" to ModelUsage(requests = 1, inputTokens = 100, outputTokens = 20),
            ),
            "2026-11-18" to mapOf(
                "deepseek-chat" to ModelUsage(requests = 1, inputTokens = 500, outputTokens = 100),
            ),
        )
        val voice: UsageDays = mapOf(
            "2026-11-19" to mapOf(
                "doubao-seeduplex" to ModelUsage(requests = 2, inputTokens = 800, outputTokens = 90),
                "shared-model" to ModelUsage(requests = 2, inputTokens = 50, outputTokens = 10),
            ),
            "2026-11-17" to mapOf(
                "jev-judge" to ModelUsage(requests = 5, inputTokens = 400, outputTokens = 25),
            ),
        )

        val merged = mergeUsageDays(core, voice)

        assertEquals(setOf("2026-11-19", "2026-11-18", "2026-11-17"), merged.keys)
        assertEquals(
            ModelUsage(requests = 3, inputTokens = 1000, cacheReadTokens = 200, outputTokens = 300),
            merged["2026-11-19"]?.get("deepseek-chat"),
        )
        assertEquals(
            ModelUsage(requests = 2, inputTokens = 800, outputTokens = 90),
            merged["2026-11-19"]?.get("doubao-seeduplex"),
        )
        assertEquals(
            ModelUsage(requests = 3, inputTokens = 150, outputTokens = 30),
            merged["2026-11-19"]?.get("shared-model"),
        )
        assertEquals(
            ModelUsage(requests = 5, inputTokens = 400, outputTokens = 25),
            merged["2026-11-17"]?.get("jev-judge"),
        )
    }

    @Test
    fun emptyVoiceUsageReturnsCoreUnchanged() {
        val core: UsageDays = mapOf("2026-11-19" to mapOf("deepseek-chat" to ModelUsage(1, 50, outputTokens = 10)))
        assertEquals(core, mergeUsageDays(core, emptyMap()))
        assertEquals(core, mergeUsageDays(emptyMap(), core))
    }
}
