@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.transport.*
import cc.noharry.bothy.desktop.protocol.*
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.process.DesktopProcessToolProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Wave6EDesktopSwarmWorktreeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 30000)
    fun workerMarkdownReadFileDenialSurvivesHostRestart() = runBlocking {
        val repo = initGitRepo("repo-w6e-policy", mapOf("secret.txt" to "TOP-SECRET\n"))
        val home = temp.newFolder("home-w6e-policy").toPath(); val storage = temp.newFolder("st-w6e-policy").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        Files.createDirectories(home.resolve("agents"))
        Files.writeString(home.resolve("agents/worker.md"), "---\nextends: worker\ndeniedTools: [read_file]\n---\nNo read_file.\n")
        val sid = withHost(repo, storage, env, restartReadTransport("w1", "secret.txt", "TOP-SECRET")) { _, client ->
            client.initTestClient()
            val s = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(s, "spawn-worker").succeeded)
            awaitUntil { client.swarmStatus(s).members.any { it.name == "w1" && it.state == SwarmMemberStateDto.PARKED } }
            s
        }
        withHost(repo, storage, env, restartReadTransport("w1", "secret.txt", "TOP-SECRET")) { _, client ->
            client.initTestClient()
            assertTrue(client.runTurnAndAwait(sid, "ping-after-restart").succeeded)
            awaitUntil {
                client.swarmBoard(SwarmBoardParams(sid)).messages.any { "read_result:" in it.body } &&
                    client.swarmStatus(sid).members.any { it.name == "w1" && it.state == SwarmMemberStateDto.PARKED }
            }
            val msg = client.swarmBoard(SwarmBoardParams(sid)).messages.last { "read_result:" in it.body }.body
            assertTrue("Expected persisted read_file denial after restart, got: $msg", "denied=true" in msg)
            assertTrue("Expected zero secret leak after restart, got: $msg", "leaked=false" in msg)
            assertFalse("TOP-SECRET" in msg)
        }
    }

    @Test(timeout = 30000)
    fun missingWorktreesDirAfterRestartFailsClosedAndNeverReadsPrimaryCheckout() = runBlocking {
        val repo = initGitRepo("repo-w6e-missing", mapOf("primary.txt" to "PRIMARY-ONLY\n"))
        val home = temp.newFolder("home-w6e-missing").toPath(); val storage = temp.newFolder("st-w6e-missing").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        val (sid, alphaSid) = withHost(repo, storage, env, restartReadTransport("alpha", "primary.txt", "PRIMARY-ONLY")) { _, client ->
            client.initTestClient()
            val s = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(s, "spawn-worker").succeeded)
            awaitUntil { client.swarmStatus(s).members.any { it.name == "alpha" && it.state == SwarmMemberStateDto.PARKED } }
            assertTrue(client.listWorktrees(s).worktrees.any { it.memberId == "alpha" })
            s to client.swarmStatus(s).members.first { it.name == "alpha" }.sessionId
        }
        assertTrue(home.resolve("worktrees").toFile().deleteRecursively())
        assertFalse(Files.exists(home.resolve("worktrees")))
        withHost(repo, storage, env, restartReadTransport("alpha", "primary.txt", "PRIMARY-ONLY")) { host, client ->
            client.initTestClient()
            assertTrue(host.worktreeManager.isIsolatedWorktreeSession(alphaSid))
            assertTrue(client.runTurnAndAwait(sid, "ping-after-restart").succeeded)
            awaitUntil {
                client.swarmBoard(SwarmBoardParams(sid)).messages.any { "read_result:" in it.body } &&
                    client.swarmStatus(sid).members.any { it.name == "alpha" && it.state == SwarmMemberStateDto.PARKED }
            }
            val msg = client.swarmBoard(SwarmBoardParams(sid)).messages.last { "read_result:" in it.body }.body
            assertTrue("Expected WORKTREE_UNAVAILABLE after worktrees dir removal, got: $msg", "unavailable=true" in msg)
            assertTrue("Must NEVER read PRIMARY-ONLY from primary checkout, got: $msg", "leaked=false" in msg)
            val patchRouter = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
            val writeBlocked = patchRouter.callTool("write_file", """{"path":"escape.txt","content":"nope"}""", ToolCallContext(alphaSid, "r1", "t1"))
            assertFalse(writeBlocked.success); assertTrue("WORKTREE_UNAVAILABLE" in writeBlocked.resultJson)
            assertFalse(Files.exists(repo.resolve("escape.txt")))
        }
    }

    @Test(timeout = 30000)
    fun isolatedWorktreeShellEditReportsMutationEvidenceWithoutTouchingPrimaryCheckpoints() = runBlocking {
        val repo = initGitRepo("repo-w6e-shell", mapOf("app.txt" to "v1\n"))
        val home = temp.newFolder("home-w6e-shell").toPath(); val storage = temp.newFolder("st-w6e-shell").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        withHost(repo, storage, env, restartReadTransport("alpha", "app.txt", "UNUSED")) { host, client ->
            client.initTestClient()
            val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(sid, "spawn-worker").succeeded)
            awaitUntil { client.swarmStatus(sid).members.any { it.name == "alpha" && it.state == SwarmMemberStateDto.PARKED } }
            val alphaSid = client.swarmStatus(sid).members.first { it.name == "alpha" }.sessionId
            val shellRouter = host.worktreeManager.routingToolProviders().first { it.providerId == DesktopProcessToolProvider.PROVIDER_ID }
            val cmd = """{"command":"printf 'v2\\n' > app.txt && printf 'new\\n' > added.txt"}"""
            val res = shellRouter.callTool("exec_command", cmd, ToolCallContext(alphaSid, "r-sh", "t-sh"))
            assertTrue("Expected shell edit to succeed: ${res.resultJson}", res.success)
            val obj = Json.parseToJsonElement(res.resultJson).jsonObject
            assertEquals(true, obj["workspace_mutated"]?.jsonPrimitive?.booleanOrNull)
            val mutated = obj["mutated_files"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            assertTrue("Expected app.txt in mutated_files: $mutated", "app.txt" in mutated)
            assertTrue("Expected added.txt in mutated_files: $mutated", "added.txt" in mutated)
            assertEquals("v1\n", Files.readString(repo.resolve("app.txt")))
            assertFalse(Files.exists(repo.resolve("added.txt")))
        }
    }

    private fun restartReadTransport(workerName: String, filePath: String, secretText: String): HttpTransport =
        scriptTransport { lastUser, turnTools ->
            when {
                "spawn-worker" in lastUser && turnTools.isEmpty() ->
                    toolCall("add1", "swarm_add", """{"name":"$workerName","preset":"worker","brief":"stand by"}""")
                "ping-after-restart" in lastUser && turnTools.isEmpty() ->
                    toolCall("pm0", "post_message", """{"text":"@$workerName try-read-after-restart"}""")
                "try-read-after-restart" in lastUser && turnTools.isEmpty() ->
                    toolCall("rd1", "read_file", """{"path":"$filePath"}""")
                "try-read-after-restart" in lastUser && turnTools.size == 1 -> {
                    val out = turnTools.first().jsonObject["content"]?.jsonPrimitive?.content.orEmpty()
                    val leaked = secretText in out
                    val unavailable = "WORKTREE_UNAVAILABLE" in out
                    val denied = "denied" in out.lowercase() || "not permitted" in out.lowercase() || "\"ok\":false" in out || "error" in out.lowercase()
                    toolCall("pm1", "post_message", """{"text":"@coordinator read_result: denied=$denied unavailable=$unavailable leaked=$leaked"}""")
                }
                "try-read-after-restart" in lastUser && turnTools.size == 2 ->
                    toolCall("sw2", "report_and_park", """{"mentions_only":true}""")
                "swarm member '@$workerName'" in lastUser && turnTools.isEmpty() ->
                    toolCall("sw1", "report_and_park", """{"report":"standing by","mentions_only":true}""")
                else -> textResp("done")
            }
        }

    private suspend fun <T> withHost(
        repo: Path, storage: Path, env: Map<String, String>, transport: HttpTransport,
        block: suspend (DesktopProfileHost, AppClient) -> T,
    ): T {
        val model = DesktopModelConfig("openai", "gpt-test", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-test", stream = false)
        val cfg = DesktopHostConfig(repo, storage, model, approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return try {
            val host = DesktopProfileHost.open(cfg, envLookup = { env[it] }, modelHttpTransport = transport)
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

    private fun scriptTransport(respond: (String, List<JsonElement>) -> String): HttpTransport = object : HttpTransport {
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
            val lastUserIdx = msgs.indexOfLast { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "user" }
            val lastUser = if (lastUserIdx >= 0) msgs[lastUserIdx].jsonObject["content"]?.jsonPrimitive?.content.orEmpty() else ""
            val turnTools = if (lastUserIdx >= 0) msgs.drop(lastUserIdx + 1).filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" } else emptyList()
            return respond(lastUser, turnTools)
        }
    }

    private fun textResp(text: String) = """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}"""
    private fun toolCall(id: String, name: String, argsJson: String) =
        """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(argsJson)}}}]}}]}"""
}
