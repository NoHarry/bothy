@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.process

import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopProcessToolProviderTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    private val ctxA = ToolCallContext(sessionId = "session-A", runId = "r1", requestId = "t1", operationId = "op1")
    private val ctxB = ToolCallContext(sessionId = "session-B", runId = "r2", requestId = "t2", operationId = "op2")

    @Test
    fun declaresAdvisoryImpactAndSeparatesToolSuccessFromCommandExitCode() = runBlocking {
        val root = temp.newFolder("ws").toPath()
        DesktopProcessToolProvider(DesktopProcessManager(DesktopProcessPolicy(root))).use { provider ->
            assertEquals("bothy-desktop-exec-v7", provider.catalogCacheIdentity)
            val execDesc = provider.listTools().first { it.name == "exec_command" }
            assertEquals("command", execDesc.parameterAliases["cmd"])
            assertEquals("yield_ms", execDesc.parameterAliases["yield_time_ms"])
            assertEquals("cwd", execDesc.parameterAliases["workdir"])
            assertEquals("MUTATING", execDesc.effectKind)
            assertEquals(CompletionImpact.ADVISORY.name, execDesc.completionImpact)
            assertTrue(provider.listTools().all { it.completionImpact == CompletionImpact.ADVISORY.name })

            val okRes = provider.callTool("exec_command", """{"command":"echo ok-0"}""", ctxA)
            assertTrue(okRes.success)
            assertNull(okRes.commitStatus)
            assertEquals(ToolOutcomeKind.COMPLETED, okRes.outcomeKind)
            val okObj = Json.parseToJsonElement(okRes.resultJson).jsonObject
            assertTrue(okObj["ok"]!!.jsonPrimitive.boolean)
            assertTrue(okObj["command_succeeded"]!!.jsonPrimitive.boolean)
            assertEquals(0, okObj["exit_code"]!!.jsonPrimitive.int)

            // Non-zero command exit is a COMPLETED tool observation with command_succeeded=false, NOT a tool failure.
            val failRes = provider.callTool("exec_command", """{"command":"echo boom >&2; exit 7"}""", ctxA)
            assertTrue(failRes.success)
            assertNull(failRes.commitStatus)
            assertEquals(ToolOutcomeKind.COMPLETED, failRes.outcomeKind)
            val obj = Json.parseToJsonElement(failRes.resultJson).jsonObject
            assertTrue(obj["ok"]!!.jsonPrimitive.boolean)
            assertFalse(obj["command_succeeded"]!!.jsonPrimitive.boolean)
            assertEquals(7, obj["exit_code"]!!.jsonPrimitive.int)
            assertTrue(obj["stderr"]!!.jsonPrimitive.content.contains("boom"))

            // Invalid cwd outside workspace is DOMAIN_REJECTED with structured code and no raw 'error' key.
            val badCwd = provider.callTool("exec_command", """{"command":"pwd","cwd":"/etc"}""", ctxA)
            assertFalse(badCwd.success)
            assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, badCwd.outcomeKind)
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, badCwd.commitStatus)
            val badObj = Json.parseToJsonElement(badCwd.resultJson).jsonObject
            assertEquals(WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE, badObj["code"]!!.jsonPrimitive.content)
            assertNull(badObj["error"])
        }
    }

    @Test
    fun isolatesProcessSessionsAcrossConversationsAndKillIsIdempotentOnExited() = runBlocking {
        val root = temp.newFolder("ws").toPath()
        DesktopProcessToolProvider(DesktopProcessManager(DesktopProcessPolicy(root))).use { provider ->
            val started = provider.callTool(
                "exec_command",
                """{"command":"sh -c 'while IFS= read -r l; do echo GOT:${'$'}l; done'","yield_ms":150,"timeout_ms":15000}""",
                ctxA,
            )
            assertTrue(started.success)
            assertNull(started.commitStatus)
            assertEquals(ToolOutcomeKind.COMPLETED, started.outcomeKind)
            val startObj = Json.parseToJsonElement(started.resultJson).jsonObject
            assertTrue(startObj["running"]!!.jsonPrimitive.boolean)
            assertEquals("null", startObj["command_succeeded"].toString())
            val sid = startObj["session_id"]!!.jsonPrimitive.content

            val listB = Json.parseToJsonElement(provider.callTool("list_processes", "{}", ctxB).resultJson).jsonObject
            assertTrue(listB["sessions"]!!.jsonArray.isEmpty())
            val crossPoll = provider.callTool("poll_process", """{"session_id":"$sid"}""", ctxB)
            assertFalse(crossPoll.success)
            assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, crossPoll.outcomeKind)
            assertFalse(provider.callTool("kill_process", """{"session_id":"$sid"}""", ctxB).success)

            val writeA = provider.callTool("write_stdin", """{"session_id":"$sid","input":"hi","append_newline":true,"yield_ms":400}""", ctxA)
            assertTrue(writeA.success)
            assertTrue(writeA.resultJson.contains("GOT:hi"))
            val killed = provider.callTool("kill_process", """{"session_id":"$sid"}""", ctxA)
            if (cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained()) {
                assertTrue(killed.success)
                assertEquals(ToolOutcomeKind.COMPLETED, killed.outcomeKind)
            } else {
                assertFalse(killed.success)
                assertEquals(ToolOutcomeKind.INDETERMINATE, killed.outcomeKind)
                assertEquals(ProcessErrorCodes.TERMINATION_UNVERIFIED, Json.parseToJsonElement(killed.resultJson).jsonObject["code"]!!.jsonPrimitive.content)
            }

            // Killing an already-exited owned session succeeds idempotently when kernel-contained (or stays fail-closed otherwise).
            val exited = provider.callTool("exec_command", """{"command":"echo quick"}""", ctxA)
            val quickSid = Json.parseToJsonElement(exited.resultJson).jsonObject["session_id"]!!.jsonPrimitive.content
            val killExited = provider.callTool("kill_process", """{"session_id":"$quickSid"}""", ctxA)
            if (cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained()) {
                assertTrue(killExited.success)
                assertEquals(ToolOutcomeKind.COMPLETED, killExited.outcomeKind)
            } else {
                assertFalse(killExited.success)
                assertEquals(ToolOutcomeKind.INDETERMINATE, killExited.outcomeKind)
            }
            assertEquals("exited", Json.parseToJsonElement(killExited.resultJson).jsonObject["status"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun utf8SplitAcrossChunksAndCursorPaginationAreNonDestructive() {
        val buf = BoundedOutputBuffer(maxRetainedChars = 64)
        val raw = "你好世界".toByteArray(StandardCharsets.UTF_8)
        buf.append(raw.copyOfRange(0, 2), 2)
        buf.append(raw.copyOfRange(2, raw.size), raw.size - 2)
        buf.finish()

        val firstRead = buf.readFrom(0L, 64)
        val secondRead = buf.readFrom(0L, 64)
        assertEquals("你好世界", firstRead.text)
        assertEquals(firstRead, secondRead)
        assertFalse(firstRead.hasMore)
        assertTrue(firstRead.complete)
        assertEquals(0L, firstRead.lostChars)

        // Pagination with bounded window + ring retention eviction tracks lostChars cleanly.
        val ring = BoundedOutputBuffer(maxRetainedChars = 40)
        val payload = (0 until 100).joinToString("") { (it % 10).toString() }
        ring.append(payload.toByteArray(StandardCharsets.UTF_8), payload.length)
        ring.finish()

        val page1 = ring.readFrom(0L, 15)
        assertEquals(60L, page1.lostChars)
        assertEquals(15, page1.text.length)
        assertTrue(page1.hasMore)
        val page2 = ring.readFrom(page1.nextOffset, 50)
        assertEquals(0L, page2.lostChars)
        assertEquals(25, page2.text.length)
        assertFalse(page2.hasMore)
        assertTrue(page2.complete)
        assertEquals(payload.takeLast(40), page1.text + page2.text)

        val err = org.junit.Assert.assertThrows(ProcessValidationException::class.java) {
            ring.readFrom(999L, 10)
        }
        assertEquals(ProcessErrorCodes.INVALID_CURSOR, err.code)
    }

    @Test
    fun concurrentPollsWithSameCursorNeverConsumeEachOthersOutputAndPaginateCleanly() = runBlocking {
        val root = temp.newFolder("ws-cursor").toPath()
        val manager = DesktopProcessManager(DesktopProcessPolicy(root, maxOutputChars = 120))
        DesktopProcessToolProvider(manager).use { provider ->
            val cmd = """python3 -c 'print("A"*260)'"""
            val first = provider.callTool("exec_command", """{"command":${Json.encodeToString(cmd)}}""", ctxA)
            assertTrue(first.success)
            val firstObj = Json.parseToJsonElement(first.resultJson).jsonObject
            val sid = firstObj["session_id"]!!.jsonPrimitive.content
            assertTrue(firstObj["has_more"]!!.jsonPrimitive.boolean)
            assertFalse(firstObj["output_complete"]!!.jsonPrimitive.boolean)

            // Two concurrent polls from cursor 0:0 must return identical stdout!
            val (p1, p2) = listOf(
                async(Dispatchers.IO) { provider.callTool("poll_process", """{"session_id":"$sid","wait_ms":0}""", ctxA) },
                async(Dispatchers.IO) { provider.callTool("poll_process", """{"session_id":"$sid","wait_ms":0}""", ctxA) },
            ).awaitAll()
            val o1 = Json.parseToJsonElement(p1.resultJson).jsonObject
            val o2 = Json.parseToJsonElement(p2.resultJson).jsonObject
            assertEquals(o1["stdout"], o2["stdout"])
            assertEquals(o1["next_cursor"], o2["next_cursor"])

            // Page through remaining output via next_cursor until output_complete == true
            val collected = StringBuilder(firstObj["stdout"]!!.jsonPrimitive.content)
            var cursor = firstObj["next_cursor"]!!.jsonPrimitive.content
            var guard = 0
            while (guard++ < 10) {
                val next = provider.callTool("poll_process", """{"session_id":"$sid","cursor":"$cursor","wait_ms":0}""", ctxA)
                assertTrue(next.success)
                val obj = Json.parseToJsonElement(next.resultJson).jsonObject
                collected.append(obj["stdout"]!!.jsonPrimitive.content)
                cursor = obj["next_cursor"]!!.jsonPrimitive.content
                if (obj["output_complete"]!!.jsonPrimitive.boolean) break
            }
            assertEquals("A".repeat(260) + "\n", collected.toString())

            // Out-of-range cursor returns structured INVALID_CURSOR domain rejection
            val bad = provider.callTool("poll_process", """{"session_id":"$sid","cursor":"99999:0","wait_ms":0}""", ctxA)
            assertFalse(bad.success)
            assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, bad.outcomeKind)
            assertEquals(ProcessErrorCodes.INVALID_CURSOR, Json.parseToJsonElement(bad.resultJson).jsonObject["code"]!!.jsonPrimitive.content)
        }
    }

    @Test(timeout = 10000)
    fun invalidCursorIsRejectedBeforeStdinOrKillMutatesProcess() = runBlocking {
        val root = temp.newFolder("ws-precheck").toPath()
        DesktopProcessToolProvider(DesktopProcessManager(DesktopProcessPolicy(root))).use { provider ->
            val started = provider.callTool(
                "exec_command",
                """{"command":"sh -c 'IFS= read -r l; echo RECEIVED:${'$'}l; sleep 5'","yield_ms":100,"timeout_ms":10000}""",
                ctxA,
            )
            val sid = Json.parseToJsonElement(started.resultJson).jsonObject["session_id"]!!.jsonPrimitive.content

            val badWrite = provider.callTool(
                "write_stdin",
                """{"session_id":"$sid","input":"abc","append_newline":true,"cursor":"99999:0"}""",
                ctxA,
            )
            assertFalse(badWrite.success)
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, badWrite.commitStatus)
            assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, badWrite.outcomeKind)
            assertEquals(ProcessErrorCodes.INVALID_CURSOR, Json.parseToJsonElement(badWrite.resultJson).jsonObject["code"]!!.jsonPrimitive.content)

            val badKill = provider.callTool("kill_process", """{"session_id":"$sid","cursor":"99999:0"}""", ctxA)
            assertFalse(badKill.success)
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, badKill.commitStatus)
            assertEquals(ProcessErrorCodes.INVALID_CURSOR, Json.parseToJsonElement(badKill.resultJson).jsonObject["code"]!!.jsonPrimitive.content)

            val pollAfter = provider.callTool("poll_process", """{"session_id":"$sid","wait_ms":100}""", ctxA)
            val pollObj = Json.parseToJsonElement(pollAfter.resultJson).jsonObject
            assertTrue("Process must still be running after rejected kill", pollObj["running"]!!.jsonPrimitive.boolean)
            assertFalse("Stdin must not have been delivered on rejected cursor", pollObj["stdout"]!!.jsonPrimitive.content.contains("RECEIVED:abc"))

            val finalKill = provider.callTool("kill_process", """{"session_id":"$sid"}""", ctxA)
            if (cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained()) {
                assertTrue(finalKill.success)
            } else {
                assertEquals(ToolOutcomeKind.INDETERMINATE, finalKill.outcomeKind)
            }
        }
    }

    @Test(timeout = 10000)
    fun encodedJsonBudgetStaysUnderOffloadLimitAndSurrogateMidCursorIsRejected() = runBlocking {
        val buf = BoundedOutputBuffer(64)
        val emoji = "😀x".toByteArray(StandardCharsets.UTF_8)
        buf.append(emoji, emoji.size)
        buf.finish()
        val splitErr = org.junit.Assert.assertThrows(ProcessValidationException::class.java) { buf.readFrom(1L, 10) }
        assertEquals(ProcessErrorCodes.INVALID_CURSOR, splitErr.code)
        assertEquals("😀x", buf.readFrom(0L, 10).text)
        assertEquals("x", buf.readFrom(2L, 10).text)

        val root = temp.newFolder("ws-nul").toPath()
        DesktopProcessToolProvider(DesktopProcessManager(DesktopProcessPolicy(root))).use { provider ->
            val res = provider.callTool(
                "exec_command",
                """{"command":"python3 -c 'import sys; sys.stdout.buffer.write(b\"\\x00\"*6000)'"}""",
                ctxA,
            )
            assertTrue(res.success)
            assertTrue("Serialized JSON must stay safely under SDK 32 KiB offload limit, was ${res.resultJson.length}", res.resultJson.length < 24_000)
            val obj = Json.parseToJsonElement(res.resultJson).jsonObject
            assertTrue(obj["has_more"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun cancellationKillsDescendantSubprocessTree() = runBlocking {
        val root = temp.newFolder("ws").toPath()
        val pidFile = root.resolve("grandchild.pid")
        val manager = DesktopProcessManager(DesktopProcessPolicy(root))
        try {
            val job = async(Dispatchers.IO) {
                manager.execCommand(
                    ownerSessionId = "s1",
                    command = "sh -c 'sleep 30 & echo $! > ${pidFile.toAbsolutePath()}; wait'",
                    yieldMillis = 5_000L,
                    timeoutMillis = 30_000L,
                )
            }
            var waited = 0
            while (!Files.exists(pidFile) && waited < 40) {
                delay(50L)
                waited++
            }
            val grandchildPid = Files.readString(pidFile).trim().toLong()
            job.cancel()
            var sawCancel = false
            try {
                job.await()
            } catch (_: CancellationException) {
                sawCancel = true
            }
            assertTrue(sawCancel)
            val alive = ProcessHandle.of(grandchildPid).map { it.isAlive }.orElse(false)
            assertFalse("Descendant PID $grandchildPid should be dead after cancellation", alive)
        } finally {
            manager.close()
        }
    }

    @Test(timeout = 10000) fun partialStdinIsIndeterminateEvenWhenChildExitsSuccessfully() = runBlocking {
        val root = temp.newFolder().toPath()
        val manager = DesktopProcessManager(DesktopProcessPolicy(root))
        DesktopProcessToolProvider(manager).use { provider ->
            val proc = manager.execCommand(ctxA.sessionId,
                """exec python3 -c 'import os; open("byte","wb").write(os.read(0, 1)); os.close(0)'""", yieldMillis = 50)
            val input = "x".repeat(2_000_000)
            val result = provider.callTool("write_stdin",
                """{"session_id":"${proc.sessionId}","input":"$input","yield_ms":3000}""", ctxA)
            assertFalse(result.success)
            assertEquals(RuntimeCommitStatus.UNKNOWN, result.commitStatus)
            assertEquals(ToolOutcomeKind.INDETERMINATE, result.outcomeKind)
            val obj = Json.parseToJsonElement(result.resultJson).jsonObject
            assertEquals(ProcessErrorCodes.STDIN_UNCERTAIN, obj["code"]!!.jsonPrimitive.content)
            assertTrue(result.resultJson.contains("UNCERTAIN_AFTER_START"))
            assertEquals("x", Files.readString(root.resolve("byte")))
        }
    }

    @Test fun undispatchedStdinAfterExitIsDomainRejectedNotCommitted() = runBlocking {
        val manager = DesktopProcessManager(DesktopProcessPolicy(temp.newFolder().toPath()))
        DesktopProcessToolProvider(manager).use { provider ->
            val proc = manager.execCommand(ctxA.sessionId, "exit 0")
            assertEquals("exited", proc.status)
            val result = provider.callTool("write_stdin", """{"session_id":"${proc.sessionId}","input":"x"}""", ctxA)
            assertFalse(result.success)
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, result.commitStatus)
            assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, result.outcomeKind)
            val obj = Json.parseToJsonElement(result.resultJson).jsonObject
            assertEquals(ProcessErrorCodes.STDIN_NOT_DELIVERED, obj["code"]!!.jsonPrimitive.content)
            assertTrue(result.resultJson.contains("NOT_STARTED"))
        }
    }

    @Test fun capacityIsReleasedOnlyAfterTermination() = runBlocking {
        val policy = DesktopProcessPolicy(temp.newFolder().toPath(), maxConcurrentSessions = 1)
        DesktopProcessManager(policy).use { manager ->
            val first = manager.execCommand("owner", "sleep 30", yieldMillis = 50)
            assertTrue(runCatching { manager.execCommand("owner", "true") }.isFailure)
            assertEquals(cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained(), manager.kill("owner", first.sessionId).terminationVerified)
            assertEquals(0, manager.execCommand("owner", "true").exitCode)
        }
    }

    @Test fun pollIsReadOnlyObservationAndTerminationStatusIsStable() = runBlocking {
        val root = temp.newFolder().toPath()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { DesktopProcessPolicy(root, maxOutputChars = 63) }
        val manager = DesktopProcessManager(DesktopProcessPolicy(root))
        DesktopProcessToolProvider(manager).use { provider ->
            val snap = manager.execCommand(ctxA.sessionId, "exit 7")
            val result = provider.callTool("poll_process", """{"session_id":"${snap.sessionId}"}""", ctxA)
            val json = Json.parseToJsonElement(result.resultJson).jsonObject
            assertTrue("poll_process observation succeeded even for exit 7", result.success)
            assertEquals(ToolOutcomeKind.COMPLETED, result.outcomeKind)
            assertEquals("false", json["command_succeeded"].toString())
            assertEquals("true", json["exited"].toString())
            assertEquals("7", json["exit_code"].toString())
            assertEquals(snap.terminationVerified.toString(), json["termination_verified"].toString())
            manager.killSessionsFor(ctxA.sessionId)
            assertTrue(runCatching { manager.execCommand(ctxA.sessionId, "true") }.isFailure)
            manager.openConversation(ctxA.sessionId)
            assertEquals(0, manager.execCommand(ctxA.sessionId, "true").exitCode)
        }
    }

    @Test(timeout = 10000) fun blockedPipeDoesNotBlockKillAndQueuedWritesExpireBeforeDispatch() = runBlocking {
        val root = temp.newFolder().toPath()
        val manager = DesktopProcessManager(DesktopProcessPolicy(root))
        DesktopProcessToolProvider(manager).use { provider ->
            val proc = manager.execCommand(ctxA.sessionId, "sleep 30", yieldMillis = 100)
            suspend fun write(input: String) = provider.callTool(
                "write_stdin",
                """{"session_id":"${proc.sessionId}","input":"$input","yield_ms":200}""", ctxA,
            )
            val firstWrite = write("x".repeat(2_000_000))
            assertEquals(RuntimeCommitStatus.UNKNOWN, firstWrite.commitStatus)
            assertEquals(ToolOutcomeKind.INDETERMINATE, firstWrite.outcomeKind)
            val secondWrite = write("queued")
            assertEquals(RuntimeCommitStatus.NOT_COMMITTED, secondWrite.commitStatus)
            assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, secondWrite.outcomeKind)
            val killed = manager.kill(ctxA.sessionId, proc.sessionId)
            assertEquals(cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained(), killed.terminationVerified)
            assertEquals(killed.terminationVerified, manager.poll(ctxA.sessionId, proc.sessionId).terminationVerified)
        }
    }

    @Test(timeout = 10000) fun shutdownAndDeletionWaitForAdmittedSpawn() = runBlocking {
        for (delete in listOf(false, true)) {
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val blockedEnv = object : AbstractMap<String, String>() {
                override val entries: Set<Map.Entry<String, String>>
                    get() {
                        entered.countDown()
                        release.await()
                        return emptySet()
                    }
            }
            val manager = DesktopProcessManager(DesktopProcessPolicy(temp.newFolder().toPath(), baseExtraEnv = blockedEnv))
            val exec = async(Dispatchers.IO) { manager.execCommand("owner", "sleep 30") }
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val started = java.util.concurrent.CountDownLatch(1)
            val cleanup = async(Dispatchers.IO) {
                started.countDown()
                if (delete) manager.killSessionsFor("owner") else manager.close()
            }
            started.await()
            release.countDown()
            cleanup.await()
            assertTrue(manager.listSessions("owner").isEmpty())
            assertEquals("killed", exec.await().status)
            manager.close()
        }
    }

    @Test fun processGroupSurvivesLeaderExitOnlyUntilCleanup() = runBlocking {
        val root = temp.newFolder().toPath()
        DesktopProcessManager(DesktopProcessPolicy(root)).use { manager ->
            manager.execCommand("owner", "sleep 30 </dev/null >/dev/null 2>&1 & echo $! > child")
            val pid = Files.readString(root.resolve("child")).trim().toLong()
            val stat = java.nio.file.Path.of("/proc/$pid/stat")
            assertTrue(!Files.exists(stat) || Files.readString(stat).contains(") Z "))
        }
    }

    @Test(timeout = 15000) fun synchronousFirstDefaultsStreamingPollAndActiveBackgroundVisibility() = runBlocking {
        val root = temp.newFolder().toPath()
        val policy = DesktopProcessPolicy(root)
        assertEquals(120_000L, policy.defaultYieldMillis)
        assertEquals(300_000L, policy.defaultTimeoutMillis)
        DesktopProcessToolProvider(DesktopProcessManager(policy)).use { provider ->
            assertStreamingPollWaitsThroughOutput(provider)
            assertHeadlessMutationTracking(provider, root)
            assertCheckpointTrackedExec(root)
            assertActiveBackgroundVisibility(provider)
        }
    }

    private suspend fun assertStreamingPollWaitsThroughOutput(provider: DesktopProcessToolProvider) {
        val started = provider.callTool(
            "exec_command",
            """{"command":"for i in 1 2 3 4; do echo line_${'$'}i; sleep 0.08; done","yield_ms":60}""",
            ctxA,
        )
        val sJson = Json.parseToJsonElement(started.resultJson).jsonObject
        assertEquals("running", sJson["status"]?.jsonPrimitive?.content)
        assertTrue("running snapshot must include actionable hint", sJson["hint"]?.jsonPrimitive?.content.orEmpty().contains("poll_process"))
        val polled = provider.callTool(
            "poll_process",
            """{"session_id":"${sJson["session_id"]!!.jsonPrimitive.content}","wait_ms":4000,"cursor":"${sJson["next_cursor"]!!.jsonPrimitive.content}"}""",
            ctxA,
        )
        val pJson = Json.parseToJsonElement(polled.resultJson).jsonObject
        assertEquals("exited", pJson["status"]?.jsonPrimitive?.content)
        assertEquals("0", pJson["exit_code"].toString())

        val stream2 = provider.callTool(
            "exec_command",
            """{"command":"for i in 1 2 3 4 5; do echo tick_${'$'}i; sleep 0.12; done","yield_ms":50}""",
            ctxA,
        )
        val s2Json = Json.parseToJsonElement(stream2.resultJson).jsonObject
        assertEquals("running", s2Json["status"]?.jsonPrimitive?.content)
        Thread.sleep(160)
        val p2 = provider.callTool(
            "poll_process",
            """{"session_id":"${s2Json["session_id"]!!.jsonPrimitive.content}","wait_ms":4000,"cursor":"${s2Json["next_cursor"]!!.jsonPrimitive.content}"}""",
            ctxA,
        )
        val p2Json = Json.parseToJsonElement(p2.resultJson).jsonObject
        assertEquals("Delayed poll with unread streaming bytes must wait through stream to exit", "exited", p2Json["status"]?.jsonPrimitive?.content)
        assertEquals("0", p2Json["exit_code"].toString())
    }

    private suspend fun assertHeadlessMutationTracking(provider: DesktopProcessToolProvider, root: java.nio.file.Path) {
        val headlessGen = provider.callTool("exec_command", """{"command":"echo headless > headless_out.txt"}""", ctxA)
        assertFalse("Headless exec_command must omit workspace_mutated", Json.parseToJsonElement(headlessGen.resultJson).jsonObject.containsKey("workspace_mutated"))

        val headlessTrackedPolicy = DesktopProcessPolicy(
            workspaceRoot = root,
            defaultYieldMillis = 4_000L,
            trackWorkspaceMutationsWithoutCheckpoints = true,
        )
        DesktopProcessToolProvider(DesktopProcessManager(headlessTrackedPolicy, checkpointManager = null)).use { trackedHeadless ->
            val mut = trackedHeadless.callTool("exec_command", """{"command":"echo mut > headless_mut.txt"}""", ctxA)
            val mutJson = Json.parseToJsonElement(mut.resultJson).jsonObject
            assertEquals("true", mutJson["workspace_mutated"].toString())
            assertTrue(mutJson["mutated_files"].toString().contains("headless_mut.txt"))
            assertTrue(mutJson["mutatedPaths"].toString().contains("headless_mut.txt"))
            val expectedVerified = cc.noharry.bothy.desktop.process.ProcessTreeKiller.willBeKernelContained().toString()
            assertEquals(expectedVerified, mutJson["termination_verified"].toString())
            assertEquals(expectedVerified, mutJson["terminationVerified"].toString())
        }
    }

    private suspend fun assertActiveBackgroundVisibility(provider: DesktopProcessToolProvider) {
        val bg = provider.callTool("exec_command", """{"command":"sleep 10","yield_ms":60}""", ctxA)
        val bgSid = Json.parseToJsonElement(bg.resultJson).jsonObject["session_id"]!!.jsonPrimitive.content
        try {
            val fg = provider.callTool("exec_command", """{"command":"echo fg_ok"}""", ctxA)
            val fgJson = Json.parseToJsonElement(fg.resultJson).jsonObject
            assertEquals("exited", fgJson["status"]?.jsonPrimitive?.content)
            assertTrue(
                "Foreground exec_command must surface still-running sibling background sessions",
                fgJson["active_background_sessions"].toString().contains(bgSid),
            )
        } finally {
            provider.callTool("kill_process", """{"session_id":"$bgSid"}""", ctxA)
        }
    }

    private suspend fun assertCheckpointTrackedExec(root: java.nio.file.Path) {
        val cpGuard = cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard(root)
        val cpMgr = cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager(
            pathGuard = cpGuard,
            checkpointRoot = temp.newFolder("cp-proc-mut").toPath(),
            excludedRoots = setOf(root.parent),
        )
        DesktopProcessToolProvider(
            DesktopProcessManager(
                policy = DesktopProcessPolicy(workspaceRoot = root, defaultYieldMillis = 4_000L, quickIndexExcludedRoots = setOf(root.parent)),
                pathGuard = cpGuard,
                checkpointManager = cpMgr,
            ),
        ).use { trackedProvider ->
            val gen = trackedProvider.callTool("exec_command", """{"command":"echo generated > gen_out.txt"}""", ctxA)
            val genJson = Json.parseToJsonElement(gen.resultJson).jsonObject
            assertEquals("true", genJson["workspace_mutated"].toString())
            val ro = trackedProvider.callTool("exec_command", """{"command":"cat gen_out.txt"}""", ctxA)
            val roJson = Json.parseToJsonElement(ro.resultJson).jsonObject
            assertEquals("false", roJson["workspace_mutated"].toString())
            if (!com.sun.jna.Platform.isWindows()) {
                val chmodRes = trackedProvider.callTool("exec_command", """{"command":"chmod 755 gen_out.txt"}""", ctxA)
                val chmodJson = Json.parseToJsonElement(chmodRes.resultJson).jsonObject
                assertEquals("Permission-only edit must report workspace_mutated=true", "true", chmodJson["workspace_mutated"].toString())
            }
        }
    }

    @Test fun newlyCreatedWorkspaceFilesUseStandardPermissionsWhilePrivateFilesPreserve0600() {
        if (com.sun.jna.Platform.isWindows()) return
        val root = temp.newFolder().toPath()
        val guard = cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard(root)
        val editor = cc.noharry.bothy.desktop.tools.patch.WorkspaceFileEditor(guard)
        // Brand-new workspace file MUST NOT be forced to 0600 (should match standard umask creation).
        val probe = root.resolve("umask-probe.txt")
        Files.writeString(probe, "probe")
        val expectedPerms = Files.getPosixFilePermissions(probe)
        editor.writeFile("created.cpp", "int main() { return 0; }\n")
        val createdPerms = Files.getPosixFilePermissions(root.resolve("created.cpp"))
        assertEquals("Brand-new workspace file should match standard OS umask permissions", expectedPerms, createdPerms)

        // Nested parent directories created for new deliverables MUST also match standard umask (NOT 0700!).
        val probeDir = root.resolve("umask-probe-dir")
        Files.createDirectory(probeDir)
        val expectedDirPerms = Files.getPosixFilePermissions(probeDir)
        editor.writeFile("nested/sub/deliverable.txt", "visible\n")
        assertEquals("Nested parent dir must use standard umask permissions (not 0700)", expectedDirPerms, Files.getPosixFilePermissions(root.resolve("nested")))
        assertEquals("Nested child dir must use standard umask permissions (not 0700)", expectedDirPerms, Files.getPosixFilePermissions(root.resolve("nested/sub")))
        assertEquals("Nested file must use standard umask permissions", expectedPerms, Files.getPosixFilePermissions(root.resolve("nested/sub/deliverable.txt")))

        // Existing 0600 file MUST strictly retain 0600 across overwrite/edit!
        val secretFile = root.resolve("private.key")
        Files.writeString(secretFile, "old-secret\n")
        val perms0600 = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
        Files.setPosixFilePermissions(secretFile, perms0600)
        editor.writeFile("private.key", "new-secret\n")
        assertEquals("Existing 0600 file must keep 0600 permissions", perms0600, Files.getPosixFilePermissions(secretFile))
    }

    @Test(timeout = 15000) fun pollUntilExitIgnoresIntermittentQuietGapsWhileUntilOutputReturnsPromptly() = runBlocking {
        val root = temp.newFolder().toPath()
        DesktopProcessToolProvider(DesktopProcessManager(DesktopProcessPolicy(root))).use { provider ->
            val started = provider.callTool(
                "exec_command",
                """{"command":"echo step1; sleep 0.75; echo step2; sleep 0.75; echo done","yield_ms":80}""",
                ctxA,
            )
            val sJson = Json.parseToJsonElement(started.resultJson).jsonObject
            assertEquals("running", sJson["status"]?.jsonPrimitive?.content)
            val sid = sJson["session_id"]!!.jsonPrimitive.content
            val cursor = sJson["next_cursor"]!!.jsonPrimitive.content
            val polled = provider.callTool("poll_process", """{"session_id":"$sid","wait_ms":5000,"cursor":"$cursor"}""", ctxA)
            val pJson = Json.parseToJsonElement(polled.resultJson).jsonObject
            assertEquals("exited", pJson["status"]?.jsonPrimitive?.content)
            assertEquals("0", pJson["exit_code"].toString())
            val compact = polled.modelContent.orEmpty()
            assertTrue("Compact modelContent must include status header", compact.startsWith("[$sid exited code=0"))
            assertTrue("Compact modelContent must include unescaped stdout", compact.contains("done"))
            assertFalse("Compact modelContent must not duplicate terminationVerified", compact.contains("terminationVerified"))

            assertUntilOutputReturnsPromptly(provider)
        }
    }

    private suspend fun assertUntilOutputReturnsPromptly(provider: DesktopProcessToolProvider) {
        val interactive = provider.callTool(
            "exec_command",
            """{"command":"echo ready_prompt; sleep 8","yield_ms":80}""",
            ctxA,
        )
        val isid = Json.parseToJsonElement(interactive.resultJson).jsonObject["session_id"]!!.jsonPrimitive.content
        try {
            val t0 = System.nanoTime()
            val ipoll = provider.callTool(
                "poll_process",
                """{"session_id":"$isid","wait_ms":5000,"wait_mode":"until_output","cursor":"0:0"}""",
                ctxA,
            )
            val elapsedMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
            val ipJson = Json.parseToJsonElement(ipoll.resultJson).jsonObject
            assertEquals("running", ipJson["status"]?.jsonPrimitive?.content)
            assertTrue("until_output must wake promptly after 500ms quiet (took ${elapsedMs}ms)", elapsedMs < 2500L)
        } finally {
            provider.callTool("kill_process", """{"session_id":"$isid"}""", ctxA)
        }
    }

    @Test(timeout = 15000)
    fun preserveDetachedDaemonsKeepsBackgroundServicesAliveAcrossExitAndCloseAndUsesBash() = runBlocking {
        if ("win" in System.getProperty("os.name").orEmpty().lowercase()) return@runBlocking
        val root = temp.newFolder("ws-daemon").toPath()
        val pidFile = root.resolve("daemon.pid")
        var daemonPid: Long? = null
        try {
            DesktopProcessToolProvider(
                DesktopProcessManager(DesktopProcessPolicy(root, preserveDetachedDaemons = true)),
            ).use { provider ->
                // Bash features (pipefail + [[ ... ]]) must work when bash is installed.
                if (Files.isExecutable(java.nio.file.Path.of("/bin/bash")) || Files.isExecutable(java.nio.file.Path.of("/usr/bin/bash"))) {
                    val bashRes = provider.callTool(
                        "exec_command",
                        """{"command":"set -euo pipefail; [[ 'nginx-ok' == nginx* ]] && echo BASH_OK"}""",
                        ctxA,
                    )
                    val bashObj = Json.parseToJsonElement(bashRes.resultJson).jsonObject
                    assertEquals(0, bashObj["exit_code"]!!.jsonPrimitive.int)
                    assertTrue(bashObj["stdout"]!!.jsonPrimitive.content.contains("BASH_OK"))
                }

                // Detached daemon spawned by a naturally-exiting command MUST survive command exit AND manager.close().
                val cmd = "setsid /bin/sh -c 'echo \$\$ > \"${pidFile.toAbsolutePath()}\"; exec sleep 30' </dev/null >/dev/null 2>&1 & while [ ! -s \"${pidFile.toAbsolutePath()}\" ]; do sleep 0.02; done"
                val res = provider.callTool("exec_command", """{"command":${Json.encodeToString(cmd)}}""", ctxA)
                val obj = Json.parseToJsonElement(res.resultJson).jsonObject
                assertEquals("exited", obj["status"]!!.jsonPrimitive.content)
                assertEquals(0, obj["exit_code"]!!.jsonPrimitive.int)
                daemonPid = Files.readString(pidFile).trim().toLongOrNull()
                val spawnedPid = requireNotNull(daemonPid) { "Detached daemon PID must be written to pidFile" }
                assertTrue("Detached daemon PID must stay alive after exec_command exits", ProcessHandle.of(spawnedPid).map { it.isAlive }.orElse(false))

                // Explicit kill_process on a running foreground session must succeed cleanly (no false TERMINATION_UNVERIFIED).
                val fg = provider.callTool("exec_command", """{"command":"sleep 30","yield_ms":80}""", ctxA)
                val fgSid = Json.parseToJsonElement(fg.resultJson).jsonObject["session_id"]!!.jsonPrimitive.content
                val killed = provider.callTool("kill_process", """{"session_id":"$fgSid"}""", ctxA)
                assertTrue("Explicit kill_process must succeed in preserveDetachedDaemons mode: ${killed.resultJson}", killed.success)
                assertEquals(ToolOutcomeKind.COMPLETED, killed.outcomeKind)
            }
            // Must STILL be alive after DesktopProcessManager.close() finishes!
            val survivingPid = requireNotNull(daemonPid)
            assertTrue(
                "Detached daemon must survive DesktopProcessManager.close()",
                ProcessHandle.of(survivingPid).map { it.isAlive }.orElse(false),
            )
        } finally {
            daemonPid?.let { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        }
    }
}
