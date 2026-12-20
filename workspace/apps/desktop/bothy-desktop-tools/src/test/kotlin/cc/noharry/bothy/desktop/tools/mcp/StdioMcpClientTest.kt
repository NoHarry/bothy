@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.mcp

import cc.noharry.agent.mcp.McpCallOptions
import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpListChangedKind
import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolProviderStatus
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StdioMcpClientTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    @Test
    fun answersServerPingsHandlesMalformedNotificationsAndIsolatesStderr() = runBlocking {
        val script = writeMockMcpScript()
        val client = StdioMcpClient(
            StdioMcpServerConfig(
                id = "mock-stdio",
                command = listOf("python3", "-u", script.toAbsolutePath().toString()),
            ),
        )
        val notifications = CopyOnWriteArrayList<McpServerNotification>()
        val unsubscribe = client.addNotificationListener { notifications += it }
        try {
            val provider = McpToolProvider(client = client, serverId = "mock-stdio", displayName = "Mock Stdio")
            assertEquals(ToolProviderStatus.CONNECTED, provider.initialize(ToolInitializeContext()).status)
            assertEquals(listOf("echo_tool", "ping_client", "crash_write"), provider.listTools().map { it.name })

            val pingRes = provider.callTool("ping_client", "{}", ToolCallContext("s1", "r1", "t1", "op1"))
            assertTrue("Server-initiated ping should succeed, got: ${pingRes.resultJson}", pingRes.success)
            assertTrue(pingRes.resultJson.contains("pings_ok"))

            val echoRes = provider.callTool("echo_tool", """{"msg":"hi-mcp"}""", ToolCallContext("s1", "r1", "t1", "op2"))
            assertTrue(echoRes.success && echoRes.resultJson.contains("echo:hi-mcp"))
            delay(150L)
            assertTrue(notifications.any { it is McpServerNotification.ListChanged && it.kind == McpListChangedKind.TOOLS })
            assertTrue(client.recentStderr().contains("stderr-diagnostic-line"))
        } finally {
            unsubscribe()
            client.close()
        }
    }

    @Test
    fun crashReturnsUnknownOutcomeAndReconnectsCleanlyOnNewGeneration() = runBlocking {
        val script = writeMockMcpScript()
        val client = StdioMcpClient(
            StdioMcpServerConfig(
                id = "crash-stdio",
                command = listOf("python3", "-u", script.toAbsolutePath().toString()),
            ),
        )
        try {
            assertTrue(client.connect().ok)
            val outcome = client.callTool(
                name = "crash_write",
                arguments = buildJsonObject { put("x", 1) },
                idempotent = false,
                options = McpCallOptions(idempotent = false, timeoutMillis = 5_000L),
            )
            assertTrue("Expected UnknownOutcome on crash during write, got $outcome", outcome is McpCallOutcome.UnknownOutcome)

            // Reconnect must cleanly spawn a fresh generation and succeed
            val after = client.callTool(
                name = "echo_tool",
                arguments = buildJsonObject { put("msg", "reconnected") },
                idempotent = true,
            )
            assertTrue("Expected Complete after reconnect, got $after", after is McpCallOutcome.Complete)
        } finally {
            client.close()
        }
    }

    private fun writeMockMcpScript() = temp.newFile("mock_mcp.py").toPath().also { file ->
        Files.writeString(file, MOCK_MCP_PYTHON)
    }

    private companion object {
        val MOCK_MCP_PYTHON = """
            import json, sys

            def send(obj):
                sys.stdout.write(json.dumps(obj) + "\n")
                sys.stdout.flush()

            sys.stderr.write("stderr-diagnostic-line\n")
            sys.stderr.flush()

            for line in sys.stdin:
                line = line.strip()
                if not line: continue
                msg = json.loads(line)
                mid, method = msg.get("id"), msg.get("method")
                if method == "initialize":
                    send({"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2025-11-25", "capabilities": {"tools": {"listChanged": True}}, "serverInfo": {"name": "mock-stdio", "version": "1.0"}}})
                elif method == "tools/list":
                    send({"jsonrpc": "2.0", "id": mid, "result": {"tools": [
                        {"name": "echo_tool", "description": "Echo", "inputSchema": {"type": "object", "properties": {"msg": {"type": "string"}}}},
                        {"name": "ping_client", "description": "Send server pings", "inputSchema": {"type": "object"}},
                        {"name": "crash_write", "description": "Crash mid-call", "inputSchema": {"type": "object"}}
                    ]}})
                elif method == "tools/call":
                    params = msg.get("params", {})
                    name = params.get("name")
                    if name == "crash_write": sys.exit(1)
                    if name == "ping_client":
                        send({"jsonrpc": "2.0", "id": 999, "method": "ping", "params": {}})
                        r1 = json.loads(sys.stdin.readline())
                        send({"jsonrpc": "2.0", "id": "str-ping-1", "method": "ping", "params": {}})
                        r2 = json.loads(sys.stdin.readline())
                        send({"jsonrpc": "2.0", "method": "notifications/progress", "params": {"progress": []}})
                        ok = r1.get("id") == 999 and "result" in r1 and r2.get("id") == "str-ping-1" and "result" in r2
                        send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": "pings_ok" if ok else "pings_fail"}]}})
                        continue
                    text = "echo:" + params.get("arguments", {}).get("msg", "")
                    send({"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}})
                    send({"jsonrpc": "2.0", "method": "notifications/tools/list_changed", "params": {}})
        """.trimIndent()
    }
}
