@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools

import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.bothy.desktop.tools.fs.GuardedSearchResult
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.process.DesktopProcessManager
import cc.noharry.bothy.desktop.tools.process.DesktopProcessPolicy
import cc.noharry.bothy.desktop.tools.process.DesktopProcessToolProvider
import cc.noharry.bothy.desktop.tools.workspace.DesktopWorkspaceToolProvider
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

class FrontierToolUpgradesTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = ToolCallContext(sessionId = "s-frontier", runId = "r1", requestId = "req1")

    @Test
    fun applyPatchDeclaresInputAliasAndReadFileSupportsEndLineAndLargeEarlyStop() = runBlocking {
        val root = temp.newFolder("ws-read-patch").toPath()
        val guard = WorkspacePathGuard(root)
        val patchProvider = ApplyPatchToolProvider(guard)
        val applyDesc = patchProvider.listTools().first { it.name == ApplyPatchToolProvider.TOOL_NAME }
        assertEquals("patch", applyDesc.parameterAliases["input"])

        val ws = DesktopWorkspaceToolProvider(guard, "")
        Files.writeString(root.resolve("small.txt"), (1..20).joinToString("\n") { "row-$it" } + "\n")
        val ranged = Json.parseToJsonElement(
            ws.callTool("read_file", """{"path":"small.txt","start_line":5,"end_line":8}""", ctx).resultJson,
        ).jsonObject
        assertEquals(5, ranged["start_line"]!!.jsonPrimitive.int)
        assertEquals(8, ranged["end_line"]!!.jsonPrimitive.int)
        assertEquals(20, ranged["total_lines"]!!.jsonPrimitive.int)
        assertTrue(ranged["total_lines_exact"]!!.jsonPrimitive.boolean)
        assertTrue(ranged["content"]!!.jsonPrimitive.content.contains("5: row-5"))
        assertFalse(ranged["content"]!!.jsonPrimitive.content.contains("9: row-9"))

        // File > 1 MiB stops early once requested lines are read and marks total_lines_exact=false.
        val hugePayload = buildString {
            repeat(20_000) { idx -> append("huge-line-").append(idx + 1).append('-').append("x".repeat(60)).append('\n') }
        }
        assertTrue(hugePayload.length > 1_200_000)
        Files.writeString(root.resolve("huge.log"), hugePayload)
        val hugeObj = Json.parseToJsonElement(
            ws.callTool("read_file", """{"path":"huge.log","start_line":1,"end_line":10}""", ctx).resultJson,
        ).jsonObject
        assertEquals(10, hugeObj["end_line"]!!.jsonPrimitive.int)
        assertFalse(hugeObj["total_lines_exact"]!!.jsonPrimitive.boolean)
        assertTrue(hugeObj["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun grepScansPastOneMiBSkipsCachesPreservesPartialResultsAndBoundsObservation() = runBlocking {
        val root = temp.newFolder("ws-grep-budget").toPath()
        Files.createDirectories(root.resolve("src"))
        Files.createDirectories(root.resolve(".pytest_cache/v"))
        Files.writeString(root.resolve(".pytest_cache/v/cache.txt"), "NEEDLE_CACHE_ONLY\n")
        // Create > 1.5 MiB of filler before the target file so old 1 MiB cap would have failed.
        Files.writeString(root.resolve("aaa_filler.txt"), "filler line\n".repeat(140_000))
        Files.writeString(root.resolve("src/target.py"), "def find_me(): return 'NEEDLE_REAL'\n")

        val guard = WorkspacePathGuard(root)
        val ws = DesktopWorkspaceToolProvider(guard, "")

        val res = ws.callTool("grep", """{"pattern":"NEEDLE_REAL"}""", ctx)
        assertTrue(res.success)
        val obj = Json.parseToJsonElement(res.resultJson).jsonObject
        assertEquals(1, obj["matches"]!!.jsonArray.size)
        assertEquals("/workspace/src/target.py", obj["matches"]!!.jsonArray[0].jsonObject["path"]!!.jsonPrimitive.content)

        val cacheRes = Json.parseToJsonElement(ws.callTool("grep", """{"pattern":"NEEDLE_CACHE_ONLY"}""", ctx).resultJson).jsonObject
        assertTrue("Cache directories must be skipped by default", cacheRes["matches"]!!.jsonArray.isEmpty())

        // Direct guard scan budget preserves partial matches instead of discarding them.
        val partial = guard.searchText(
            target = guard.canonicalRoot.resolve("aaa_filler.txt"),
            pattern = "filler",
            maxMatches = 100,
            maxScanBytes = 256L,
        ) as GuardedSearchResult.Matches
        assertTrue(partial.matches.isNotEmpty())
        assertTrue(partial.truncated)
        assertEquals("SCAN_BUDGET", partial.truncationReason)

        // Huge match output is capped safely below Observation output budget.
        Files.writeString(root.resolve("src/many.txt"), (1..400).joinToString("\n") { "BURST_HIT_${"a".repeat(250)}_$it" })
        val bounded = Json.parseToJsonElement(
            ws.callTool("grep", """{"pattern":"BURST_HIT","path":"src/many.txt","limit":400}""", ctx).resultJson,
        ).jsonObject
        assertTrue(bounded["truncated"]!!.jsonPrimitive.boolean)
        assertEquals("OUTPUT_BUDGET", bounded["truncation_reason"]!!.jsonPrimitive.content)
        assertTrue(bounded.toString().length < 32_000)
    }

    @Test
    fun processToolFiltersCacheMutationsReportsPipeReliabilityAndActiveOnlyListDefault() = runBlocking {
        val root = temp.newFolder("ws-proc-upgrades").toPath()
        val policy = DesktopProcessPolicy(workspaceRoot = root, trackWorkspaceMutationsWithoutCheckpoints = true)
        DesktopProcessToolProvider(DesktopProcessManager(policy)).use { provider ->
            // Creating only ephemeral cache files must NOT mark source_mutated=true.
            val cacheCmd = provider.callTool(
                "exec_command",
                """{"command":"mkdir -p .pytest_cache && echo cached > .pytest_cache/nodeids"}""",
                ctx,
            )
            val cacheObj = Json.parseToJsonElement(cacheCmd.resultJson).jsonObject
            assertFalse(cacheObj["source_mutated"]!!.jsonPrimitive.boolean)
            assertTrue(cacheObj["exit_status_reliable"]!!.jsonPrimitive.boolean)

            // Creating a real source file MUST mark source_mutated=true.
            val srcCmd = provider.callTool("exec_command", """{"command":"echo ok > app.py"}""", ctx)
            val srcObj = Json.parseToJsonElement(srcCmd.resultJson).jsonObject
            assertTrue(srcObj["source_mutated"]!!.jsonPrimitive.boolean)

            // Top-level pipe exiting 0 marks exit_status_reliable=false so verification hooks never trust masked pipelines.
            val pipeCmd = provider.callTool("exec_command", """{"command":"false | cat"}""", ctx)
            val pipeObj = Json.parseToJsonElement(pipeCmd.resultJson).jsonObject
            assertEquals(0, pipeObj["exit_code"]!!.jsonPrimitive.int)
            assertFalse(pipeObj["exit_status_reliable"]!!.jsonPrimitive.boolean)

            // list_processes defaults to active-only and reports exited_count; include_exited=true returns truncated previews.
            val listDefault = Json.parseToJsonElement(provider.callTool("list_processes", "{}", ctx).resultJson).jsonObject
            assertTrue(listDefault["sessions"]!!.jsonArray.isEmpty())
            assertTrue(listDefault["exited_count"]!!.jsonPrimitive.int >= 3)

            val longCmd = "echo " + "z".repeat(240)
            provider.callTool("exec_command", """{"command":"$longCmd"}""", ctx)
            val listAll = Json.parseToJsonElement(provider.callTool("list_processes", """{"include_exited":true}""", ctx).resultJson).jsonObject
            val longEntry = listAll["sessions"]!!.jsonArray.last().jsonObject
            assertTrue(longEntry["command"]!!.jsonPrimitive.content.length <= 160)
            assertTrue(longEntry["command"]!!.jsonPrimitive.content.endsWith("..."))

            // Nested source directory named 'scratch' must still count as real source mutation.
            val scratchSrc = provider.callTool("exec_command", """{"command":"mkdir -p src/scratch && echo x=1 > src/scratch/compiler.py"}""", ctx)
            assertTrue(Json.parseToJsonElement(scratchSrc.resultJson).jsonObject["source_mutated"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun singleFileGrepLimitSetsTruncatedAndSingleLineHugeReadPreservesPrefix() = runBlocking {
        val root = temp.newFolder("ws-edge-fixes").toPath()
        Files.writeString(root.resolve("two.txt"), "HIT alpha\nHIT beta\n")
        val hugeSingleLine = "A".repeat(1_200_000)
        Files.writeString(root.resolve("minified.json"), hugeSingleLine)

        val ws = DesktopWorkspaceToolProvider(WorkspacePathGuard(root), "")
        val grepObj = Json.parseToJsonElement(
            ws.callTool("grep", """{"pattern":"HIT","path":"two.txt","limit":1}""", ctx).resultJson,
        ).jsonObject
        assertEquals(1, grepObj["matches"]!!.jsonArray.size)
        assertTrue(grepObj["truncated"]!!.jsonPrimitive.boolean)
        assertEquals("MATCH_LIMIT", grepObj["truncation_reason"]!!.jsonPrimitive.content)

        val readObj = Json.parseToJsonElement(
            ws.callTool("read_file", """{"path":"minified.json","start_line":1,"end_line":5}""", ctx).resultJson,
        ).jsonObject
        assertEquals(1, readObj["end_line"]!!.jsonPrimitive.int)
        assertTrue(readObj["content"]!!.jsonPrimitive.content.startsWith("1: AAAA"))
        assertTrue(readObj["truncated"]!!.jsonPrimitive.boolean)
    }
}
