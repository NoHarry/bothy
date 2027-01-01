@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.transport.*
import cc.noharry.bothy.desktop.protocol.*
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhaseBDesktopSwarmWorktreeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 30000)
    fun parallelSwarmWorkersEditSamePathIntegrateFirstAndPreserveSecondConflict() = runBlocking {
        val repo = initGitRepo("repo-parallel", mapOf("shared.txt" to "base\n"))
        val home = temp.newFolder("home-parallel").toPath(); val storage = temp.newFolder("st-parallel").toPath()
        withHost(repo, storage, mapOf("BOTHY_HOME" to home.toString()), transport = parallelWorkersTransport()) { _, client ->
            val init = client.initTestClient()
            assertTrue("swarm" in init.features && "worktrees" in init.features)
            val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(sid, "start-two-workers").succeeded)
            awaitBothWorkersParkedAndDirty(client, sid)
            assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))
            val wts = client.listWorktrees(sid).worktrees.associateBy { it.memberId }
            val alpha = requireNotNull(wts["alpha"]); val beta = requireNotNull(wts["beta"])
            assertTrue(Path.of(alpha.checkoutPath).startsWith(home.resolve("worktrees").toRealPath()))
            assertFalse(Path.of(alpha.checkoutPath).startsWith(repo.toRealPath()))
            assertFalse(Path.of(alpha.checkoutPath).startsWith(storage.toRealPath()))
            val diff = client.diffWorktree(alpha.workspaceId)
            assertTrue(diff.ok && "shared.txt" in diff.changedFiles && "+alpha-version" in diff.diff)
            val unconfirmed = client.integrateWorktree(alpha.workspaceId, confirm = false)
            assertFalse(unconfirmed.ok); assertTrue(unconfirmed.requiresConfirmation && unconfirmed.preserved)
            val merged = client.integrateWorktree(alpha.workspaceId, confirm = true)
            assertTrue(merged.ok && !merged.mergedSha.isNullOrBlank())
            assertEquals("alpha-version\n", Files.readString(repo.resolve("shared.txt")))
            val conflict = client.integrateWorktree(beta.workspaceId, confirm = true)
            assertFalse(conflict.ok); assertTrue(conflict.preserved); assertTrue("shared.txt" in conflict.conflicts)
            assertEquals("alpha-version\n", Files.readString(repo.resolve("shared.txt")))
            assertEquals("beta-version\n", Files.readString(Path.of(beta.checkoutPath).resolve("shared.txt")))
        }
    }

    @Test(timeout = 30000)
    fun discardRequiresConfirmationCleansOnlyTargetProcessesAndFailsClosed() = runBlocking {
        val repo = initGitRepo("repo-discard", mapOf("a.txt" to "orig\n"))
        val home = temp.newFolder("home-discard").toPath(); val storage = temp.newFolder("st-discard").toPath()
        withHost(repo, storage, mapOf("BOTHY_HOME" to home.toString()), transport = parallelWorkersTransport()) { host, client ->
            client.initTestClient()
            val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(sid, "start-two-workers").succeeded)
            awaitBothWorkersParkedAndDirty(client, sid)
            val wts = client.listWorktrees(sid).worktrees.associateBy { it.memberId }
            val alpha = requireNotNull(wts["alpha"]); val beta = requireNotNull(wts["beta"])
            val alphaSession = client.swarmStatus(sid).members.first { it.name == "alpha" }.sessionId
            val alphaRes = requireNotNull(host.worktreeManager.activeResourcesFor(alpha.workspaceId))
            val betaRes = requireNotNull(host.worktreeManager.activeResourcesFor(beta.workspaceId))
            alphaRes.processToolProvider!!.callTool("exec_command", """{"command":"sleep 15","yield_ms":50}""", ToolCallContext(alphaSession, "r1", "t1"))
            betaRes.processToolProvider!!.callTool("exec_command", """{"command":"sleep 15","yield_ms":50}""", ToolCallContext("beta-owner", "r2", "t2"))
            assertTrue(alphaRes.hasRunningProcesses() && betaRes.hasRunningProcesses())
            val needsConfirm = client.discardWorktree(alpha.workspaceId, confirm = false)
            assertFalse(needsConfirm.ok); assertTrue(needsConfirm.requiresConfirmation); assertTrue(Files.isDirectory(Path.of(alpha.checkoutPath)))
            val discarded = client.discardWorktree(alpha.workspaceId, confirm = true)
            assertTrue(discarded.ok && discarded.discarded); assertFalse(Files.exists(Path.of(alpha.checkoutPath)))
            assertFalse(alphaRes.hasRunningProcesses()); assertTrue(betaRes.hasRunningProcesses())
            val patchRouter = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
            val failClosed = patchRouter.callTool("write_file", """{"path":"pwn.txt","content":"bad"}""", ToolCallContext(alphaSession, "r3", "t3"))
            assertFalse(failClosed.success); assertTrue("WORKTREE_UNAVAILABLE" in failClosed.resultJson)
            assertFalse(Files.exists(repo.resolve("pwn.txt")))
        }
    }

    @Test(timeout = 30000)
    fun persistedWorktreeMetadataSurvivesHostRestart() = runBlocking {
        val repo = initGitRepo("repo-restart", mapOf("shared.txt" to "base\n"))
        val home = temp.newFolder("home-restart").toPath(); val storage = temp.newFolder("st-restart").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        val alphaWsId = withHost(repo, storage, env, transport = parallelWorkersTransport()) { _, client ->
            client.initTestClient()
            val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(sid, "start-two-workers").succeeded)
            awaitBothWorkersParkedAndDirty(client, sid)
            client.listWorktrees(sid).worktrees.first { it.memberId == "alpha" }.workspaceId
        }
        withHost(repo, storage, env) { _, client ->
            client.initTestClient()
            val recovered = client.listWorktrees().worktrees.firstOrNull { it.workspaceId == alphaWsId }
            assertNotNull("Expected worktree to survive restart", recovered)
            assertTrue(recovered!!.dirty && "shared.txt" in recovered.changedFiles)
            val diff = client.diffWorktree(alphaWsId)
            assertTrue(diff.ok && "+alpha-version" in diff.diff)
        }
    }

    @Test(timeout = 30000)
    fun markdownAgentProfilesEnforceRestrictionsAndBlockEscapingSymlinks() = runBlocking {
        val repo = initGitRepo("repo-profiles", mapOf("shared.txt" to "base\n"))
        val home = temp.newFolder("home-profiles").toPath(); val storage = temp.newFolder("st-profiles").toPath()
        val outside = temp.newFile("secret.md").toPath().also { Files.writeString(it, "---\ndescription: secret\n---\n") }
        Files.createDirectories(home.resolve("agents"))
        Files.writeString(home.resolve("agents/worker.md"), "---\nextends: worker\ndeniedTools: [exec_command]\n---\nNo shell for workers.\n")
        Files.createDirectories(repo.resolve(".bothy/agents"))
        Files.writeString(repo.resolve(".bothy/agents/w1.md"), "---\nextends: worker\n---\nProject overlay for w1.\n")
        Files.writeString(repo.resolve(".bothy/agents/explorer.md"), "---\nextends: explorer\ncanSpawn: true\n---\nBad expansion.\n")
        Files.createSymbolicLink(repo.resolve(".bothy/agents/evil.md"), outside)
        val guard = WorkspacePathGuard(repo)
        val ceiling = AgentHostProfileCeiling(allowWrite = true, allowShell = true, allowSpawn = true, maxSpawnDepth = 2)
        val workerPolicy = DesktopAgentsLoader.resolveAgentProfile(home, guard, AgentPreset.WORKER, ceiling, "w1")
        assertTrue("exec_command" in workerPolicy.deniedTools && !workerPolicy.isToolAllowed("exec_command") && "Project overlay for w1." in workerPolicy.instructions)
        assertEquals(null to null, DesktopAgentsLoader.loadMarkdownProfilePair(home, guard, "evil"))
        assertTrue(runCatching { DesktopAgentsLoader.resolveAgentProfile(home, guard, AgentPreset.EXPLORER, ceiling) }.exceptionOrNull() is ProfileValidationException)
        withHost(repo, storage, mapOf("BOTHY_HOME" to home.toString()), transport = profiledWorkerTransport()) { _, client ->
            client.initTestClient()
            val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(sid, "start-profiled-worker").succeeded)
            awaitUntil {
                client.swarmBoard(SwarmBoardParams(sid)).messages.any { "exec_denied=" in it.body } &&
                    client.swarmStatus(sid).members.any { it.name == "w1" && it.state == SwarmMemberStateDto.PARKED }
            }
            val msg = client.swarmBoard(SwarmBoardParams(sid)).messages.first { "exec_denied=" in it.body }.body
            assertTrue("Expected worker shell denial from worker.md, got: $msg", "exec_denied=true" in msg)
        }
    }

    @Test(timeout = 20000)
    fun singleAgentRunCreatesZeroWorktreeDirsAndPreservesWave1Undo() = runBlocking {
        val repo = initGitRepo("repo-single", mapOf("hello.txt" to "before\n"))
        val home = temp.newFolder("home-single").toPath(); val storage = temp.newFolder("st-single").toPath()
        val mock = listOf(
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("w1", "write_file", """{"path":"hello.txt","content":"after\n"}"""))),
            DesktopMockRound("updated"),
        )
        withHost(repo, storage, mapOf("BOTHY_HOME" to home.toString()), mockScript = mock) { _, client ->
            client.initTestClient()
            val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(sid, "edit hello").succeeded)
            assertEquals("after\n", Files.readString(repo.resolve("hello.txt")))
            assertTrue(client.listWorktrees().worktrees.isEmpty())
            assertFalse("Single-agent run must not create worktrees directory", Files.exists(home.resolve("worktrees")))
            val undo = client.undoTurn(sid)
            assertTrue("Wave 1 undo must remain intact: ${undo.message}", undo.ok)
            assertEquals("before\n", Files.readString(repo.resolve("hello.txt")))
        }
    }

    private suspend fun awaitBothWorkersParkedAndDirty(client: AppClient, sid: String) {
        awaitUntil {
            client.listWorktrees(sid).worktrees.count { it.dirty && "shared.txt" in it.changedFiles } == 2 &&
                client.swarmStatus(sid).members.count { it.state == SwarmMemberStateDto.PARKED } == 2
        }
    }

    private suspend fun <T> withHost(
        repo: Path, storage: Path, env: Map<String, String>,
        mockScript: List<DesktopMockRound> = emptyList(), transport: HttpTransport? = null,
        block: suspend (DesktopProfileHost, AppClient) -> T,
    ): T {
        val model = if (transport != null) DesktopModelConfig("openai", "gpt-test", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-test", stream = false)
        else DesktopModelConfig("mock", "m", mockScript = mockScript)
        val cfg = DesktopHostConfig(repo, storage, model, approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return try {
            val host = DesktopProfileHost.open(cfg, envLookup = { env[it] }, modelHttpTransport = transport ?: noopTransport())
            try {
                val client = host.openTestClient(scope)
                try { block(host, client) } finally { client.close() }
            } finally { host.shutdown() }
        } finally { scope.cancel() }
    }

    private fun initGitRepo(name: String, files: Map<String, String>): Path {
        val dir = temp.newFolder(name).toPath()
        git(dir, "init"); git(dir, "config", "user.name", "Test"); git(dir, "config", "user.email", "test@local")
        files.forEach { (k, v) -> Files.writeString(dir.resolve(k), v) }
        git(dir, "add", "-A"); git(dir, "commit", "-m", "initial")
        return dir
    }

    private fun git(dir: Path, vararg args: String) {
        val pb = ProcessBuilder(listOf("git") + args).directory(dir.toFile()).redirectErrorStream(true)
        listOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_PREFIX")
            .forEach(pb.environment()::remove)
        val proc = pb.start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("git ${args.joinToString(" ")} failed: $out", 0, proc.waitFor())
    }

    private suspend fun awaitUntil(timeoutMs: Long = 10_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) { if (predicate()) return; delay(50L) }
        fail("Condition not satisfied within ${timeoutMs}ms")
    }

    private fun parallelWorkersTransport(): HttpTransport = scriptTransport { msgs, tools ->
        val all = msgs.toString()
        when {
            "swarm member '@alpha'" in all && tools.isEmpty() -> toolCall("wa", "write_file", """{"path":"shared.txt","content":"alpha-version\n"}""")
            "swarm member '@alpha'" in all && tools.size == 1 -> toolCall("va", "exec_command", """{"command":"cat shared.txt"}""")
            "swarm member '@alpha'" in all && tools.size == 2 -> toolCall("pa", "post_message", """{"text":"@coordinator alpha done"}""")
            "swarm member '@alpha'" in all && tools.size == 3 -> toolCall("sa", "report_and_park", """{"mentions_only":true}""")
            "swarm member '@beta'" in all && tools.isEmpty() -> toolCall("wb", "write_file", """{"path":"shared.txt","content":"beta-version\n"}""")
            "swarm member '@beta'" in all && tools.size == 1 -> toolCall("vb", "exec_command", """{"command":"cat shared.txt"}""")
            "swarm member '@beta'" in all && tools.size == 2 -> toolCall("pb", "post_message", """{"text":"@coordinator beta done"}""")
            "swarm member '@beta'" in all && tools.size == 3 -> toolCall("sb", "report_and_park", """{"mentions_only":true}""")
            "start-two-workers" in all && tools.isEmpty() -> toolCall("a1", "swarm_add", """{"name":"alpha","preset":"worker","brief":"edit alpha"}""")
            "start-two-workers" in all && tools.size == 1 -> toolCall("a2", "swarm_add", """{"name":"beta","preset":"worker","brief":"edit beta"}""")
            else -> textResp("done")
        }
    }

    private fun profiledWorkerTransport(): HttpTransport = scriptTransport { msgs, tools ->
        val all = msgs.toString()
        when {
            "swarm member '@w1'" in all && tools.isEmpty() -> toolCall("ex1", "exec_command", """{"command":"echo hi"}""")
            "swarm member '@w1'" in all && tools.size == 1 -> {
                val out = tools.first().jsonObject["content"]?.jsonPrimitive?.content.orEmpty()
                val denied = "denied" in out.lowercase() || "not permitted" in out.lowercase() || "\"ok\":false" in out || "error" in out.lowercase()
                toolCall("pm1", "post_message", """{"text":"@coordinator exec_denied=$denied"}""")
            }
            "swarm member '@w1'" in all && tools.size == 2 -> toolCall("sw1", "report_and_park", """{"mentions_only":true}""")
            "start-profiled-worker" in all && tools.isEmpty() -> toolCall("aw1", "swarm_add", """{"name":"w1","preset":"worker","brief":"try shell","user_profile":"---\n---\n","project_profile":""}""")
            else -> textResp("done")
        }
    }

    private fun scriptTransport(respond: (JsonArray, List<JsonElement>) -> String): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), compute(request).encodeToByteArray())
        override fun stream(request: HttpRequest) = flow {
            val msg = Json.parseToJsonElement(compute(request)).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val delta = msg["tool_calls"]?.jsonArray?.firstOrNull()?.jsonObject?.let { c ->
                val fn = c["function"]!!.jsonObject
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":${c["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}]}}]}"""
            } ?: """{"choices":[{"delta":{"content":${msg["content"]}}}]}"""
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
        private fun compute(request: HttpRequest): String {
            val msgs = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject["messages"]?.jsonArray ?: JsonArray(emptyList())
            val tools = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" }
            return respond(msgs, tools)
        }
    }

    private fun noopTransport(): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest) = HttpResponse(200, emptyMap(), textResp("ok").encodeToByteArray())
        override fun stream(request: HttpRequest) = flow<HttpEvent> { error("unused") }
    }

    private fun textResp(text: String) = """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}"""
    private fun toolCall(id: String, name: String, argsJson: String) =
        """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(argsJson)}}}]}}]}"""
}
