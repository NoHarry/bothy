@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.bothy.desktop.protocol.DesktopMcpHttpConfig
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoundFourTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test
    fun bothyHomeControlsConfigAndWorkspaceStorageRoot() {
        val home = temp.newFolder().toPath()
        val custom = temp.newFolder().toPath()
        for (env in listOf(null, " ", custom.toString())) {
            val expected = if (env.isNullOrBlank()) home.resolve(".bothy") else custom
            Files.createDirectories(expected)
            Files.writeString(expected.resolve("config.json"), """{"model":"mock/${expected.fileName}"}""")
            val cfg = DesktopConfigLoader.load(envLookup = { if (it == "BOTHY_HOME") env else null }, defaultHomeDir = home)
            assertEquals(expected.fileName.toString(), cfg.model.model)
            assertTrue(cfg.storageDir.toAbsolutePath().normalize().startsWith(expected.resolve("data").toAbsolutePath().normalize()))
        }
    }

    @Test(timeout = 20000)
    fun identicalExecCallsHaveIndependentSessionsAndWaitForRelease() = runBlocking {
        val args = """{"command":"if mkdir once 2>/dev/null; then exit 0; fi; while ! test -f release; do sleep 0.02; done; exit $(cat release)","yield_ms":400}"""
        val ws = temp.newFolder("ws-exec").toPath()
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = temp.newFolder().toPath(), approvalMode = ApprovalMode.APPROVE_ALL,
            model = DesktopModelConfig(
                "mock", "test",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("first", "exec_command", args))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("second", "exec_command", args))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("finish", "poll_process", """{"session_id":"proc-2","wait_ms":3000}"""))),
                    DesktopMockRound("done"),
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
                    val res = client.runTurnAndAwait(
                        sid, "execute twice",
                        onToolCompleted = { item ->
                            if ("\"running\":true" in item.output.orEmpty()) {
                                val release = ws.resolve("release")
                                Files.move(Files.writeString(release.resolveSibling("code"), "0"), release)
                            }
                        },
                    )
                    assertTrue(res.succeeded)
                    assertEquals(3, res.toolCalls.size)
                    assertTrue("\"exit_code\":0" in res.toolCalls[0].output.orEmpty())
                    assertTrue("\"running\":true" in res.toolCalls[1].output.orEmpty())
                    assertTrue("\"command_succeeded\":true" in res.toolCalls[2].output.orEmpty())
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun defaultMcpTransportNeverFollowsCrossOriginRedirects() = runBlocking {
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val attempts = CopyOnWriteArrayList<Map<String, List<String>>>()
        val leaked = CopyOnWriteArrayList<Map<String, List<String>>>()
        other.createContext("/") { ex ->
            leaked += ex.requestHeaders
            ex.sendResponseHeaders(403, -1); ex.close()
        }
        origin.createContext("/") { ex ->
            ex.use { serveRedirect(it, other.address.port, attempts) }
        }
        origin.start(); other.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val srv = DesktopMcpHttpConfig(
                "local", "http://127.0.0.1:${origin.address.port}/mcp",
                mapOf("Authorization" to "Bearer fixture", "x-api-key" to "fixture-key"),
            )
            val cfg = DesktopHostConfig(
                workspaceDir = temp.newFolder("ws-redir").toPath(), storageDir = temp.newFolder("st-redir").toPath(),
                model = DesktopModelConfig("mock", "test", mockScript = listOf(DesktopMockRound("done"))),
                approvalMode = ApprovalMode.APPROVE_ALL, mcpHttpServers = listOf(srv),
            )
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    runCatching { client.runTurnAndAwait(sid, "ping") }
                } finally { client.close() }
            }
            assertTrue("Expected MCP origin request", attempts.isNotEmpty())
            assertTrue("Cross-origin redirect target must never receive auth headers", leaked.isEmpty())
        } finally {
            scope.cancel(); origin.stop(0); other.stop(0)
        }
    }

    private fun serveRedirect(ex: HttpExchange, otherPort: Int, attempts: CopyOnWriteArrayList<Map<String, List<String>>>) {
        ex.requestBody.readBytes()
        attempts += ex.requestHeaders
        ex.responseHeaders.add("Location", "http://127.0.0.1:$otherPort/steal")
        ex.sendResponseHeaders(307, -1)
    }
}
