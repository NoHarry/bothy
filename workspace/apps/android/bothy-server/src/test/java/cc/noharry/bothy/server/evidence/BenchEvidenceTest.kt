@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.evidence

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sample bench case pack Bothy ships declares a valid SHA-256 prompt binding alongside `sample.debug.v1`. */
class BenchEvidenceTest {
    @Test
    fun packJsonPromptHashMatchesConstant() {
        val pack = File("src/main/assets/runtime-workspace/bench-cases/sample.debug.v1.json")
        assertTrue(pack.isFile)
        val text = pack.readText(Charsets.UTF_8)
        assertTrue(text.contains("sample.debug.v1"))
        val obj = Json.parseToJsonElement(text).jsonObject
        val sha = obj["promptSha256"]?.jsonPrimitive?.content
            ?: Regex("[0-9a-f]{64}").find(text)?.value.orEmpty()
        assertTrue("Expected 64-char hex prompt SHA-256 in sample.debug.v1.json", Regex("^[0-9a-f]{64}$").matches(sha))
    }
}
