@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.McpRequests
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionForkParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.CreateTreeRequest
import cc.noharry.agent.store.OperationId
import cc.noharry.agent.store.PendingEvent
import cc.noharry.agent.store.SessionChange
import cc.noharry.agent.store.StreamId
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.deleteDesktopProvider
import cc.noharry.bothy.desktop.protocol.killDesktopProcess
import cc.noharry.bothy.desktop.protocol.listDesktopProcesses
import cc.noharry.bothy.desktop.protocol.listDesktopProviders
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopConsoleSupportPluginTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `multi-provider connect preserves first provider and delete removes only target`() = runBlocking {
        val ws = temp.newFolder("ws").toPath()
        val storage = temp.newFolder("storage").toPath()
        val cfgFile = temp.newFile("config.json").toPath()
        Files.writeString(
            cfgFile,
            """{"model":"openai/gpt-4o","provider":{"openai":{"api":"openai-completions","options":{"baseURL":"https://api.noharry.cc/v1","apiKey":"sk-first-secret"}}}}""",
        )
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = storage, configFile = cfgFile)
        val host = DesktopProfileHost.openFromOverrides(overrides, envLookup = { null })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = host.openInProcessClient(scope)
        try {
            client.initialize(InitializeParams("test", "1.0"))
            client.request(
                ClientRequests.CONFIG_CONNECT,
                ConfigConnectParams(
                    providerId = "deepseek",
                    baseUrl = "https://api.deepseek.com/v1",
                    wire = "openai-completions",
                    model = "deepseek-chat",
                    apiKey = "sk-second-secret",
                    setActive = false,
                ),
            )
            val listed = client.listDesktopProviders()
            assertEquals("openai", listed.activeProviderId)
            assertEquals(setOf("openai", "deepseek"), listed.providers.map { it.id }.toSet())
            val first = listed.providers.first { it.id == "openai" }
            val second = listed.providers.first { it.id == "deepseek" }
            assertEquals("https://api.noharry.cc/v1", first.baseUrl)
            assertEquals("api.noharry.cc", first.label)
            assertTrue(first.hasApiKey)
            assertTrue(first.active)
            assertEquals("https://api.deepseek.com/v1", second.baseUrl)
            assertEquals("deepseek", second.label)
            assertTrue(second.hasApiKey)
            assertFalse(second.active)

            // Disk config keeps both providers and their API keys intact.
            val disk = Json.parseToJsonElement(Files.readString(cfgFile)).jsonObject["provider"]!!.jsonObject
            assertEquals("sk-first-secret", disk["openai"]!!.jsonObject["options"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content)
            assertEquals("sk-second-secret", disk["deepseek"]!!.jsonObject["options"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content)

            // Deleting second leaves first completely intact.
            val del = client.deleteDesktopProvider("deepseek")
            assertTrue(del.deleted)
            val after = client.listDesktopProviders()
            assertEquals(listOf("openai"), after.providers.map { it.id })
            assertTrue(after.providers.first().hasApiKey)
        } finally {
            client.close()
            scope.cancel()
            host.close()
        }
    }

    @Test
    fun `usage services plugins mcp memory and data clear routes succeed on desktop`() = runBlocking {
        val ws = temp.newFolder("ws2").toPath()
        val storage = temp.newFolder("storage2").toPath()
        val cfgFile = temp.newFile("config2.json").toPath()
        Files.writeString(cfgFile, """{"model":"mock/default"}""")
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = storage, configFile = cfgFile)
        val host = DesktopProfileHost.openFromOverrides(overrides, envLookup = { null })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = host.openInProcessClient(scope)
        try {
            client.initialize(InitializeParams("test", "1.0"))
            assertTrue(client.request(ServiceRequests.LIST, Empty).services.isNotEmpty())
            val plugins = client.request(PluginRequests.LIST, Empty).plugins.map { it.id }
            assertTrue("desktop-kit" in plugins)
            assertTrue("desktop-console-support" in plugins)
            assertTrue(client.request(McpRequests.STATUS, Empty).titles.isEmpty())

            // Seed one session with usage events and verify usage/read aggregates real counts without double-counting reasoning.
            seedSessionWithUsage(host)
            val usage = client.request(UsageRequests.READ, Empty)
            assertTrue(usage.days.isNotEmpty())
            val allModelUsage = usage.days.values.flatMap { it.entries }
            assertTrue(allModelUsage.any { (m, u) -> m == "gpt-5" && u.inputTokens == 1200L && u.outputTokens == 300L && u.cacheReadTokens == 400L })

            // Memory write + read round-trip.
            val written = client.request(MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.OTHER, "Prefer KMP pure Kotlin"))
            assertTrue(written.created)
            val memRead = RequestMethod("memory/read", Empty.serializer(), MemoryView.serializer())
            val memView = client.request(memRead, Empty)
            assertTrue(memView.memories.any { it.content.contains("Prefer KMP pure Kotlin") })

            // Clear sessions + memory.
            val cleared = client.request(SettingsRequests.DATA_CLEAR, DataClearParams(also = listOf("memory")))
            assertTrue(cleared.cleared)
            assertTrue(client.request(UsageRequests.READ, Empty).days.isEmpty())
        } finally {
            client.close()
            scope.cancel()
            host.close()
        }
    }

    private suspend fun seedSessionWithUsage(host: DesktopProfileHost) {
        val tid = TreeId("tree-usage-1")
        val sid = SessionId("sess-usage-1")
        val now = System.currentTimeMillis()
        host.flogStore.createTree(CreateTreeRequest(treeId = tid, rootSessionId = sid, createdAtEpochMillis = now))
        val acq = host.flogStore.acquire(tid, "test") as AcquireResult.Acquired
        try {
            host.flogStore.commit(
                tid,
                SessionChange(
                    operationId = OperationId("op-usage-1"),
                    inputDigest = "d1",
                    authority = WriteAuthority.TreeOwner(tid, acq.lease.epoch),
                    events = listOf(
                        PendingEvent(
                            streamId = StreamId.forSession(sid),
                            type = "v2.turn.started",
                            payloadJson = """{"turnId":"t1","inputText":"hello"}""",
                            recordedAtEpochMillis = now,
                        ),
                        PendingEvent(
                            streamId = StreamId.forSession(sid),
                            type = "v2.model.request",
                            payloadJson = """{"turnId":"t1","round":1,"modelId":"gpt-5","providerId":"openai"}""",
                            recordedAtEpochMillis = now + 5L,
                        ),
                        PendingEvent(
                            streamId = StreamId.forSession(sid),
                            type = "v2.usage.recorded",
                            payloadJson = """{"turnId":"t1","round":1,"usage":{"in":1200,"out":300,"reason":50,"cr":400,"cw":0}}""",
                            recordedAtEpochMillis = now + 10L,
                        ),
                        PendingEvent(
                            streamId = StreamId.forSession(sid),
                            type = "v2.turn.finished",
                            payloadJson = """{"turnId":"t1","status":"COMPLETED"}""",
                            recordedAtEpochMillis = now + 20L,
                        ),
                    ),
                    committedAtEpochMillis = now + 20L,
                ),
            )
        } finally {
            acq.lease.release()
        }
    }

    @Test(timeout = 20000)
    fun `usage aggregation deduplicates forked turns and processes list and kill RPCs manage background tasks`() = runBlocking {
        val ws = temp.newFolder("ws-proc").toPath()
        val storage = temp.newFolder("st-proc").toPath()
        val script = listOf(
            DesktopMockRound(
                toolCalls = listOf(DesktopMockToolCall("p1", "exec_command", """{"command":"sleep 15","yield_ms":80}""")),
                inputTokens = 500, outputTokens = 100,
            ),
            DesktopMockRound(text = "started", inputTokens = 600, outputTokens = 50),
            DesktopMockRound(text = "fork-only-turn", inputTokens = 200, outputTokens = 25),
        )
        val cfg = DesktopHostConfig(
            ws, storage, DesktopModelConfig("mock", "gpt-5", mockScript = script),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initialize(InitializeParams("test", "1.0", ConnectionCeilingDto(interactive = true, maxApprovalMode = ApprovalMode.APPROVE_ALL)))
                    val s1 = client.createSession(SessionCreateParams(title = "orig", approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    assertTrue(client.runTurnAndAwait(s1, "spawn bg", approvalMode = ApprovalMode.APPROVE_ALL, interactive = true).succeeded)
                    val procs = client.listDesktopProcesses(includeExited = false).processes
                    assertEquals(1, procs.size)
                    assertEquals(s1, procs.single().ownerSessionId)
                    assertEquals("running", procs.single().status)
                    val killed = client.killDesktopProcess(procs.single().processId)
                    assertTrue("Expected kill to succeed: $killed", killed.ok)
                    assertTrue(client.listDesktopProcesses(includeExited = false).processes.isEmpty())

                    val beforeFork = client.request(UsageRequests.READ, Empty).days.values.flatMap { it.values }.sumOf { it.inputTokens }
                    val forked = client.forkSession(SessionForkParams(sessionId = s1, title = "fork")).sessionId
                    val afterFork = client.request(UsageRequests.READ, Empty).days.values.flatMap { it.values }.sumOf { it.inputTokens }
                    assertEquals("Forking must not double-count copied historical turns", beforeFork, afterFork)
                    assertTrue(client.runTurnAndAwait(forked, "fork turn", approvalMode = ApprovalMode.APPROVE_ALL, interactive = true).succeeded)
                    val afterForkTurn = client.request(UsageRequests.READ, Empty).days.values.flatMap { it.values }.sumOf { it.inputTokens }
                    assertEquals(beforeFork + 200L, afterForkTurn)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }
}
