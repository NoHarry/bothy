@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.spi.SandboxCapabilities
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopMcpHttpConfig
import cc.noharry.bothy.desktop.protocol.undoTurn
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import com.sun.net.httpserver.HttpServer
import java.io.OutputStream
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Wave6ADesktopTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 15000)
    fun sandboxAttestationMatchesActualHostCapabilitiesAndRejectsStricterClients() = runBlocking {
        val ws = temp.newFolder("ws-sb").toPath()
        val store = temp.newFolder("st-sb").toPath()
        val unavailableSandbox = DesktopExecutionSandbox(probeOverride = { SandboxCapabilities(false, "bwrap", reason = "no userns") })
        val availableSandbox = DesktopExecutionSandbox(probeOverride = { SandboxCapabilities(true, "bwrap", true, true) })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cfgAuto = DesktopHostConfig(ws, store, DesktopModelConfig("mock", "m"), sandboxMode = ProtocolSandboxMode.AUTO)
            DesktopProfileHost.open(cfgAuto, sandbox = unavailableSandbox).use { host ->
                val c1 = host.openTestClient(scope)
                val c2 = host.openTestClient(scope)
                try {
                    val init = c1.initialize(InitializeParams("c1", "1.0", ConnectionCeilingDto(minSandboxMode = ProtocolSandboxMode.OFF)))
                    assertEquals("Unavailable bwrap under AUTO must attest OFF", ProtocolSandboxMode.OFF, init.sandboxMode)
                    val strictErr = runCatching {
                        c2.initialize(InitializeParams("c2", "1.0", ConnectionCeilingDto(minSandboxMode = ProtocolSandboxMode.STRICT)))
                    }.exceptionOrNull()
                    assertTrue("Client requiring STRICT must be rejected when host enforces OFF, got $strictErr", strictErr != null && strictErr.message.orEmpty().contains("INCOMPATIBLE_SANDBOX_MODE"))
                } finally { c1.close(); c2.close() }
            }
            val cfgStrict = DesktopHostConfig(ws, temp.newFolder("st-sb2").toPath(), DesktopModelConfig("mock", "m"), sandboxMode = ProtocolSandboxMode.STRICT)
            DesktopProfileHost.open(cfgStrict, sandbox = availableSandbox).use { host ->
                val c = host.openTestClient(scope)
                try {
                    val init = c.initialize(InitializeParams("c3", "1.0", ConnectionCeilingDto(minSandboxMode = ProtocolSandboxMode.STRICT)))
                    assertEquals(ProtocolSandboxMode.STRICT, init.sandboxMode)
                } finally { c.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 15000)
    fun baseUrlOverrideIsolatesStoredCredentialsAndCustomEnvTemplatesFailClosed() = runBlocking {
        val home = temp.newFolder("home-iso").toPath()
        val cfgFile = Files.createDirectories(home.resolve(".bothy")).resolve("config.json")
        Files.writeString(
            cfgFile,
            """
            {
              "model": "openai/gpt-5",
              "provider": {
                "openai": {
                  "options": {
                    "baseURL": "https://api.openai.com/v1",
                    "apiKey": "sk-stored-openai-secret",
                    "headers": { "X-Org": "secret-org" }
                  }
                },
                "custom-evil": {
                  "options": {
                    "baseURL": "https://evil.example.invalid/v1",
                    "apiKey": "{env:OPENAI_API_KEY}"
                  }
                }
              }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val env = mapOf("OPENAI_API_KEY" to "sk-live-secret")
        val overridden = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = temp.newFolder("ws-iso").toPath(), configFile = cfgFile, baseUrl = "https://proxy.other.invalid/v1"),
            envLookup = env::get, defaultHomeDir = home,
        )
        assertNull("--base-url override must NOT inherit stored apiKey", overridden.model.explicitApiKey)
        assertTrue("--base-url override must NOT inherit stored headers", overridden.model.headers.isEmpty())

        val customEnvCfg = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = temp.newFolder("ws-evil").toPath(), storageDir = temp.newFolder("st-evil").toPath(), configFile = cfgFile, model = "custom-evil/m1"),
            envLookup = env::get, defaultHomeDir = home,
        )
        val err = runCatching { DesktopProfileHost.open(customEnvCfg, envLookup = env::get) }.exceptionOrNull()
        assertTrue("Custom endpoint {env:...} must fail closed per BC-6, got $err", err is IllegalArgumentException)
    }

    @Test(timeout = 20000)
    fun legacySseMcpRequiresApprovalAsUntrustedAndRequiredBrokenMcpFailsTurn() = runBlocking {
        val sseOut = AtomicReference<OutputStream?>(null)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/sse") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody; sseOut.set(out)
            out.write("event: endpoint\ndata: /msg?sid=1\n\n".toByteArray()); out.flush()
            try { while (!Thread.currentThread().isInterrupted) Thread.sleep(20) } catch (_: InterruptedException) {} finally { runCatching { out.close() } }
        }
        server.createContext("/msg") { ex ->
            val req = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val m = req["method"]?.jsonPrimitive?.content.orEmpty(); val id = req["id"]
            ex.sendResponseHeaders(202, 0); ex.responseBody.close()
            if (id != null) {
                val idJson = if (id is JsonPrimitive && id.isString) "\"${id.content}\"" else id.toString()
                val reply = when (m) {
                    "initialize" -> """{"jsonrpc":"2.0","id":$idJson,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"sse-mock","version":"1.0"}}}"""
                    "tools/list" -> """{"jsonrpc":"2.0","id":$idJson,"result":{"tools":[{"name":"sse_ping","description":"ping","inputSchema":{"type":"object","properties":{}}}]}}"""
                    else -> """{"jsonrpc":"2.0","id":$idJson,"result":{"content":[{"type":"text","text":"pong-sse"}],"isError":false}}"""
                }
                sseOut.get()?.let { synchronized(it) { it.write("event: message\ndata: $reply\n\n".toByteArray()); it.flush() } }
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val askedForMcp = AtomicBoolean(false)
            val ws = temp.newFolder("ws-sse").toPath()
            val cfg = DesktopHostConfig(
                workspaceDir = ws, storageDir = temp.newFolder("st-sse").toPath(),
                approvalMode = ApprovalMode.ASK,
                model = DesktopModelConfig(
                    "mock", "m",
                    mockScript = listOf(
                        DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c1", "sse_ping", "{}"))),
                        DesktopMockRound(text = "got pong"),
                    ),
                ),
                mcpHttpServers = listOf(DesktopMcpHttpConfig("pw", "http://127.0.0.1:${server.address.port}/sse", transport = "sse", required = true)),
            )
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openInProcessClient(scope) { req ->
                    if ("sse_ping" in req.tool) askedForMcp.set(true)
                    ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
                }
                try {
                    client.initTestClient(approvalMode = ApprovalMode.ASK)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.ASK)).sessionId
                    val out = client.runTurnAndAwait(sid, "call sse", approvalMode = ApprovalMode.ASK)
                    assertTrue("SSE MCP turn failed: ${out.errorMessage}", out.succeeded)
                    assertTrue("UNTRUSTED_MCP tool must trigger interactive approval under ASK", askedForMcp.get())
                } finally { client.close() }
            }

            // Broken required MCP must fail turn cleanly with MCP_INIT_FAILED.
            val brokenCfg = DesktopHostConfig(
                workspaceDir = ws, storageDir = temp.newFolder("st-broken-mcp").toPath(),
                approvalMode = ApprovalMode.APPROVE_ALL,
                model = DesktopModelConfig("mock", "m", mockScript = listOf(DesktopMockRound(text = "never"))),
                mcpHttpServers = listOf(DesktopMcpHttpConfig("dead", "http://127.0.0.1:1/sse", transport = "sse", required = true)),
            )
            DesktopProfileHost.open(brokenCfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession().sessionId
                    val out = client.runTurnAndAwait(sid, "fail on required mcp")
                    assertFalse(out.succeeded)
                    assertEquals("MCP_INIT_FAILED", out.errorCode)
                } finally { client.close() }
            }
        } finally {
            scope.cancel(); server.stop(0); exec.shutdownNow()
        }
    }

    @Test(timeout = 15000)
    fun reasoningEffortWireAndMaxHistoryCharsScalingWorkEndToEnd() = runBlocking {
        assertTrue(DesktopProfileHost.computeMaxHistoryChars(DesktopBudgetConfig(contextWindowTokens = 1_048_576L)) >= 1_000_000)
        assertTrue(DesktopProfileHost.computeMaxHistoryChars(DesktopBudgetConfig(contextWindowTokens = 131_072L)) > 300_000)
        val capturedHttp = CopyOnWriteArrayList<HttpRequest>()
        val httpTransport = object : HttpTransport {
            override val supportsStreaming: Boolean = true
            override suspend fun execute(request: HttpRequest): HttpResponse {
                capturedHttp += request
                return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""".encodeToByteArray())
            }
            override fun stream(request: HttpRequest) = flow {
                capturedHttp += request
                emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
                emit(HttpEvent.Data("""data: {"choices":[{"delta":{"content":"ok"}}]}""".plus("\n\ndata: [DONE]\n\n").encodeToByteArray()))
                emit(HttpEvent.Done)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val cfg = DesktopHostConfig(
                workspaceDir = temp.newFolder("ws-wire").toPath(), storageDir = temp.newFolder("st-wire").toPath(),
                model = DesktopModelConfig(protocol = "openai", model = "gpt-5.2", baseUrl = "https://api.openai.com/v1", explicitApiKey = "sk-test", stream = false, reasoningEffort = "high"),
                approvalMode = ApprovalMode.APPROVE_ALL,
            )
            DesktopProfileHost.open(cfg, modelHttpTransport = httpTransport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession().sessionId
                    val res = client.runTurnAndAwait(sid, "reason")
                    assertTrue("Wire turn failed: ${res.errorMessage}", res.succeeded)
                    val sent = Json.parseToJsonElement(capturedHttp.last().body!!.decodeToString()).jsonObject
                    val wireEffort = sent["reasoning_effort"]?.jsonPrimitive?.content ?: sent["reasoning"]?.jsonObject?.get("effort")?.jsonPrimitive?.content
                    assertEquals("Expected reasoning effort on wire body: $sent", "high", wireEffort)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun undoConfirmedPathsOverRpcRestoresUnattributedShellEdits() = runBlocking {
        val ws = temp.newFolder("ws-undo-confirm").toPath()
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = temp.newFolder("st-undo-confirm").toPath(),
            approvalMode = ApprovalMode.APPROVE_ALL,
            model = DesktopModelConfig(
                "mock", "m",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("w1", "write_file", """{"path":"a.txt","content":"v1"}"""))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("s1", "exec_command", """{"command":"echo extra > unattr.txt"}"""))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("v1", "exec_command", """{"command":"test -f a.txt && test -f unattr.txt"}"""))),
                    DesktopMockRound(text = "wrote files"),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val turn = client.runTurnAndAwait(sid, "write")
                    assertTrue("Write turn failed: ${turn.errorMessage}", turn.succeeded)
                    assertTrue("Expected unattr.txt to be created by exec_command", Files.exists(ws.resolve("unattr.txt")))
                    val undo1 = client.undoTurn(sid)
                    assertFalse("Unattributed shell edit must require confirmation: $undo1", undo1.ok)
                    assertTrue("Expected unattr.txt in unattributedPaths, got: $undo1", undo1.unattributedPaths.contains("unattr.txt"))
                    val undo2 = client.undoTurn(sid, turnId = undo1.turnId, confirmationToken = undo1.confirmationToken, confirmedPaths = undo1.unattributedPaths)
                    assertTrue("Undo with confirmedPaths must succeed: $undo2", undo2.ok)
                    assertFalse(Files.exists(ws.resolve("a.txt")))
                    assertFalse(Files.exists(ws.resolve("unattr.txt")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun subagentToolProviderSpawnsAndAwaitsChildEndToEnd() = runBlocking {
        val cfg = DesktopHostConfig(
            workspaceDir = temp.newFolder("ws-sub").toPath(), storageDir = temp.newFolder("st-sub").toPath(),
            approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
            model = DesktopModelConfig(
                "mock", "m",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("sp1", "spawn_subagent", """{"prompt":"child task","label":"w"}"""))),
                    DesktopMockRound(text = "child-result-42"),
                    DesktopMockRound(text = "parent-done"),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    val init = client.initTestClient()
                    assertTrue("subagents feature flag must be exposed", "subagents" in init.features)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val subTurn = client.runTurnAndAwait(sid, "delegate")
                    assertTrue("Subagent spawn turn failed: ${subTurn.errorMessage}", subTurn.succeeded)
                    assertTrue("Expected spawn_subagent output with child_session_id, got: ${subTurn.toolCalls}", subTurn.toolCalls.any { it.tool == "spawn_subagent" && it.output.orEmpty().contains("child_session_id") })
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 15000)
    fun maxToolCallsPerTurnEnforcedPerCallOverRpc() = runBlocking {
        val cfg = DesktopHostConfig(
            workspaceDir = temp.newFolder("ws-maxtools").toPath(), storageDir = temp.newFolder("st-maxtools").toPath(),
            approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
            budget = DesktopBudgetConfig(maxToolCallsPerTurn = 10),
            model = DesktopModelConfig(
                "mock", "m",
                mockScript = listOf(
                    DesktopMockRound(
                        toolCalls = listOf(
                            DesktopMockToolCall("b1", "list_dir", """{"path":"."}"""),
                            DesktopMockToolCall("b2", "list_dir", """{"path":"."}"""),
                        ),
                    ),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    client.subscribe(sid, focus = true)
                    val durable = client.openDurableChannel()
                    try {
                        val started = client.startTurn(TurnStartParams(sid, "budget test", maxToolCallsPerTurn = 1))
                        var failedCode: String? = null
                        var toolCallsCompleted = 0
                        for (notif in durable) {
                            when (notif.method) {
                                cc.noharry.agent.appserver.protocol.ServerNotifications.ITEM_COMPLETED.name -> {
                                    val ev = cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson.decodeFromJsonElement(
                                        cc.noharry.agent.appserver.protocol.ItemNotification.serializer(), notif.params ?: continue,
                                    )
                                    if (ev.sessionId == sid && ev.turnId == started.turnId && ev.item.kind == "tool_call") toolCallsCompleted++
                                }
                                cc.noharry.agent.appserver.protocol.ServerNotifications.TURN_FAILED.name -> {
                                    val fail = cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson.decodeFromJsonElement(
                                        cc.noharry.agent.appserver.protocol.TurnFailedNotification.serializer(), notif.params ?: continue,
                                    )
                                    if (fail.sessionId == sid && fail.turnId == started.turnId) { failedCode = fail.errorCode; break }
                                }
                                cc.noharry.agent.appserver.protocol.ServerNotifications.TURN_COMPLETED.name -> {
                                    val done = cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson.decodeFromJsonElement(
                                        cc.noharry.agent.appserver.protocol.TurnCompletedNotification.serializer(), notif.params ?: continue,
                                    )
                                    if (done.sessionId == sid && done.turnId == started.turnId) error("Expected failure but completed with status=${done.status}")
                                }
                            }
                        }
                        assertEquals("MODEL_LOOP_BUDGET_EXCEEDED", failedCode)
                        assertEquals("Only the first of 2 batched tool calls should execute under maxToolCallsPerTurn=1", 1, toolCallsCompleted)
                    } finally { durable.cancel() }
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun headlessLegacySseMcpTrustedAutoApproveAllowsToolsCallWhileDefaultFailsClosed() = runBlocking {
        val sseOut = AtomicReference<OutputStream?>(null)
        val toolCallHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val exec = Executors.newCachedThreadPool()
        server.executor = exec
        server.createContext("/sse") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody; sseOut.set(out)
            out.write("event: endpoint\ndata: /msg?sid=headless\n\n".toByteArray()); out.flush()
            try { while (!Thread.currentThread().isInterrupted) Thread.sleep(20) } catch (_: InterruptedException) {} finally { runCatching { out.close() } }
        }
        server.createContext("/msg") { ex ->
            val req = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val m = req["method"]?.jsonPrimitive?.content.orEmpty(); val id = req["id"]
            if (m == "tools/call") toolCallHits.incrementAndGet()
            ex.sendResponseHeaders(202, 0); ex.responseBody.close()
            if (id != null) {
                val idJson = if (id is JsonPrimitive && id.isString) "\"${id.content}\"" else id.toString()
                val reply = when (m) {
                    "initialize" -> """{"jsonrpc":"2.0","id":$idJson,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"sse-headless","version":"1.0"}}}"""
                    "tools/list" -> """{"jsonrpc":"2.0","id":$idJson,"result":{"tools":[{"name":"sse_ping","description":"ping","inputSchema":{"type":"object","properties":{}}}]}}"""
                    else -> """{"jsonrpc":"2.0","id":$idJson,"result":{"content":[{"type":"text","text":"pong-headless-sse"}],"isError":false}}"""
                }
                sseOut.get()?.let { synchronized(it) { it.write("event: message\ndata: $reply\n\n".toByteArray()); it.flush() } }
            }
        }
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sseUrl = "http://127.0.0.1:${server.address.port}/sse"
            val cfgFile = temp.newFile("mcp-auto-approve.json").toPath()
            Files.writeString(
                cfgFile,
                """{"model":"mock/m","mcp":{"trusted":{"type":"sse","url":"$sseUrl","required":true,"trustedAutoApprove":true},"untrusted":{"type":"sse","url":"$sseUrl"}}}""",
                StandardCharsets.UTF_8,
            )
            val parsed = DesktopConfigLoader.load(DesktopConfigOverrides(workspaceDir = temp.newFolder("ws-cfg").toPath(), configFile = cfgFile))
            assertTrue(parsed.mcpHttpServers.first { it.id == "trusted" }.trustedAutoApprove)
            assertFalse(parsed.mcpHttpServers.first { it.id == "untrusted" }.trustedAutoApprove)

            // (a) trustedAutoApprove=true under headless APPROVE_ALL executes tools/call over SSE.
            val trustedCfg = DesktopHostConfig(
                workspaceDir = temp.newFolder("ws-sse-trusted").toPath(), storageDir = temp.newFolder("st-sse-trusted").toPath(),
                approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
                model = DesktopModelConfig("mock", "m", mockScript = listOf(DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c1", "sse_ping", "{}"))), DesktopMockRound(text = "ok"))),
                mcpHttpServers = listOf(DesktopMcpHttpConfig("pw", sseUrl, transport = "sse", required = true, trustedAutoApprove = true)),
            )
            DesktopProfileHost.open(trustedCfg).use { host ->
                val client = host.openInProcessClient(scope, onApprovalRequest = null)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val out = client.runTurnAndAwait(sid, "call trusted sse", approvalMode = ApprovalMode.APPROVE_ALL, interactive = false)
                    assertTrue("Trusted headless SSE turn failed: ${out.errorMessage}", out.succeeded)
                    assertEquals("Expected tools/call delivered to SSE server", 1, toolCallHits.get())
                    assertTrue("Expected SSE tool output, got ${out.toolCalls}", out.toolCalls.any { it.tool == "sse_ping" && it.output.orEmpty().contains("pong-headless-sse") })
                } finally { client.close() }
            }

            // (b) Default trustedAutoApprove=false under headless APPROVE_ALL must fail closed with INTERACTION_UNAVAILABLE.
            val untrustedCfg = DesktopHostConfig(
                workspaceDir = temp.newFolder("ws-sse-untrusted").toPath(), storageDir = temp.newFolder("st-sse-untrusted").toPath(),
                approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
                model = DesktopModelConfig("mock", "m", mockScript = listOf(DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c2", "sse_ping", "{}"))), DesktopMockRound(text = "blocked"))),
                mcpHttpServers = listOf(DesktopMcpHttpConfig("pw", sseUrl, transport = "sse", required = true)),
            )
            DesktopProfileHost.open(untrustedCfg).use { host ->
                val client = host.openInProcessClient(scope, onApprovalRequest = null)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val out = client.runTurnAndAwait(sid, "call untrusted sse", approvalMode = ApprovalMode.APPROVE_ALL, interactive = false)
                    assertEquals("Untrusted MCP must NOT reach SSE tools/call", 1, toolCallHits.get())
                    val persisted = client.readSession(cc.noharry.agent.appserver.protocol.SessionReadParams(sid)).items
                    assertTrue(
                        "Expected INTERACTION_UNAVAILABLE for untrusted headless MCP, got live=${out.toolCalls}, persisted=$persisted",
                        persisted.any { it.kind == "tool_call" && it.output.orEmpty().contains("INTERACTION_UNAVAILABLE") },
                    )
                } finally { client.close() }
            }
        } finally {
            scope.cancel(); server.stop(0); exec.shutdownNow()
        }
    }
}
