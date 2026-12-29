@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopUniversalFixesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun buildUniversalFixSpecJson(ws: java.nio.file.Path, store: java.nio.file.Path): String {
        val patchBody = "*** Begin Patch\n*** Update File: hello.py\n@@\n-VALUE = 1\n+VALUE = 2\n*** End Patch\n"
        return """
            {
              "workspaceDir": ${Json.encodeToString(ws.toString())},
              "storageDir": ${Json.encodeToString(store.toString())},
              "protocol": "mock",
              "model": "mock-model",
              "approvalMode": "approve_all",
              "sandboxMode": "off",
              "enableShellTools": true,
              "enablePatchTool": true,
              "enableWebTools": false,
              "strictVerification": true,
              "codingSoftBudgetTokens": 120000,
              "turns": ["Update VALUE to 2 and verify."],
              "mockScript": [
                {"toolCalls": [{"id": "c1", "name": "apply_patch", "arguments": {"input": ${Json.encodeToString(patchBody)}}}]},
                {"toolCalls": [{"id": "c2", "name": "exec_command", "arguments": {"cmd": "python3 -c 'import pathlib; pathlib.Path(\".pytest_cache\").mkdir(exist_ok=True); pathlib.Path(\".pytest_cache/x\").write_text(\"ok\")' && python3 -c 'import hello; assert hello.VALUE == 2'", "workdir": ".", "yield_time_ms": 5000}}]},
                {"text": "Updated hello.py and verified VALUE == 2."}
              ]
            }
        """.trimIndent()
    }

    @Test
    fun headlessSpecNormalizesAliasesSkipsCacheMutationFalseRetryAndSlimsTools() = runBlocking {
        val ws = temp.newFolder("spec-universal-ws").toPath()
        val store = temp.newFolder("spec-universal-store").toPath()
        Files.writeString(ws.resolve("hello.py"), "VALUE = 1\n")

        val spec = DesktopSpecRunner.parseSpec(buildUniversalFixSpecJson(ws, store))
        assertFalse(spec.hostConfig.enableAskUserTool)
        assertFalse(spec.hostConfig.enableSwarmTools)
        assertFalse(spec.hostConfig.enableSubagentTools)
        assertEquals(120_000L, spec.hostConfig.budget.codingSoftBudgetTokens)

        val exec = DesktopSpecRunner.execute(spec)
        assertTrue("Expected spec execution to succeed: ${exec.resultJson}", exec.ok)
        assertEquals("VALUE = 2\n", Files.readString(ws.resolve("hello.py")))

        val metrics = exec.resultJson["metrics"]!!.jsonObject
        // Because .pytest_cache mutation does NOT invalidate verification, zero RETRY challenge is issued!
        assertEquals(0, metrics["completionChallenges"]!!.jsonPrimitive.int)
        assertEquals(3, metrics["modelCalls"]!!.jsonPrimitive.int)
        assertEquals(0, metrics["tools"]!!.jsonObject["schemaErrors"]!!.jsonPrimitive.int)
    }

    @Test
    fun codingSoftBudgetTokensBoundsHistoryWithoutSpoofingContextWindowAndTraceStaysValidJson() {
        val baseBudget = DesktopBudgetConfig(
            contextWindowTokens = 1_048_576L,
            compactionThresholdRatio = 0.8,
            codingSoftBudgetTokens = 160_000L,
        )
        val historyChars = DesktopProfileHost.computeMaxHistoryChars(baseBudget)
        assertEquals((160_000.0 * 0.8 * 3.5).toInt(), historyChars)
        assertEquals(1_048_576L, baseBudget.contextWindowTokens)

        // Oversized tool JSON payload encodes as valid structured JSON preserving key status fields.
        val hugePayload = """{"ok":true,"status":"exited","exit_code":0,"source_mutated":false,"stdout":"${"x".repeat(25_000)}"}"""
        val bounded = DesktopSpecRunner.encodeBoundedTraceJson(hugePayload, maxChars = 4_096)
        val parsed = Json.parseToJsonElement(bounded).jsonObject
        assertTrue(parsed["_truncated"]!!.jsonPrimitive.boolean)
        assertEquals(hugePayload.length, parsed["originalChars"]!!.jsonPrimitive.int)
        assertTrue(parsed["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, parsed["exit_code"]!!.jsonPrimitive.int)
        assertFalse(parsed["source_mutated"]!!.jsonPrimitive.boolean)
        assertTrue(parsed["preview"]!!.jsonPrimitive.content.isNotEmpty())
    }

    @Test
    fun headlessGroundingOmitsDisabledAskUserSubagentAndSwarmInstructions() {
        val ws = temp.newFolder("grounding-ws").toPath()
        val cfg = temp.newFile("config.json").toPath()
        val slim = DesktopAgentsLoader.resolve(
            configFile = cfg,
            workspaceDir = ws,
            explicitSystemPrompt = null,
            enablePatchTool = true,
            enableShellTools = true,
            nativeWebFetchEnabled = false,
            webSearchEnabled = false,
            enableAskUser = false,
            enableSubagents = false,
            enableSwarm = false,
            headless = true,
        )
        assertFalse(slim.groundingText.contains("ask_user"))
        assertFalse(slim.groundingText.contains("spawn_subagent"))
        assertFalse(slim.groundingText.contains("swarm_add"))
        assertFalse(slim.groundingText.contains("/swarm"))
        assertTrue(slim.groundingText.contains("exec_command"))
        assertTrue(slim.groundingText.contains("Batch independent tool calls"))
        assertTrue(slim.groundingText.contains("until_exit"))
        assertTrue(slim.groundingText.contains("optional in non-interactive runs"))
    }
}
