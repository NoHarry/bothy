@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.QuestionAnswerParams
import cc.noharry.agent.appserver.protocol.QuestionAskedNotification
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.compactDesktopSession
import cc.noharry.bothy.desktop.protocol.listWorktrees
import cc.noharry.bothy.desktop.protocol.workspaceStatus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

class DesktopFrontierUpgradesTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test(timeout = 20000)
    fun skillRegistryDiscoversHomeAndWorkspaceSkillsWithPrecedenceAndInjectsPrompt() = runBlocking {
        val home = Files.createDirectories(temp.newFolder("skills-home").toPath().resolve(".bothy"))
        val ws = temp.newFolder("skills-ws").toPath()
        val store = temp.newFolder("skills-store").toPath()
        writeSkill(home.resolve("skills/deploy/SKILL.md"), "deploy", "Global deploy steps")
        writeSkill(home.resolve("skills/shared/SKILL.md"), "shared", "Global shared skill")
        writeSkill(ws.resolve(".bothy/skills/shared/SKILL.md"), "shared", "Workspace override shared")
        writeSkill(ws.resolve(".claude/skills/review/SKILL.md"), "review", "Claude code review skill")

        val capturedPrompts = mutableListOf<String>()
        val transport = capturingTextTransport(capturedPrompts, "done-skills")
        val cfg = DesktopHostConfig(
            ws, store, DesktopModelConfig("openai", "gpt-5", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-1", stream = false),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    val init = client.initTestClient()
                    assertTrue("skills" in init.features && "web" in init.features && "ask-user" in init.features && "plan-mode" in init.features)
                    val sid = client.createSession(SessionCreateParams(title = "skills")).sessionId
                    assertTrue(client.runTurnAndAwait(sid, "hello").succeeded)
                    val prompt = capturedPrompts.single()
                    assertTrue("Expected Available Skills section: $prompt", "## Available Skills" in prompt)
                    assertTrue("Workspace override shared" in prompt)
                    assertFalse("Global shared skill" in prompt)
                    assertTrue("Global deploy steps" in prompt)
                    assertTrue("Claude code review skill" in prompt)
                    val readSkill = DesktopSkillToolProvider(host.kitPlugin.skillRegistry)
                        .callTool("read_skill", """{"name":"deploy"}""", ToolCallContext(sid, "r1", "t1"))
                    assertTrue(readSkill.success && "Global deploy steps" in readSkill.resultJson)
                    val compacted = client.compactDesktopSession(sid, "focus on deploy")
                    assertTrue(compacted.ok && compacted.compacted)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun webFetchBlocksSsrfOfflineAndWebSearchUsesConfiguredProvider() = runBlocking {
        val ws = temp.newFolder("web-ws").toPath()
        val store = temp.newFolder("web-store").toPath()
        val mockTransport = object : HttpTransport {
            override val supportsStreaming: Boolean = false
            override suspend fun execute(request: HttpRequest): HttpResponse {
                assertTrue("api.tavily.com" in request.url)
                val body = """{"results":[{"title":"Kotlin Docs","url":"https://kotlinlang.org","content":"Official Kotlin guide"}]}"""
                return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), body.encodeToByteArray())
            }
            override fun stream(request: HttpRequest) = flow<HttpEvent> { error("unused") }
        }
        val provider = DesktopWebToolProvider.create(envLookup = mapOf("TAVILY_API_KEY" to "tvly-test")::get, httpTransport = mockTransport)
        assertTrue(provider.webSearchEnabled)
        assertEquals(setOf("web_fetch", "web_search"), provider.listTools().map { it.name }.toSet())
        val ctx = ToolCallContext("s1", "r1", "t1")
        val ssrf = provider.callTool("web_fetch", """{"url":"http://127.0.0.1:8080/admin"}""", ctx)
        assertFalse(ssrf.success)
        assertTrue("NETWORK_PRIVATE_ADDRESS_DENIED" in ssrf.resultJson)
        val search = provider.callTool("web_search", """{"query":"kotlin multiplatform","count":3}""", ctx)
        assertTrue("Expected search ok: ${search.resultJson}", search.success)
        assertTrue("Kotlin Docs" in search.resultJson && "https://kotlinlang.org" in search.resultJson)
        assertTrue(ws.toFile().isDirectory && store.toFile().isDirectory)
    }

    @Test(timeout = 20000)
    fun askUserEmitsQuestionAskedAndReceivesAnswer() = runBlocking {
        val ws = temp.newFolder("ask-ws").toPath()
        val store = temp.newFolder("ask-store").toPath()
        val script = listOf(
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("q1", "ask_user", """{"question":"Pick DB?","choices":["Postgres","SQLite"]}"""))),
            DesktopMockRound(text = "got-answer"),
        )
        val cfg = DesktopHostConfig(ws, store, DesktopModelConfig("mock", "m", mockScript = script), approvalMode = ApprovalMode.APPROVE_ALL)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                val durable = client.openDurableChannel()
                try {
                    client.initTestClient(interactive = true)
                    val sid = client.createSession(SessionCreateParams(title = "ask-e2e")).sessionId
                    client.subscribe(sid, focus = true)
                    var asked: QuestionAskedNotification? = null
                    val responder = scope.launch {
                        for (notif in durable) {
                            if (notif.method == ServerNotifications.QUESTION_ASKED.name) {
                                val q = ProtocolJson.decodeFromJsonElement(QuestionAskedNotification.serializer(), notif.params!!)
                                asked = q
                                client.answerQuestion(QuestionAnswerParams(q.sessionId, q.questionId, "Postgres"))
                                break
                            }
                        }
                    }
                    val res = client.runTurnAndAwait(sid, "help choose", interactive = true)
                    responder.join()
                    assertTrue(res.succeeded)
                    assertEquals("Pick DB?", asked?.text)
                    assertEquals(listOf("Postgres", "SQLite"), asked?.choices)
                    assertTrue(res.toolCalls.any { it.tool == "ask_user" && it.output.orEmpty().contains("Postgres") })
                } finally { durable.cancel(); client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun askUserFailsClosedInHeadlessMode() = runBlocking {
        val ws = temp.newFolder("ask-h-ws").toPath()
        val store = temp.newFolder("ask-h-store").toPath()
        val script = listOf(
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("q2", "ask_user", """{"question":"Headless?"}"""))),
            DesktopMockRound(text = "fallback"),
        )
        val cfg = DesktopHostConfig(ws, store, DesktopModelConfig("mock", "m", mockScript = script), approvalMode = ApprovalMode.APPROVE_ALL, headless = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(interactive = false)
                    val sid = client.createSession(SessionCreateParams(title = "ask-headless")).sessionId
                    val res = client.runTurnAndAwait(sid, "ask", interactive = false)
                    assertTrue(res.succeeded)
                    assertTrue(res.toolCalls.any { it.tool == "ask_user" && "INTERACTION_UNAVAILABLE" in it.output.orEmpty() })
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun planModeEnforcesReadOnlyToolsInjectsInstructionsAndTogglesLive() = runBlocking {
        val home = Files.createDirectories(temp.newFolder("plan-home").toPath().resolve(".bothy"))
        val cfgFile = home.resolve("config.json")
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"APPROVE_ALL"}""", StandardCharsets.UTF_8)
        val ws = temp.newFolder("plan-ws").toPath()
        Files.writeString(ws.resolve("readme.txt"), "hello\n", StandardCharsets.UTF_8)
        val env = mapOf("BOTHY_HOME" to home.toString())::get
        val base = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = ws, storageDir = temp.newFolder("plan-store").toPath(), configFile = cfgFile, protocol = "mock", model = "default"),
            envLookup = env,
        ).copy(model = DesktopModelConfig("mock", "default", mockScript = planModeScript()), sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(base, envLookup = env).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(interactive = true)
                    assertFalse(client.workspaceStatus().planMode)
                    assertTrue(client.setConfigOption(ConfigSetOptionParams("planMode", JsonPrimitive(true))).planMode)
                    assertTrue(client.workspaceStatus().planMode)
                    val sid = client.createSession(SessionCreateParams(title = "plan")).sessionId
                    val planTurn = client.runTurnAndAwait(sid, "plan edits", interactive = true)
                    assertTrue(planTurn.succeeded)
                    assertEquals("hello\n", Files.readString(ws.resolve("readme.txt")))
                    assertTrue(planTurn.toolCalls.any { it.tool == "read_file" && "hello" in it.output.orEmpty() })
                    assertTrue(
                        "expected write_file blocked, got: ${planTurn.toolCalls}",
                        planTurn.toolCalls.any {
                            it.tool == "write_file" &&
                                (DesktopPlanMode.ERROR_CODE in it.output.orEmpty() || "FILE_EDIT_DISABLED" in it.output.orEmpty())
                        },
                    )
                    assertTrue(
                        "expected exec_command blocked, got: ${planTurn.toolCalls}",
                        planTurn.toolCalls.any {
                            it.tool == "exec_command" &&
                                (DesktopPlanMode.ERROR_CODE in it.output.orEmpty() || "SHELL_DISABLED" in it.output.orEmpty())
                        },
                    )
                    assertFalse(client.setConfigOption(ConfigSetOptionParams("planMode", JsonPrimitive(false))).planMode)
                    assertFalse(client.workspaceStatus().planMode)
                    val execTurn = client.runTurnAndAwait(sid, "apply edits", interactive = true)
                    assertTrue(execTurn.succeeded)
                    assertEquals("applied\n", Files.readString(ws.resolve("readme.txt")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    private fun planModeScript(): List<DesktopMockRound> = listOf(
        DesktopMockRound(
            toolCalls = listOf(
                DesktopMockToolCall("r1", "read_file", """{"path":"readme.txt"}"""),
                DesktopMockToolCall("w1", "write_file", """{"path":"readme.txt","content":"hacked\n"}"""),
                DesktopMockToolCall("sh1", "exec_command", """{"command":"rm -f readme.txt"}"""),
                DesktopMockToolCall("sh2", "exec_command", """{"command":"ls -la"}"""),
            ),
        ),
        DesktopMockRound(text = "plan ready"),
        DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("w2", "write_file", """{"path":"readme.txt","content":"applied\n"}"""))),
        DesktopMockRound(text = "edit applied"),
    )

    @Test(timeout = 20000)
    fun todoProviderEnforcesSingleInProgressAndPersistsAcrossRestart() = runBlocking {
        val store = temp.newFolder("todo-persist").toPath()
        val first = DesktopTodoToolProvider(store)
        val ctx = ToolCallContext("sess:alpha/1", "r1", "t1")
        val res = first.callTool(
            "update_todo",
            """{"todos":[{"id":"1","content":"A","status":"in_progress"},{"id":"2","content":"B","status":"in_progress"},{"id":"3","content":"C","status":"completed"}]}""",
            ctx,
        )
        assertTrue(res.success)
        val obj = Json.parseToJsonElement(res.resultJson).jsonObject
        assertEquals(1, obj["in_progress"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, obj["pending"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, obj["completed"]!!.jsonPrimitive.content.toInt())
        val reopened = DesktopTodoToolProvider(store)
        val items = reopened.snapshot("sess:alpha/1")
        assertEquals(listOf("in_progress", "pending", "completed"), items.map { it.status })
        assertTrue(Files.isDirectory(store.resolve("todos")))
    }

    @Test(timeout = 25000)
    fun spawnSubagentWorkerProvisionsIsolatedWorktreesAndContextWindowTracksActiveModel() = runBlocking {
        val repo = initGitRepo("repo-sub-wt", mapOf("shared.txt" to "base\n"))
        val home = temp.newFolder("home-sub-wt").toPath()
        val store = temp.newFolder("st-sub-wt").toPath()
        val transport = subagentWorktreeTransport()
        val cfg = DesktopHostConfig(
            repo, store,
            DesktopModelConfig("deepseek", "deepseek-flash", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-1", stream = false),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(interactive = true)
                    assertEquals(1_048_576L, client.workspaceStatus().contextWindowTokens)
                    client.setModel(ConfigSetModelParams(providerId = "openai", model = "gpt-4o"))
                    val switchedCtx = client.workspaceStatus().contextWindowTokens
                    assertNotNull(switchedCtx)
                    assertTrue("Expected positive contextWindowTokens after live model switch, got $switchedCtx", switchedCtx!! > 0L)

                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    assertTrue(client.runTurnAndAwait(sid, "spawn-two-subagents", interactive = true).succeeded)
                    assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))
                    val wts = client.listWorktrees(sid).worktrees
                    assertTrue("Expected >=2 isolated worktrees for parallel worker subagents, got $wts", wts.size >= 2)
                    assertTrue(wts.all { it.dirty && "shared.txt" in it.changedFiles })
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun planModeInjectsReadOnlyInstructionsIntoModelPrompt() = runBlocking {
        val ws = temp.newFolder("plan-prompt-ws").toPath()
        val store = temp.newFolder("plan-prompt-st").toPath()
        val captured = mutableListOf<String>()
        val cfg = DesktopHostConfig(
            ws, store, DesktopModelConfig("openai", "gpt-5", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-1", stream = false),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF, planMode = true,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, modelHttpTransport = capturingTextTransport(captured, "structured plan")).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(interactive = true)
                    assertTrue(client.workspaceStatus().planMode)
                    val sid = client.createSession(SessionCreateParams(title = "plan-prompt")).sessionId
                    assertTrue(client.runTurnAndAwait(sid, "plan refactor", interactive = true).succeeded)
                    assertTrue("Expected Plan Mode instructions in prompt: ${captured.single()}", "Plan Mode is ACTIVE" in captured.single())
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test
    fun planModeShellClassifierAllowsReadOnlyAndBlocksMutations() {
        assertTrue(DesktopPlanMode.isReadOnlyShellCommand("ls -la && git status && rg TODO src"))
        assertTrue(DesktopPlanMode.isReadOnlyShellCommand("find src -name '*.kt' | sort | head -n 20"))
        assertFalse(DesktopPlanMode.isReadOnlyShellCommand("rm -f a.txt"))
        assertFalse(DesktopPlanMode.isReadOnlyShellCommand("echo hi > a.txt"))
        assertFalse(DesktopPlanMode.isReadOnlyShellCommand("find . -delete"))
        assertFalse(DesktopPlanMode.isReadOnlyShellCommand("git commit -m 'bad'"))
        assertFalse(DesktopPlanMode.isReadOnlyShellCommand("echo \$(rm -rf /)"))
    }

    private fun writeSkill(path: Path, name: String, desc: String) {
        Files.createDirectories(path.parent)
        Files.writeString(path, "---\nname: $name\ndescription: $desc\n---\n# $name\nInstructions.\n", StandardCharsets.UTF_8)
    }

    private fun capturingTextTransport(captured: MutableList<String>, reply: String): HttpTransport = sseScriptTransport { req ->
        captured += req.body?.decodeToString().orEmpty()
        textResp(reply)
    }

    private fun subagentWorktreeTransport(): HttpTransport = sseScriptTransport { request ->
        val msgs = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject["messages"]?.jsonArray ?: JsonArray(emptyList())
        val tools = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" }
        val all = msgs.toString()
        when {
            "edit-sub-a" in all && tools.isEmpty() -> toolCallsResp(listOf(Triple("wa", "write_file", """{"path":"shared.txt","content":"sub-a\n"}""")))
            "edit-sub-b" in all && tools.isEmpty() -> toolCallsResp(listOf(Triple("wb", "write_file", """{"path":"shared.txt","content":"sub-b\n"}""")))
            "spawn-two-subagents" in all && tools.isEmpty() -> toolCallsResp(listOf(
                Triple("s1", "spawn_subagent", """{"prompt":"edit-sub-a","label":"sub-a","preset":"worker"}"""),
                Triple("s2", "spawn_subagent", """{"prompt":"edit-sub-b","label":"sub-b","preset":"worker"}"""),
            ))
            "spawn-two-subagents" in all && tools.size == 2 -> {
                val ids = tools.mapNotNull { t ->
                    val raw = t.jsonObject["content"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    runCatching { Json.parseToJsonElement(raw).jsonObject["child_session_id"]?.jsonPrimitive?.content }.getOrNull()
                }
                toolCallsResp(ids.mapIndexed { idx, cid -> Triple("aw$idx", "await_subagent", """{"child_session_id":"$cid"}""") })
            }
            else -> textResp("done")
        }
    }

    private fun sseScriptTransport(compute: (HttpRequest) -> String): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = true
        override suspend fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), compute(request).encodeToByteArray())
        override fun stream(request: HttpRequest) = flow {
            val msg = Json.parseToJsonElement(compute(request)).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val calls = msg["tool_calls"]?.jsonArray
            val delta = if (!calls.isNullOrEmpty()) {
                val arr = calls.mapIndexed { idx, cEl ->
                    val c = cEl.jsonObject; val fn = c["function"]!!.jsonObject
                    """{"index":$idx,"id":${c["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}"""
                }.joinToString(",")
                """{"choices":[{"delta":{"tool_calls":[$arr]}}]}"""
            } else {
                """{"choices":[{"delta":{"content":${msg["content"]}}}]}"""
            }
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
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

    private fun textResp(text: String) = """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}"""

    private fun toolCallsResp(calls: List<Triple<String, String, String>>): String {
        val arr = calls.joinToString(",") { (id, name, args) ->
            """{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}"""
        }
        return """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[$arr]}}]}"""
    }
}
