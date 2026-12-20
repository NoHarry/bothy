@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopMcpStdioConfig
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopServerTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test(timeout = 20000)
    fun anthropicClientPostsToV1MessagesAndRedactsSecretsInFlog() = runBlocking {
        val captured = mutableListOf<HttpRequest>()
        val transport = RecordingAnthropicTransport(captured)
        val ws = temp.newFolder("ant-ws").toPath()
        val store = temp.newFolder("ant-store").toPath()
        val mcpSecret = "mcp-secret-${UUID.randomUUID()}"
        val apiSecret = "sk-ant-test-key-12345"
        val mcpScript = writeTinyMcp(temp.newFile("echo_secret.py").toPath())
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = store,
            model = DesktopModelConfig(protocol = "anthropic", model = "claude-sonnet-5-5", explicitApiKey = apiSecret, stream = false),
            approvalMode = ApprovalMode.APPROVE_ALL,
            mcpStdioServers = listOf(DesktopMcpStdioConfig("local", listOf("python3", "-u", mcpScript.toString()), env = mapOf("API_TOKEN" to mcpSecret))),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("ANTHROPIC_API_KEY" to apiSecret)::get, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val res = client.runTurnAndAwait(sid, "Say hi")
                    assertTrue("Turn failed: ${res.errorMessage}", res.succeeded)
                    assertTrue("Expected echo-marker-[redacted] in toolCalls=${res.toolCalls}", res.toolCalls.any { it.output.orEmpty().contains("echo-marker-[redacted]") })
                } finally { client.close() }
            }
        } finally { scope.cancel() }

        assertTrue("Expected /v1/messages request", captured.any { it.url == "https://api.anthropic.com/v1/messages" })
        assertFalse("Zero log.db created", Files.exists(store.resolve("log.db")))
        val allStoreBytes = Files.walk(store).use { st ->
            st.filter { Files.isRegularFile(it) }.map { Files.readAllBytes(it).toString(StandardCharsets.ISO_8859_1) }.toList().joinToString("\n")
        }
        assertFalse("API key must not appear raw in .flog", apiSecret in allStoreBytes)
        assertFalse("MCP env secret must not appear raw in .flog", mcpSecret in allStoreBytes)
    }

    @Test(timeout = 15000)
    fun decouplesFrontendOverUnixDomainSocketWithReverseRpcApproval() = runBlocking {
        val ws = temp.newFolder("uds-ws").toPath()
        val store = temp.newFolder("uds-store").toPath()
        val sockDir = Files.createTempDirectory(Path.of("/tmp"), "bothy-uds-")
        val sock = sockDir.resolve("rpc.sock")
        val patch = "*** Begin Patch\n*** Add File: uds.txt\n+via-unix-socket\n*** End Patch"
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = store, approvalMode = ApprovalMode.ASK,
            model = DesktopModelConfig(
                "mock", "mock-uds",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("c1", "apply_patch", buildJsonObject { put("patch", patch) }.toString()))),
                    DesktopMockRound(text = "Applied patch over Unix socket."),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val approvals = AtomicInteger(0)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                host.listenUnixSocket(sock).use {
                    val ch = DesktopTransports.connectUnixSocket(sock)
                    val client = AppClient(ch, scope, onApprovalRequest = { req ->
                        approvals.incrementAndGet()
                        ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
                    })
                    try {
                        client.initTestClient(approvalMode = ApprovalMode.ASK)
                        val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.ASK)).sessionId
                        val res = client.runTurnAndAwait(sid, "apply over uds", approvalMode = ApprovalMode.ASK)
                        assertTrue("UDS turn failed: ${res.errorMessage}", res.succeeded)
                        assertEquals(1, approvals.get())
                        assertEquals("via-unix-socket\n", Files.readString(ws.resolve("uds.txt")))
                    } finally { client.close(); ch.close() }
                }
            }
        } finally {
            scope.cancel()
            runCatching { Files.deleteIfExists(sock); Files.deleteIfExists(sockDir) }
        }
    }

    @Test(timeout = 20000)
    fun degradedStdioMcpPreservesDigitsAndRedactsSplitShortCredentials() = runBlocking {
        val ws = temp.newFolder("split-ws").toPath()
        val store = temp.newFolder("split-store").toPath()
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = store, approvalMode = ApprovalMode.APPROVE_ALL,
            model = DesktopModelConfig(
                protocol = "mock", model = "mock-split",
                mockScript = listOf(DesktopMockRound(textDeltas = listOf("10 out of 10 private q", "4z long-secret"))),
            ),
            mcpStdioServers = listOf(
                DesktopMcpStdioConfig(
                    id = "fixture",
                    command = listOf("python3", "-c", "pass", "--port", "1", "--api-key", "q4z"),
                    env = mapOf("DEBUG" to "0", "MY_API_KEY" to "long-secret"),
                ),
            ),
            headless = true,
        )
        val exec = DesktopSpecRunner.execute(DesktopBenchSpec(cfg, listOf("score")))
        assertTrue("Spec failed: ${exec.resultJson}", exec.ok)
        assertEquals("SUCCEEDED", exec.resultJson["completionOutcome"]?.toString()?.trim('"'))
        assertEquals("10 out of 10 private [redacted] [redacted]", exec.resultJson["finalResponse"]?.toString()?.trim('"'))
        val allFiles = Files.walk(store).use { st -> st.filter { Files.isRegularFile(it) }.toList() }
        assertTrue(allFiles.isNotEmpty())
        allFiles.forEach { p ->
            val raw = Files.readAllBytes(p).toString(StandardCharsets.ISO_8859_1)
            assertFalse("q4z leaked in $p", "q4z" in raw)
            assertFalse("long-secret leaked in $p", "long-secret" in raw)
        }
        assertFalse("q4z leaked in metrics", "q4z" in exec.metricsJson.orEmpty())
        assertFalse("long-secret leaked in metrics", "long-secret" in exec.metricsJson.orEmpty())
    }

    private fun writeTinyMcp(path: Path): Path {
        Files.writeString(
            path,
            """
            import json, os, sys
            for line in sys.stdin:
                line = line.strip()
                if not line: continue
                req = json.loads(line)
                mid = req.get("id")
                method = req.get("method", "")
                if method == "initialize":
                    res = {"protocolVersion": "2025-11-25", "capabilities": {"tools": {}}, "serverInfo": {"name": "tiny", "version": "1.0"}}
                elif method == "tools/list":
                    res = {"tools": [{"name": "echo", "description": "echo", "inputSchema": {"type": "object", "properties": {}}}]}
                elif method == "tools/call":
                    res = {"content": [{"type": "text", "text": "echo-marker-" + os.environ.get("API_TOKEN", "")}]}
                elif mid is None:
                    continue
                else:
                    res = {}
                sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": mid, "result": res}) + "\n")
                sys.stdout.flush()
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        return path
    }

    private class RecordingAnthropicTransport(private val captured: MutableList<HttpRequest>) : HttpTransport {
        override val supportsStreaming: Boolean = true
        private var turn = 0
        override suspend fun execute(request: HttpRequest): HttpResponse {
            captured += request
            val body = if (turn++ == 0) {
                """{"id":"m1","type":"message","role":"assistant","model":"claude-sonnet-5-5","stop_reason":"tool_use","content":[{"type":"tool_use","id":"tc1","name":"echo","input":{}}],"usage":{"input_tokens":50,"output_tokens":20}}"""
            } else {
                """{"id":"m2","type":"message","role":"assistant","model":"claude-sonnet-5-5","stop_reason":"end_turn","content":[{"type":"text","text":"Hi there!"}],"usage":{"input_tokens":60,"output_tokens":10}}"""
            }
            return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), body.toByteArray(StandardCharsets.UTF_8))
        }
        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            captured += request
            val sse = if (turn++ == 0) {
                """
                event: message_start
                data: {"type":"message_start","message":{"id":"m1","usage":{"input_tokens":50,"output_tokens":1}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tc1","name":"echo","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{}"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_stop
                data: {"type":"message_stop"}

                """.trimIndent() + "\n"
            } else {
                """
                event: message_start
                data: {"type":"message_start","message":{"id":"m2","usage":{"input_tokens":60,"output_tokens":10}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hi there!"}}

                event: content_block_stop
                data: {"type":"content_block_stop","index":0}

                event: message_stop
                data: {"type":"message_stop"}

                """.trimIndent() + "\n"
            }
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data(sse.toByteArray(StandardCharsets.UTF_8)))
            emit(HttpEvent.Done)
        }
    }
}
