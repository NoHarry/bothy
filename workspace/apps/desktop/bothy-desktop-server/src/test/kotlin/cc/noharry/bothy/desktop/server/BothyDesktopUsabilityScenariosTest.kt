@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.acp.AcpTransport
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentSaveParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpPermissionRespondParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpRunStartParams
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.deleteDesktopAcpAgent
import cc.noharry.bothy.desktop.protocol.listDesktopAcpAgents
import cc.noharry.bothy.desktop.protocol.listDesktopAcpRuns
import cc.noharry.bothy.desktop.protocol.respondDesktopAcpPermission
import cc.noharry.bothy.desktop.protocol.saveDesktopAcpAgent
import cc.noharry.bothy.desktop.protocol.startDesktopAcpRun
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * End-to-end usability tests verifying real Bothy Desktop scenarios:
 * 1. Bidirectional ACP v1 (DesktopAcpClient <-> DesktopAcpServer) with interactive permission approval & multi-turn resume.
 * 2. Concurrent session metadata auto-title + turn/start never triggers `Tree '...' is busy`.
 * 3. Background process kill respects platform containment & BC-5:
 *    - Interactive macOS/desktop sessions (`headless = false`) finish immediately with zero post-answer challenge.
 *    - Headless strict-verification sessions (`headless = true`) clear immediately when kernel-contained (Linux),
 *      and honor BC-5 fail-closed (`TERMINATION_UNVERIFIED`) with bounded challenges when uncontained (macOS).
 * 4. Interactive sessions (`headless = false`) complete simple file deletion with zero `CodingVerificationHook` RETRY challenge.
 * 5. Headless benchmark specs (`headless = true`) still enforce `CodingVerificationHook` and execute verification ONCE without looping.
 */
class BothyDesktopUsabilityScenariosTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test(timeout = 30_000)
    fun `bidirectional ACP v1 server and client complete tool permission approval and multi-turn session`() = runBlocking {
        val ws = temp.newFolder("acp-ws").toPath()
        val storage = temp.newFolder("acp-storage").toPath()
        val cfgFile = temp.newFile("acp-config.json").toPath()
        Files.writeString(cfgFile, """{"model":"mock/default","provider":{"openai":{"api":"openai-completions","options":{"baseURL":"https://api.noharry.cc/v1","apiKey":"sk-keep"}}}}""")

        // Real Bothy ACP Server with scripted rounds: turn 1 writes a file (triggers permission!), turn 2 answers in same session.
        val serverConfig = DesktopConfigLoader.load(DesktopConfigOverrides(workspaceDir = ws, storageDir = storage, configFile = cfgFile)).copy(
            approvalMode = ApprovalMode.ASK,
            model = DesktopModelConfig(
                protocol = "mock",
                model = "default",
                mockScript = listOf(
                    DesktopMockRound(
                        thinking = "Writing requested marker file.",
                        toolCalls = listOf(DesktopMockToolCall("c1", "write_file", """{"path":"acp_probe.txt","content":"hello-acp"}""")),
                    ),
                    DesktopMockRound(text = "Created acp_probe.txt successfully."),
                    DesktopMockRound(text = "Confirmed on turn 2 in the same ACP session."),
                ),
            ),
        )
        val acpServer = DesktopAcpServer.open(serverConfig, envLookup = { null })
        val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val plugin = DesktopAcpPlugin(cfgFile, ws) { _, _, sc ->
            val (clientTransport, serverTransport) = inMemoryAcpPipe()
            bridgeScope.launch { runCatching { acpServer.serve(serverTransport) } }
            DesktopAcpClient(clientTransport, sc)
        }
        try {
            // Persist external ACP agent into config.json and verify existing provider & secrets remain untouched.
            val saved = DesktopAcpConfigStore.saveAgent(
                cfgFile,
                DesktopAcpAgentSaveParams(id = "bothy-local", label = "Bothy Local ACP", command = listOf("bothy-desktop-server", "--acp"), env = mapOf("SECRET_TOKEN" to "top-secret")),
            )
            assertEquals("bothy-local", saved.id)
            assertEquals(listOf("SECRET_TOKEN"), saved.toPublicDto().envKeys)
            val disk = Json.parseToJsonElement(Files.readString(cfgFile)).jsonObject
            assertTrue("provider" in disk)
            assertTrue("acpAgents" in disk)

            // Exercise DesktopAcpClient directly against DesktopAcpServer for Turn 1 (with interactive permission approval!).
            val (c1, s1) = inMemoryAcpPipe()
            val srvJob1 = bridgeScope.launch { acpServer.serve(s1) }
            val client1 = DesktopAcpClient(c1, bridgeScope)
            val chunks1 = StringBuilder()
            val thoughts1 = StringBuilder()
            var sawPermission = false
            val init1 = client1.initialize()
            assertEquals("1", init1["protocolVersion"].toString())
            val res1 = client1.runPrompt(
                prompt = "Create acp_probe.txt",
                cwd = ws.toString(),
                runObserver = object : DesktopAcpRunObserver {
                    override fun onMessageChunk(text: String) { chunks1.append(text) }
                    override fun onThoughtChunk(text: String) { thoughts1.append(text) }
                    override suspend fun onPermissionRequest(req: cc.noharry.bothy.desktop.protocol.DesktopAcpPendingPermissionDto): Pair<String?, Boolean> {
                        sawPermission = true
                        val allow = req.options.first { it.kind.contains("allow", ignoreCase = true) || it.optionId.contains("allow", ignoreCase = true) }
                        return allow.optionId to false
                    }
                },
            )
            client1.close(); srvJob1.join()
            assertTrue("Expected interactive permission prompt", sawPermission)
            assertEquals("end_turn", res1.stopReason)
            assertTrue(chunks1.toString().contains("Created acp_probe.txt"))
            assertEquals("hello-acp", Files.readString(ws.resolve("acp_probe.txt")))

            // Turn 2: Resume exact same ACP session via session/load!
            val (c2, s2) = inMemoryAcpPipe()
            val srvJob2 = bridgeScope.launch { acpServer.serve(s2) }
            val client2 = DesktopAcpClient(c2, bridgeScope)
            val chunks2 = StringBuilder()
            client2.initialize()
            val res2 = client2.runPrompt(
                prompt = "Confirm turn 2",
                cwd = ws.toString(),
                resumeSessionId = res1.acpSessionId,
                runObserver = object : DesktopAcpRunObserver {
                    override fun onMessageChunk(text: String) { chunks2.append(text) }
                },
            )
            client2.close(); srvJob2.join()
            assertEquals(res1.acpSessionId, res2.acpSessionId)
            assertTrue(chunks2.toString().contains("Confirmed on turn 2"))
        } finally {
            plugin.close()
            bridgeScope.cancel()
            acpServer.close()
        }
    }

    @Test(timeout = 30_000)
    fun `concurrent metadata update and turn start never fails with Tree is busy and plugin list includes desktop-acp`() = runBlocking {
        val ws = temp.newFolder("busy-ws").toPath()
        val storage = temp.newFolder("busy-storage").toPath()
        val cfgFile = temp.newFile("busy-config.json").toPath()
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"approve_all"}""")
        val overrides = DesktopConfigOverrides(
            workspaceDir = ws,
            storageDir = storage,
            configFile = cfgFile,
            approvalPolicy = "approve_all",
        )
        val cfg = DesktopConfigLoader.load(overrides).copy(
            approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
            model = DesktopModelConfig(
                protocol = "mock",
                model = "default",
                mockScript = listOf(DesktopMockRound(text = "Project analyzed cleanly.", inputTokens = 500, outputTokens = 120)),
            ),
        )
        val host = DesktopProfileHost.open(cfg, overrides = overrides, envLookup = { null }).also { assertTrue(it.kitPlugin.codingVerificationEnabled) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = host.openInProcessClient(scope)
        try {
            client.initialize(InitializeParams("usability-test", "1.0"))
            val plugins = client.request(PluginRequests.LIST, Empty).plugins.map { it.id }
            assertTrue("desktop-acp must be advertised in plugins/list", "desktop-acp" in plugins)

            // Verify ACP RPC CRUD routes through real AppServer.
            val savedAcp = client.saveDesktopAcpAgent(DesktopAcpAgentSaveParams(id = "agy", label = "Antigravity", command = listOf("agy", "acp")))
            assertEquals("agy", savedAcp.id)
            val acpList = client.listDesktopAcpAgents()
            assertTrue(acpList.agents.any { it.id == "agy" })
            assertTrue(acpList.serverCommandHint.contains("--acp"))
            assertTrue(client.deleteDesktopAcpAgent("agy").deleted)

            // Fire session/updateMetadata concurrently with turn/start — must NEVER throw Tree '...' is busy!
            val created = client.request(ClientRequests.SESSION_CREATE, SessionCreateParams())
            val metaJob = async {
                client.request(ClientRequests.SESSION_UPDATE_METADATA, SessionUpdateMetadataParams(created.sessionId, title = "分析下这个项目", titleIsUserSet = false))
            }
            val turnJob = async {
                client.request(ClientRequests.TURN_START, TurnStartParams(sessionId = created.sessionId, inputText = "分析下这个项目"))
            }
            val updatedSummary = metaJob.await()
            val startedTurn = turnJob.await()
            assertEquals("分析下这个项目", updatedSummary.title)
            assertNotNull(startedTurn.turnId)

            // Wait for turn completion and verify both user message and assistant message + usage exist cleanly.
            withTimeout(10_000L) {
                while (true) {
                    val read = client.request(ClientRequests.SESSION_READ, SessionReadParams(created.sessionId))
                    if (read.activeTurnId == null && read.items.any { it.kind == "agent_message" }) break
                    delay(50L)
                }
            }
            val finalRead = client.request(ClientRequests.SESSION_READ, SessionReadParams(created.sessionId))
            assertTrue(finalRead.items.any { it.kind == "user_message" && it.text?.contains("分析下这个项目") == true })
            assertTrue(finalRead.items.any { it.kind == "agent_message" && it.text?.contains("Project analyzed cleanly.") == true })
            val usage = client.request(UsageRequests.READ, Empty)
            assertTrue("Usage must record real turn tokens", usage.days.isNotEmpty())
        } finally {
            client.close()
            scope.cancel()
            host.close()
        }
    }

    @Test(timeout = 30_000)
    fun `interactive session killing hanging background process finishes cleanly without challenge`() = runBlocking {
        val ws = temp.newFolder("kill-interactive-ws").toPath()
        val storage = temp.newFolder("kill-interactive-storage").toPath()
        val cfgFile = temp.newFile("kill-interactive-config.json").toPath()
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"approve_all"}""")
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = storage, configFile = cfgFile, approvalPolicy = "approve_all")
        val cfg = DesktopConfigLoader.load(overrides).copy(
            approvalMode = ApprovalMode.APPROVE_ALL, headless = false,
            model = DesktopModelConfig(
                protocol = "mock", model = "default",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c1", "exec_command", """{"command":"sleep 30","yield_ms":100}"""))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c2", "kill_process", """{"session_id":"proc-1"}"""))),
                    DesktopMockRound(text = "Analysis finished cleanly without lingering challenges."),
                    DesktopMockRound(text = "UNEXPECTED_POST_ANSWER_CHALLENGE"),
                ),
            ),
        )
        val host = DesktopProfileHost.open(cfg, overrides = overrides, envLookup = { null })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = host.openInProcessClient(scope)
        try {
            assertFalse(host.kitPlugin.codingVerificationEnabled)
            client.initialize(InitializeParams("kill-interactive-test", "1.0"))
            val created = client.request(ClientRequests.SESSION_CREATE, SessionCreateParams())
            client.request(ClientRequests.TURN_START, TurnStartParams(sessionId = created.sessionId, inputText = "Analyze repo"))
            withTimeout(15_000L) {
                while (true) {
                    val read = client.request(ClientRequests.SESSION_READ, SessionReadParams(created.sessionId))
                    if (read.activeTurnId == null && read.items.any { it.kind == "agent_message" }) break
                    delay(50L)
                }
            }
            val read = client.request(ClientRequests.SESSION_READ, SessionReadParams(created.sessionId))
            val killOut = read.items.filter { it.kind == "tool_call" }.firstOrNull { it.tool == "kill_process" }?.output.orEmpty()
            assertTrue("kill_process must have killed proc-1; got: $killOut", killOut.contains("\"status\":\"killed\"") && killOut.contains("\"exited\":true"))
            val texts = read.items.filter { it.kind == "agent_message" }.mapNotNull { it.text }
            assertTrue(texts.any { it.contains("Analysis finished cleanly") })
            assertFalse("Interactive kill must never trigger post-answer challenge", texts.any { it.contains("UNEXPECTED_POST_ANSWER_CHALLENGE") })
        } finally {
            client.close()
            scope.cancel()
            host.close()
        }
    }

    @Test(timeout = 30_000)
    fun `headless strict BC-5 enforces termination_verified contract without infinite loop`() = runBlocking {
        val ws = temp.newFolder("kill-ws").toPath()
        val storage = temp.newFolder("kill-storage").toPath()
        val cfgFile = temp.newFile("kill-config.json").toPath()
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"approve_all"}""")
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = storage, configFile = cfgFile, approvalPolicy = "approve_all")
        val cfg = DesktopConfigLoader.load(overrides).copy(
            approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
            model = DesktopModelConfig(
                protocol = "mock", model = "default",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c1", "exec_command", """{"command":"sleep 30","yield_ms":100}"""))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c2", "kill_process", """{"session_id":"proc-1"}"""))),
                    DesktopMockRound(text = "Analysis finished cleanly without lingering challenges."),
                    DesktopMockRound(text = "Acknowledged unverified subtree termination on uncontained OS."),
                    DesktopMockRound(text = "Final blocker acknowledgement."),
                ),
            ),
        )
        val host = DesktopProfileHost.open(cfg, overrides = overrides, envLookup = { null }).also { assertTrue(it.kitPlugin.codingVerificationEnabled) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = host.openInProcessClient(scope)
        try {
            client.initialize(InitializeParams("kill-test", "1.0"))
            val created = client.request(ClientRequests.SESSION_CREATE, SessionCreateParams())
            client.request(ClientRequests.TURN_START, TurnStartParams(sessionId = created.sessionId, inputText = "Analyze repo"))
            withTimeout(15_000L) {
                while (true) {
                    val read = client.request(ClientRequests.SESSION_READ, SessionReadParams(created.sessionId))
                    if (read.activeTurnId == null && read.items.any { it.kind == "agent_message" }) break
                    delay(50L)
                }
            }
            val read = client.request(ClientRequests.SESSION_READ, SessionReadParams(created.sessionId))
            val toolCalls = read.items.filter { it.kind == "tool_call" }
            val execOut = toolCalls.firstOrNull { it.tool == "exec_command" }?.output.orEmpty()
            val killOut = toolCalls.firstOrNull { it.tool == "kill_process" }?.output.orEmpty()
            assertTrue("exec_command must have started background proc-1; got: $execOut", execOut.contains("\"status\":\"running\"") && execOut.contains("proc-1"))
            assertTrue("kill_process must have killed proc-1; got: $killOut", killOut.contains("\"status\":\"killed\"") && killOut.contains("\"exited\":true"))
            val unverifiedNotices = read.items.filter { it.kind == "notice" && it.text?.contains("without verified termination") == true }
            if (killOut.contains("\"termination_verified\":true")) {
                assertTrue("Kernel-contained kill must clear without BC-5 challenge", unverifiedNotices.isEmpty())
            } else {
                // On uncontained hosts (macOS), kill_process explicitly returns TERMINATION_UNVERIFIED; BC-5 must surface it and stop within bounded challenges.
                assertTrue("kill_process should report termination_verified=false; got: $killOut", killOut.contains("\"termination_verified\":false"))
                assertTrue("Uncontained TERMINATION_UNVERIFIED must surface bounded BC-5 challenge", unverifiedNotices.size in 1..2)
            }
        } finally {
            client.close()
            scope.cancel()
            host.close()
        }
    }

    @Test(timeout = 30_000)
    fun `interactive session deleting index_html completes immediately with zero verification challenge`() = runBlocking {
        val ws = temp.newFolder("interactive-del-ws").toPath()
        val storage = temp.newFolder("interactive-del-storage").toPath()
        val cfgFile = temp.newFile("interactive-del-config.json").toPath()
        Files.writeString(ws.resolve("index.html"), "<html><body>hello</body></html>\n")
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"approve_all"}""")
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = storage, configFile = cfgFile, approvalPolicy = "approve_all")
        val cfg = DesktopConfigLoader.load(overrides, envLookup = { null }).copy(
            approvalMode = ApprovalMode.APPROVE_ALL,
            model = DesktopModelConfig(
                protocol = "mock",
                model = "default",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c1", "exec_command", """{"command":"rm -f index.html && ls -la"}"""))),
                    DesktopMockRound(text = "Deleted index.html."),
                    DesktopMockRound(text = "UNEXPECTED_VERIFICATION_CHALLENGE"),
                ),
            ),
        )
        assertFalse("Interactive DesktopConfigLoader must default headless=false", cfg.headless)
        assertFalse("Interactive sessions must default strictVerification off", cfg.effectiveStrictVerification)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, overrides = overrides, envLookup = { null }).use { host ->
                assertFalse("CodingVerificationHook must NOT register on default interactive sessions", host.kitPlugin.codingVerificationEnabled)
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val outcome = client.runTurnAndAwait(sid, "把 index.html 删了", approvalMode = ApprovalMode.APPROVE_ALL)
                    assertTrue("Turn must succeed: ${outcome.errorMessage}", outcome.succeeded)
                    assertFalse("index.html must be deleted", Files.exists(ws.resolve("index.html")))
                    assertEquals("Deleted index.html.", outcome.finalResponse)
                    assertEquals("Interactive delete must execute only 1 tool call", 1, outcome.toolCalls.size)
                    val read = client.request(ClientRequests.SESSION_READ, SessionReadParams(sid))
                    assertFalse("No post-answer challenge round may execute", read.items.any { it.text?.contains("UNEXPECTED_VERIFICATION_CHALLENGE") == true })
                    assertFalse("Zero RETRY / verification notices may be emitted", read.items.any { it.kind == "notice" && (it.text?.contains("RETRY") == true || it.text?.contains("Before finishing") == true) })
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30_000)
    fun `headless benchmark enforces CodingVerificationHook once and executes verification without looping`() = runBlocking {
        val ws = temp.newFolder("bench-del-ws").toPath()
        val storage = temp.newFolder("bench-del-storage").toPath()
        Files.writeString(ws.resolve("index.html"), "<html><body>bench</body></html>\n")
        val specJson = """
            {
              "workspaceDir": ${JsonPrimitive(ws.toString())},
              "storageDir": ${JsonPrimitive(storage.toString())},
              "protocol": "openai",
              "api": "openai-completions",
              "model": "gpt-5",
              "baseUrl": "https://api.openai.com/v1",
              "apiKeyEnv": "TEST_BENCH_KEY",
              "stream": false,
              "approvalPolicy": "APPROVE_ALL",
              "enableShellTools": true,
              "enablePatchTool": true,
              "turns": ["Delete index.html and confirm it is gone."]
            }
        """.trimIndent()
        val spec = DesktopSpecRunner.parseSpec(specJson)
        assertTrue("DesktopSpecRunner must set headless=true", spec.hostConfig.headless)
        assertTrue("Headless benchmark spec must enable strict verification by default", spec.hostConfig.effectiveStrictVerification)
        val recordedRounds = mutableListOf<List<JsonObject>>()
        val exec = DesktopSpecRunner.execute(
            spec = spec,
            envLookup = { if (it == "TEST_BENCH_KEY") "test-bench-key" else null },
            modelHttpTransport = headlessVerificationTransport(recordedRounds),
        )
        assertTrue("Headless spec must succeed: ${exec.resultJson}", exec.ok)
        assertFalse("index.html must be deleted", Files.exists(ws.resolve("index.html")))
        assertEquals("Expected exact 4 rounds (delete -> premature answer -> verify -> final answer)", 4, recordedRounds.size)
        val round3Last = recordedRounds[2].last()
        assertEquals("Round 3 must receive CodingVerificationHook challenge as trailing user hint", "user", round3Last["role"]?.jsonPrimitive?.content)
        assertTrue("Round 3 challenge must explain verification requirement", round3Last["content"]?.jsonPrimitive?.content.orEmpty().contains("Before finishing, resolve"))
        val round4Last = recordedRounds[3].last()
        assertEquals("Round 4 must end with tool output, NOT a stale re-injected challenge hint", "tool", round4Last["role"]?.jsonPrimitive?.content)
        assertEquals("Verified: index.html is deleted.", exec.resultJson["finalResponse"]?.jsonPrimitive?.content)
        val turnToolCalls = exec.resultJson["turns"]!!.jsonArray.single().jsonObject["toolCallCount"]!!.jsonPrimitive.int
        assertEquals("Expected exactly 2 tool calls (delete + single verification)", 2, turnToolCalls)
    }

    private fun headlessVerificationTransport(recordedRounds: MutableList<List<JsonObject>>): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), computeRound(request).encodeToByteArray())
        override fun stream(request: HttpRequest) = flow {
            val parsed = Json.parseToJsonElement(computeRound(request)).jsonObject
            val msg = parsed["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val delta = msg["tool_calls"]?.jsonArray?.firstOrNull()?.jsonObject?.let { c ->
                val fn = c["function"]!!.jsonObject
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":${c["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}]}}]}"""
            } ?: """{"choices":[{"delta":{"content":${msg["content"]}}}]}"""
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
        private fun computeRound(request: HttpRequest): String {
            val msgs = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject["messages"]!!.jsonArray.map { it.jsonObject }
            recordedRounds += msgs
            return when (recordedRounds.size) {
                1 -> mockToolResp("c-del", "exec_command", """{"command":"rm -f index.html && ls -la"}""")
                2 -> mockTextResp("Deleted index.html.")
                3 -> mockToolResp("c-verify", "exec_command", """{"command":"test ! -e index.html && echo \"entries=$(find . -mindepth 1 | wc -l)\""}""")
                4 -> mockTextResp("Verified: index.html is deleted.")
                else -> error("Unexpected verification loop on round ${recordedRounds.size}: tail=${msgs.lastOrNull()}")
            }
        }
    }

    private fun mockTextResp(text: String): String =
        """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}"""

    private fun mockToolResp(id: String, name: String, argsJson: String): String =
        """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(argsJson)}}}]}}]}"""

    private fun inMemoryAcpPipe(): Pair<AcpTransport, AcpTransport> {
        val c2s = Channel<String>(Channel.UNLIMITED)
        val s2c = Channel<String>(Channel.UNLIMITED)
        val clientSide = object : AcpTransport {
            override suspend fun receive(): String? = s2c.receiveCatching().getOrNull()
            override suspend fun send(message: String) { c2s.send(message) }
            override fun close() { c2s.close(); s2c.close() }
        }
        val serverSide = object : AcpTransport {
            override suspend fun receive(): String? = c2s.receiveCatching().getOrNull()
            override suspend fun send(message: String) { s2c.send(message) }
            override fun close() { c2s.close(); s2c.close() }
        }
        return clientSide to serverSide
    }
}
