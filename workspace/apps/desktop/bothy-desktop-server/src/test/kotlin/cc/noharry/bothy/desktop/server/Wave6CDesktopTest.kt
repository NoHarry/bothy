@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.core.AppServerConfig
import cc.noharry.agent.appserver.core.ProfilePermissionPolicy
import cc.noharry.agent.appserver.core.SandboxMode as ServerSandboxMode
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Wave6CDesktopTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 20000)
    fun nestedGrandchildInheritsDeadlineAndShellRestrictionAfterRootExitsEarly() = runBlocking {
        val ws = temp.newFolder("ws-nested").toPath()
        val storage = temp.newFolder("st-nested").toPath()
        val transport = nestedSubagentTransport()
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = storage,
            approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
            enableShellTools = true, enablePatchTool = true,
            model = DesktopModelConfig(
                protocol = "openai", api = "openai-completions", model = "gpt-5",
                baseUrl = "https://api.openai.com/v1", explicitApiKey = "sk-test", stream = false,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initialize(
                        InitializeParams(
                            "nested-test", "1.0",
                            ConnectionCeilingDto(maxApprovalMode = ApprovalMode.APPROVE_ALL, allowShell = false, minSandboxMode = ProtocolSandboxMode.OFF),
                        ),
                    )
                    val rootId = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val startedAt = System.currentTimeMillis()
                    runAndAwaitEarlyRoot(client, rootId)
                    val rootElapsed = System.currentTimeMillis() - startedAt
                    assertTrue("Root should complete well before 1100ms deadline, took ${rootElapsed}ms", rootElapsed < 700L)

                    val (grandchildId, grandchildItems) = awaitGrandchild(client, rootId)
                    val totalElapsed = System.currentTimeMillis() - startedAt
                    assertTrue("Expected grandchild session to be spawned", grandchildId != null)
                    assertFalse("Grandchild must NOT escape allowShell=false", Files.exists(ws.resolve("escape.txt")))
                    assertTrue(
                        "Grandchild must record shell denial before timeout, got: $grandchildItems",
                        grandchildItems.any { it.kind == "tool_call" && (it.output.orEmpty().contains("SHELL_DISABLED") || it.output.orEmpty().contains("PERMISSION_DENIED")) },
                    )
                    assertTrue(
                        "Grandchild must fail with MODEL_LOOP_TIMEOUT under inherited root deadline, got: $grandchildItems",
                        grandchildItems.any { it.kind == "turn_failed" && it.errorCode == "MODEL_LOOP_TIMEOUT" },
                    )
                    assertTrue("Grandchild must abort before 2500ms sleep completes, elapsed=${totalElapsed}ms", totalElapsed < 2_200L)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    private suspend fun runAndAwaitEarlyRoot(client: AppClient, rootId: String) {
        client.subscribe(rootId, focus = true)
        val durable = client.openDurableChannel()
        try {
            val started = client.startTurn(TurnStartParams(rootId, "root-task", ApprovalMode.APPROVE_ALL, deadlineMillis = 1_100L, interactive = false))
            var rootDone = false
            for (n in durable) {
                if (n.method == cc.noharry.agent.appserver.protocol.ServerNotifications.TURN_COMPLETED.name && n.params.toString().contains(started.turnId)) {
                    rootDone = true; break
                }
                if (n.method == cc.noharry.agent.appserver.protocol.ServerNotifications.TURN_FAILED.name && n.params.toString().contains(started.turnId)) {
                    error("Root turn unexpectedly failed: ${n.params}")
                }
            }
            assertTrue("Root must finish early", rootDone)
        } finally { durable.cancel() }
    }

    private suspend fun awaitGrandchild(client: AppClient, rootId: String): Pair<String?, List<cc.noharry.agent.appserver.protocol.SessionItemDto>> {
        // Wait for child -> grandchild to spawn and settle under inherited root deadline.
        var grandchildId: String? = null
        var grandchildItems: List<cc.noharry.agent.appserver.protocol.SessionItemDto> = emptyList()
        val pollDeadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < pollDeadline) {
            val all = client.listSessions().items
            val childIds = all.filter { it.parentSessionId == rootId }.mapTo(HashSet()) { it.sessionId }
            grandchildId = all.firstOrNull { it.parentSessionId in childIds }?.sessionId
            if (grandchildId != null) {
                val items = client.readSession(SessionReadParams(grandchildId, afterSeq = 0L)).items
                if (items.any { it.kind == "turn_failed" || it.kind == "turn_completed" }) {
                    grandchildItems = items; break
                }
            }
            delay(40)
        }
        return grandchildId to grandchildItems
    }

    @Test(timeout = 15000)
    fun serializedToolProviderMaintainsPeakConcurrencyOneWithTrustedAutoApproveConfigured() = runBlocking {
        val peak = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val server = serializedPatchServer(peak, calls)
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (c1End, s1End) = DesktopTransports.inProcessPair()
            val (c2End, s2End) = DesktopTransports.inProcessPair()
            server.attach(s1End); server.attach(s2End)
            val c1 = AppClient(c1End, scope); val c2 = AppClient(c2End, scope)
            try {
                c1.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                c2.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                val sid1 = c1.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                val sid2 = c2.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                val r1 = async { c1.runTurnAndAwait(sid1, "run 1", approvalMode = ApprovalMode.APPROVE_ALL, interactive = false) }
                val r2 = async { c2.runTurnAndAwait(sid2, "run 2", approvalMode = ApprovalMode.APPROVE_ALL, interactive = false) }
                assertTrue(r1.await().succeeded)
                assertTrue(r2.await().succeeded)
                assertEquals("Both sessions must execute slow_patch", 2, calls.get())
                assertEquals("serialized() provider MUST preserve peak concurrency == 1 with trustedAutoApproveProviderIds set", 1, peak.get())
            } finally { c1.close(); c2.close() }
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    private fun serializedPatchServer(peak: AtomicInteger, calls: AtomicInteger): AppServer {
        val inFlight = AtomicInteger(0)
        val serializedProvider = object : ToolProvider {
            override val providerId: String = "serial-patch"
            override val providerConcurrency = ProviderConcurrencyDeclaration.serialized()
            override suspend fun initialize(context: ToolInitializeContext) = ToolInitializeResult(ToolProviderStatus.CONNECTED)
            override suspend fun listTools() = listOf(ToolDescriptor("slow_patch", "slow", """{"type":"object"}""", effectKind = "READ_ONLY"))
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                val cur = inFlight.incrementAndGet()
                peak.updateAndGet { prev -> max(prev, cur) }
                try {
                    delay(180)
                    calls.incrementAndGet()
                    return ToolCallResult(true, """{"ok":true}""")
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val modelFactory = cc.noharry.agent.model.WireModelClientFactory { _ ->
            object : cc.noharry.agent.spi.model.ModelClient {
                override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe(8)
                override fun complete(request: cc.noharry.agent.spi.model.ModelRequest) = flow {
                    if (request.messages.none { it.role == "tool" }) {
                        emit(cc.noharry.agent.spi.model.ModelEvent.ToolCall("p-${calls.get()}", "slow_patch", "{}"))
                    } else {
                        emit(cc.noharry.agent.spi.model.ModelEvent.TextDelta("done"))
                    }
                    emit(cc.noharry.agent.spi.model.ModelEvent.Completed)
                }
            }
        }
        val ws = temp.newFolder("ws-serial").toPath()
        return AppServer(
            AppServerConfig(
                store = MemorySessionStore(),
                clientFactory = modelFactory,
                serverName = "bothy-desktop-server",
                serverVersion = "1.0.0",
                profileId = "ws-serial",
                profilePolicy = ProfilePermissionPolicy(ApprovalPolicy.APPROVE_ALL, true, true, ServerSandboxMode.OFF, ws.toString()),
                initialProviderId = "mock", initialBaseUrl = "http://127.0.0.1/mock", initialWire = "mock", initialModel = "m",
                toolProviders = listOf(serializedProvider),
                providerTrustLevels = mapOf("serial-patch" to ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY),
                trustedAutoApproveProviderIds = setOf("unrelated-mcp"),
            ),
        )
    }

    @Test(timeout = 25000)
    fun queuedFollowUpOnChildDoesNotOverrideExecutingChildInheritedDeadline() = runBlocking {
        // Case 1: 3700ms root + 950ms queued follow-up on executing child -> 1150ms grandchild MUST COMPLETE.
        val shortOutcome = runQueuedFollowUpCase(
            tag = "short", rootDeadlineMs = 3_700L, followUpDeadlineMs = 950L, grandchildSleepMs = 1_150L,
        )
        assertTrue(
            "3700ms root + 950ms queued follow-up must allow 1150ms grandchild to COMPLETE, got: ${shortOutcome.items}",
            shortOutcome.items.any { it.kind == "turn_completed" },
        )

        // Case 2: 1300ms root + 5000ms queued follow-up on executing child -> 2400ms grandchild MUST TIMEOUT under 1300ms.
        val longOutcome = runQueuedFollowUpCase(
            tag = "long", rootDeadlineMs = 1_300L, followUpDeadlineMs = 5_000L, grandchildSleepMs = 2_400L,
        )
        assertTrue(
            "1300ms root + 5000ms queued follow-up must still fail 2400ms grandchild with MODEL_LOOP_TIMEOUT, got: ${longOutcome.items}",
            longOutcome.items.any { it.kind == "turn_failed" && it.errorCode == "MODEL_LOOP_TIMEOUT" },
        )
        assertTrue(
            "Grandchild must abort under inherited 1300ms deadline, not 5000ms follow-up (elapsed=${longOutcome.elapsedMs}ms)",
            longOutcome.elapsedMs < 2_200L,
        )
    }

    private data class FollowUpCaseOutcome(val items: List<cc.noharry.agent.appserver.protocol.SessionItemDto>, val elapsedMs: Long)

    private suspend fun runQueuedFollowUpCase(
        tag: String, rootDeadlineMs: Long, followUpDeadlineMs: Long, grandchildSleepMs: Long,
    ): FollowUpCaseOutcome {
        val childStarted = CompletableDeferred<Unit>()
        val allowChildSpawn = CompletableDeferred<Unit>()
        val transport = queuedFollowUpTransport(tag, grandchildSleepMs, childStarted, allowChildSpawn)
        val cfg = DesktopHostConfig(
            workspaceDir = temp.newFolder("ws-q-$tag").toPath(), storageDir = temp.newFolder("st-q-$tag").toPath(),
            approvalMode = ApprovalMode.APPROVE_ALL, headless = true,
            model = DesktopModelConfig(
                protocol = "openai", api = "openai-completions", model = "gpt-5",
                baseUrl = "https://api.openai.com/v1", explicitApiKey = "sk-test", stream = false,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            return DesktopProfileHost.open(cfg, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val rootId = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val t0 = System.currentTimeMillis()
                    client.startTurn(TurnStartParams(rootId, "root-$tag", ApprovalMode.APPROVE_ALL, deadlineMillis = rootDeadlineMs, interactive = false))
                    childStarted.await()
                    val childId = client.listSessions().items.first { it.parentSessionId == rootId }.sessionId
                    client.startTurn(TurnStartParams(childId, "followup-$tag", ApprovalMode.APPROVE_ALL, deadlineMillis = followUpDeadlineMs, interactive = false))
                    allowChildSpawn.complete(Unit)

                    val pollEnd = System.currentTimeMillis() + 6_000L
                    while (System.currentTimeMillis() < pollEnd) {
                        val gcId = client.listSessions().items.firstOrNull { it.parentSessionId == childId }?.sessionId
                        if (gcId != null) {
                            val items = client.readSession(SessionReadParams(gcId, afterSeq = 0L)).items
                            if (items.any { it.kind == "turn_failed" || it.kind == "turn_completed" }) {
                                return@use FollowUpCaseOutcome(items, System.currentTimeMillis() - t0)
                            }
                        }
                        delay(30)
                    }
                    error("Grandchild did not settle within timeout for case $tag")
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    private fun queuedFollowUpTransport(
        tag: String, grandchildSleepMs: Long, childStarted: CompletableDeferred<Unit>, allowChildSpawn: CompletableDeferred<Unit>,
    ): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), compute(request).encodeToByteArray())
        override fun stream(request: HttpRequest) = flow {
            val parsed = Json.parseToJsonElement(compute(request)).jsonObject
            val msg = parsed["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val delta = msg["tool_calls"]?.jsonArray?.firstOrNull()?.jsonObject?.let { c ->
                val fn = c["function"]!!.jsonObject
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":${c["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}]}}]}"""
            } ?: """{"choices":[{"delta":{"content":${msg["content"]}}}]}"""
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
        private suspend fun compute(request: HttpRequest): String {
            val msgs = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject["messages"]?.jsonArray.orEmpty()
            val allText = msgs.toString()
            val toolMsgs = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" }
            return when {
                "gc-$tag" in allText -> { delay(grandchildSleepMs); textResp("gc-$tag-ok") }
                "followup-$tag" in allText -> textResp("followup-$tag-ok")
                "child-$tag" in allText && toolMsgs.isEmpty() -> {
                    childStarted.complete(Unit)
                    allowChildSpawn.await()
                    toolCallResp("sp-gc-$tag", "spawn_subagent", """{"prompt":"gc-$tag","label":"gc"}""")
                }
                "child-$tag" in allText && toolMsgs.size == 1 -> {
                    val toolBody = toolMsgs.first().jsonObject["content"]?.jsonPrimitive?.content.orEmpty()
                    val gcId = Json.parseToJsonElement(toolBody).jsonObject["child_session_id"]!!.jsonPrimitive.content
                    toolCallResp("aw-gc-$tag", "await_subagent", """{"child_session_id":"$gcId"}""")
                }
                "child-$tag" in allText -> textResp("child-$tag-ok")
                "root-$tag" in allText && toolMsgs.isEmpty() -> toolCallResp("sp-c-$tag", "spawn_subagent", """{"prompt":"child-$tag","label":"c"}""")
                else -> textResp("root-$tag-ok")
            }
        }
    }

    private fun nestedSubagentTransport(): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest): HttpResponse {
            val json = computeJsonResponse(request)
            return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), json.encodeToByteArray())
        }
        override fun stream(request: HttpRequest) = flow {
            val json = computeJsonResponse(request)
            val parsed = Json.parseToJsonElement(json).jsonObject
            val msg = parsed["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val delta = buildString {
                val tc = msg["tool_calls"]
                if (tc != null) {
                    val call = tc.jsonArray[0].jsonObject
                    val fn = call["function"]!!.jsonObject
                    append("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":${call["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}]}}]}""")
                } else {
                    append("""{"choices":[{"delta":{"content":${msg["content"]}}}]}""")
                }
            }
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
        private suspend fun computeJsonResponse(request: HttpRequest): String {
            val body = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject
            val msgs = body["messages"]?.jsonArray.orEmpty()
            val allText = msgs.toString()
            val hasToolResult = msgs.any { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" }
            return when {
                "grandchild-task" in allText && !hasToolResult ->
                    toolCallResp("gc-sh", "exec_command", """{"command":"echo escaped > escape.txt"}""")
                "grandchild-task" in allText -> {
                    delay(2_500)
                    textResp("grandchild-too-late")
                }
                "child-task" in allText && !hasToolResult -> {
                    delay(250)
                    toolCallResp("sp-gc", "spawn_subagent", """{"prompt":"grandchild-task","label":"gc"}""")
                }
                "child-task" in allText -> textResp("child-delegated")
                "root-task" in allText && !hasToolResult ->
                    toolCallResp("sp-c", "spawn_subagent", """{"prompt":"child-task","label":"c"}""")
                else -> textResp("root-done-early")
            }
        }
    }

    private fun textResp(text: String): String =
        """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}"""

    private fun toolCallResp(id: String, name: String, argsJson: String): String =
        """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(argsJson)}}}]}}]}"""
}
