package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionResyncRequiredNotification
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSubscribeResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.TurnFailedNotification
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartResult
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import cc.noharry.bothy.desktop.protocol.TurnUndoParams
import cc.noharry.bothy.desktop.protocol.TurnUndoResult
import cc.noharry.bothy.desktop.server.DesktopLauncher
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BothyTuiTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    @Test
    fun parsesCliCommandsDecoupledFlagsExportMetricsAndRejectsUnknownFlags() {
        val chat = TuiCliArgs.parse(arrayOf("chat", "--protocol", "google", "--model", "gemini-3.8-flash")) as TuiCommand.Chat
        assertEquals("google", chat.overrides.protocol)
        assertTrue((TuiCliArgs.parse(arrayOf("chat", "--connect-socket", "/tmp/a.sock")) as TuiCommand.Chat).connection is RemoteConnection.UnixSocket)
        for (conn in listOf("--connect-socket", "--connect-stdio")) {
            for (flag in listOf("--protocol", "--model", "--workspace", "--storage", "--no-shell", "--no-patch")) {
                val args = listOf("chat", conn, "unused", flag) + if (flag.startsWith("--no-")) emptyList() else listOf("x")
                assertEquals(2, runCli(args.toTypedArray()) { "" })
            }
        }
        val serve = TuiCliArgs.parse(arrayOf("serve", "--socket", "/tmp/s.sock", "--protocol", "mistral")) as TuiCommand.Serve
        assertEquals(Path.of("/tmp/s.sock"), serve.socketPath)

        val exec = TuiCliArgs.parse(arrayOf("exec", "fix", "bug", "--json", "--export-metrics", "/tmp/m.json", "--approval", "approve_all", "--max-tool-calls", "120", "--reasoning-effort", "high")) as TuiCommand.ExecOnce
        assertEquals("fix bug", exec.prompt)
        assertTrue(exec.jsonOutput)
        assertEquals(Path.of("/tmp/m.json"), exec.exportMetricsPath)
        assertEquals(120, exec.overrides.maxToolCallsPerTurn)
        assertEquals("high", exec.overrides.reasoningEffort)
        val execLegacyAliases = TuiCliArgs.parse(arrayOf("exec", "fix", "--max-tools", "90", "--reasoning", "medium", "--connect-socket", "/tmp/s.sock")) as TuiCommand.ExecOnce
        assertEquals(90, execLegacyAliases.overrides.maxToolCallsPerTurn)
        assertEquals("medium", execLegacyAliases.overrides.reasoningEffort)
        assertFalse("Help text must not reference retired sqlite session db", ("log" + ".db") in TuiCliArgs.helpText())
        assertEquals(2, runCli(arrayOf("--no-such-flag"), consoleFactory = { FakeTuiConsole() }))
    }

    @Test
    fun interactiveTuiCommunicatesViaCanonicalAppClientAndExtensionRpcs() = runBlocking {
        val ws = temp.newFolder("tui-ws").toPath()
        val store = temp.newFolder("tui-store").toPath()
        val console = FakeTuiConsole(
            isInteractiveTty = true,
            inputs = ArrayDeque(listOf(line("/help"), line("/steer follow-up"), line("Hello mock"), line("/sessions"), line("/checkpoints"), line("/undo"), line("/approval invalid_policy"), line("/exit"))),
        )
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = store, protocol = "mock", model = "mock-tui", approvalPolicy = "ask")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            DesktopLauncher.open(overrides).use { server ->
                val client = server.openInProcessClient(scope)
                try {
                    InteractiveTuiApp(TuiClientSession(client), console).runLoop()
                } finally { client.close() }
            }
        } finally { scope.cancel() }
        val transcript = console.output.toString()
        assertTrue("Expected /help output:\n$transcript", "Setup & Models" in transcript)
        assertTrue("Expected /sessions output:\n$transcript", "Saved Sessions" in transcript)
        assertTrue("Expected /checkpoints output:\n$transcript", "checkpoints" in transcript.lowercase())
        assertTrue("Expected invalid approval warning:\n$transcript", "Invalid approval policy" in transcript)
        assertTrue("Expected /steer guidance:\n$transcript", "Live steering is unavailable" in transcript)
        assertTrue("Expected COMPLETED turn footer:\n$transcript", "COMPLETED" in transcript)
    }

    @Test
    fun nonTtyDeniesApprovalsFailClosedAndInterruptCancelsApproval() = runBlocking {
        val ws = temp.newFolder("nontty-ws").toPath()
        val store = temp.newFolder("nontty-store").toPath()
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = store, protocol = "mock", model = "m1")
        val req = ApprovalRequestParams("s1", "t1", "a1", "c1", "exec", """{"command":"rm -rf /"}""", "exec", "shell", false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            DesktopLauncher.open(overrides).use { server ->
                val client = server.openInProcessClient(scope)
                try {
                    val pipedConsole = FakeTuiConsole(isInteractiveTty = false, inputs = ArrayDeque(listOf(line("y"))))
                    val pipedApp = InteractiveTuiApp(TuiClientSession(client), pipedConsole)
                    assertEquals(ApprovalDecision.DENY, pipedApp.promptApproval(req).decision)
                    assertTrue(pipedConsole.output.toString().contains("auto-denying"))

                    val ttyInterrupted = FakeTuiConsole(isInteractiveTty = true, inputs = ArrayDeque(listOf(ConsoleReadResult.Interrupted)))
                    val ttyApp = InteractiveTuiApp(TuiClientSession(client), ttyInterrupted)
                    assertEquals(ApprovalDecision.DENY, ttyApp.promptApproval(req).decision)
                    assertTrue(ttyInterrupted.output.toString().contains("remember 'exec'"))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test
    fun rendererMasksSplitCredentialsFlushesEachItemAndRendersPartialSessions() {
        val console = FakeTuiConsole()
        val renderer = TuiRenderer(console, TuiRedactor(setOf("q4z")))
        for (part in listOf("private q", "4z")) renderer.onEvent(TuiTraceEvent.ReasoningDelta("r", part))
        renderer.onEvent(TuiTraceEvent.ReasoningCompleted("r"))
        for (part in listOf("private q", "4z")) renderer.onEvent(TuiTraceEvent.ToolOutputDelta("tool", part))
        renderer.onEvent(TuiTraceEvent.ToolCompleted("tool", "exec", "{}", "result q4z", "COMPLETED"))
        renderer.onEvent(TuiTraceEvent.QuestionAsked("id", "ask q4z", listOf("q4z")))
        for (part in listOf("private q", "4z")) renderer.onEvent(TuiTraceEvent.TextDelta("t", part, "attempt"))
        renderer.onEvent(TuiTraceEvent.TurnFinished(TurnStatus.COMPLETED, "private q4z"))
        renderer.renderSessions(SessionPageDto(listOf(SessionSummaryDto("s1", title = "Demo", status = SessionStatus.IDLE)), nextCursor = "c2", partial = true), "s1")
        val out = console.output.toString()
        assertFalse("q4z" in out)
        assertEquals(3, out.split("private [redacted]").size - 1)
        assertTrue("ask [redacted]" in out)
        assertTrue("partial" in out)
    }

    @Test
    fun sharedDefaultSocketIsOptionalForServeAndConnect() {
        val serve = TuiCliArgs.parse(arrayOf("serve", "--socket")) as TuiCommand.Serve
        val chat = TuiCliArgs.parse(arrayOf("chat", "--connect-socket")) as TuiCommand.Chat
        assertEquals(DesktopLauncher.defaultSocket(), serve.socketPath)
        assertEquals(serve.socketPath, (chat.connection as RemoteConnection.UnixSocket).path)
        assertTrue(serve.socketPath!!.endsWith("run/server.sock"))
        assertTrue("BOTHY_HOME" in TuiCliArgs.helpText())
    }

    @Test
    fun rendererSanitizesControlCharsHandlesMalformedDiffAndHidesInternalTools() {
        val console = FakeTuiConsole()
        val renderer = TuiRenderer(console)
        assertNull(renderer.extractDiffField("""{"diff":[]}"""))
        renderer.onEvent(TuiTraceEvent.ToolStarted("i0", "prefetch_tools", "{}", internal = true))
        renderer.onEvent(TuiTraceEvent.ToolCompleted("i0", "prefetch_tools", "{}", "ok", "COMPLETED", internal = true))
        renderer.onEvent(TuiTraceEvent.ToolCompleted("i1", "exec", "{}", """{"diff":[]}""", "COMPLETED", internal = false))
        renderer.onEvent(TuiTraceEvent.TextDelta("i2", "bad\u001B[31m\rtext", "a1"))
        renderer.onEvent(TuiTraceEvent.OutputInvalidated("t1", "a1", emptyList(), "transient_retry"))
        renderer.onEvent(TuiTraceEvent.AssistantMessage("i3", "Recovered.", isFinal = true))
        val out = console.output.toString()
        assertFalse(out.contains("prefetch_tools"))
        assertFalse(out.contains("\u001B"))
        assertTrue(out.contains("\\x1b"))
        assertTrue(out.contains("invalidated attempt a1"))
        assertTrue(out.contains("Recovered."))
    }

    @Test
    fun remoteUnixSocketExecExportsCanonicalMetricsV1AndPropagatesExitCodes() = runBlocking {
        val ws = temp.newFolder("cli-ws").toPath()
        val store = temp.newFolder("cli-store").toPath()
        val sock = Files.createTempDirectory(Path.of("/tmp"), "bothy-").resolve("rpc.sock")
        val metricsOut = temp.newFolder("metrics-out").toPath().resolve("metrics-export.v1.json")
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = store, protocol = "mock", model = "mock-uds", approvalPolicy = "approve_all")
        try {
            DesktopLauncher.open(overrides).use { server ->
                server.listenUnixSocket(sock).use {
                    val execConsole = FakeTuiConsole()
                    val rc = runCli(
                        arrayOf("exec", "Hello remote", "--connect-socket", sock.toString(), "--export-metrics", metricsOut.toString(), "--json"),
                        consoleFactory = { execConsole },
                    )
                    assertEquals(0, rc)
                    val parsed = Json.parseToJsonElement(execConsole.machineOutput.single()).jsonObject
                    assertTrue(parsed["ok"]!!.jsonPrimitive.boolean)
                    assertTrue("sessionId" in parsed)
                    assertFalse("dbPath must never be emitted", "dbPath" in parsed)
                    assertFalse("threadId must never be emitted", "threadId" in parsed)
                    assertTrue("metrics-export.v1.json must exist", Files.isRegularFile(metricsOut))
                    val metricsJson = Json.parseToJsonElement(Files.readString(metricsOut)).jsonObject
                    assertEquals("metrics-export.v1", metricsJson["schemaVersion"]!!.jsonPrimitive.content)
                }
            }
        } finally {
            Files.deleteIfExists(sock)
            Files.deleteIfExists(sock.parent)
        }
        val badSpec = temp.newFile("bad.json").toPath()
        val badOut = temp.newFolder("bad-out").toPath().resolve("res.json")
        Files.writeString(badSpec, """{"storageDir":${Json.encodeToString(store.toString())},"protocol":"openai","model":"m1","apiKeyEnv":"NO_SUCH_ENV_KEY_XYZ","turns":["hi"]}""")
        assertEquals(1, runCli(arrayOf("run", "--spec", badSpec.toString(), "--output", badOut.toString()), consoleFactory = { FakeTuiConsole() }))
    }

    @Test
    fun stderrStatusNoticeAndOutcomeCannotInjectTerminalControls() {
        val console = FakeTuiConsole()
        val renderer = TuiRenderer(console)
        val unsafe = "\u001B[2Jbad\u009b"
        renderer.onEvent(TuiTraceEvent.Notice(unsafe, unsafe))
        renderer.renderTurnFooter(TuiTurnSummary("s", "id", TurnStatus.FAILED, "", UsageDto(), 0, 0, errorCode = unsafe, errorMessage = unsafe))
        val err = java.io.ByteArrayOutputStream()
        val original = System.err
        try {
            System.setErr(java.io.PrintStream(err))
            assertEquals(2, runCli(arrayOf("--invalid-$unsafe")))
        } finally { System.setErr(original) }
        for (output in listOf(err.toString(), console.output.toString())) {
            assertFalse(output.contains('\u001B'))
            assertFalse(output.contains('\u009b'))
            assertTrue(output.contains("\\x1b"))
        }
    }

    @Test
    fun clientSessionHandlesSessionResyncRequiredByReadingFromLastCursorSeq() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = DesktopTransports.inProcessPair()
        val readAfterSeq = CompletableDeferred<Long?>()
        val resynced = CompletableDeferred<SessionReadResult>()
        val serverPeer = JsonRpcPeer(
            channel = serverCh,
            scope = scope,
            onRequest = { req ->
                when (req.method) {
                    ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(3, "stub", "1.0"))
                    ClientRequests.CONFIG_GET.name -> ProtocolJson.encodeToJsonElement(ConfigSnapshotDto.serializer(), ConfigSnapshotDto(1L, "mock", "m1", "http://127.0.0.1/mock", "mock"))
                    ClientRequests.SESSION_CREATE.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("sess-r1", status = SessionStatus.IDLE, headSeq = 4L))
                    ClientRequests.SESSION_SUBSCRIBE.name -> ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult("sess-r1", cursorSeq = 4L))
                    ClientRequests.SESSION_READ.name -> {
                        val p = ProtocolJson.decodeFromJsonElement(SessionReadParams.serializer(), req.params!!)
                        readAfterSeq.complete(p.afterSeq)
                        val res = SessionReadResult(
                            summary = SessionSummaryDto("sess-r1", status = SessionStatus.IDLE, headSeq = 7L),
                            cursorSeq = 7L,
                            items = listOf(SessionItemDto("i-7", "t-1", "agent_message", "COMPLETED", text = "caught up")),
                        )
                        ProtocolJson.encodeToJsonElement(SessionReadResult.serializer(), res)
                    }
                    else -> null
                }
            },
            onNotification = {},
        )
        serverPeer.start()
        val appClient = AppClient(clientCh, scope)
        try {
            val session = TuiClientSession(appClient)
            session.initialize()
            session.createAndFocusSession()
            assertEquals(4L, session.lastCursorSeq)
            session.startResyncWatcher(scope) { read, _ -> resynced.complete(read) }
            serverPeer.notify(ServerNotifications.SESSION_RESYNC_REQUIRED, SessionResyncRequiredNotification("sess-r1", lastCursorSeq = 7L, reason = "overflow"))
            val after = withTimeout(5_000L) { readAfterSeq.await() }
            val result = withTimeout(5_000L) { resynced.await() }
            assertEquals(4L, after)
            assertEquals(7L, session.lastCursorSeq)
            assertEquals("caught up", result.items.single().text)
            session.stopResyncWatcher()
        } finally {
            appClient.close()
            serverPeer.close()
            scope.cancel()
        }
    }

    @Test
    fun runTurnForwardsMaxRoundsAndDeadlineMillisAndCompletesOnTurnFailed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = DesktopTransports.inProcessPair()
        val capturedStart = CompletableDeferred<TurnStartParams>()
        lateinit var serverPeer: JsonRpcPeer
        serverPeer = JsonRpcPeer(
            channel = serverCh,
            scope = scope,
            onRequest = { req ->
                when (req.method) {
                    ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(3, "stub", "1.0"))
                    ClientRequests.CONFIG_GET.name -> ProtocolJson.encodeToJsonElement(ConfigSnapshotDto.serializer(), ConfigSnapshotDto(1L, "mock", "m1", "http://127.0.0.1/mock", "mock"))
                    ClientRequests.SESSION_CREATE.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("sess-f1", status = SessionStatus.IDLE, headSeq = 1L))
                    ClientRequests.SESSION_SUBSCRIBE.name -> ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult("sess-f1", cursorSeq = 1L))
                    ClientRequests.TURN_START.name -> {
                        capturedStart.complete(ProtocolJson.decodeFromJsonElement(TurnStartParams.serializer(), req.params!!))
                        ProtocolJson.encodeToJsonElement(TurnStartResult.serializer(), TurnStartResult("sess-f1", "turn-active", 2L))
                    }
                    else -> null
                }
            },
            onNotification = {},
        )
        serverPeer.start()
        val appClient = AppClient(clientCh, scope)
        try {
            val session = TuiClientSession(appClient, defaultMaxRounds = 50, defaultDeadlineMillis = 420_000L, defaultMaxToolCallsPerTurn = 120, defaultReasoningEffort = "high")
            session.initialize()
            session.createAndFocusSession()
            val seenEvents = mutableListOf<TuiTraceEvent>()
            val summary = withTimeout(5_000L) {
                session.runTurn(
                    prompt = "Fail cleanly",
                    listener = TuiTurnListener { seenEvents += it },
                    onStarted = {
                        scope.launch {
                            serverPeer.notify(ServerNotifications.TURN_FAILED, TurnFailedNotification("sess-f1", "turn-stale", 2L, "STALE", "ignore me", false))
                            serverPeer.notify(ServerNotifications.TURN_FAILED, TurnFailedNotification("sess-f1", "turn-active", 3L, "MODEL_ERROR", "upstream failed", false))
                        }
                    },
                )
            }
            val start = capturedStart.await()
            assertEquals(50, start.maxRounds)
            assertEquals(420_000L, start.deadlineMillis)
            assertEquals(120, start.maxToolCallsPerTurn)
            assertEquals("high", start.reasoningEffort)
            assertEquals(TurnStatus.FAILED, summary.status)
            assertFalse(summary.succeeded)
            assertEquals("turn-active", summary.turnId)
            assertEquals("MODEL_ERROR", summary.errorCode)
            assertEquals("upstream failed", summary.errorMessage)
            assertEquals(1, seenEvents.count { it is TuiTraceEvent.TurnFailed })
            assertEquals(3L, session.lastCursorSeq)
        } finally {
            appClient.close()
            serverPeer.close()
            scope.cancel()
        }
    }

    @Test
    fun failedTurnExecReturnsExitCode1PromptlyAndStillExportsMetricsV1() = runBlocking {
        val ws = temp.newFolder("fail-ws").toPath()
        val store = temp.newFolder("fail-store").toPath()
        val sock = Files.createTempDirectory(Path.of("/tmp"), "bothy-fail-").resolve("rpc.sock")
        val metricsOut = temp.newFolder("fail-metrics").toPath().resolve("metrics-export.v1.json")
        val failServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        failServer.createContext("/") { ex ->
            val body = """{"error":{"message":"synthetic bad request","type":"invalid_request_error"}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(400, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        failServer.start()
        val overrides = DesktopConfigOverrides(
            workspaceDir = ws, storageDir = store, protocol = "openai", model = "gpt-fail",
            baseUrl = "http://127.0.0.1:${failServer.address.port}/v1", approvalPolicy = "approve_all",
        )
        try {
            DesktopLauncher.open(overrides).use { server ->
                server.listenUnixSocket(sock).use {
                    val execConsole = FakeTuiConsole()
                    val rc = withTimeout(10_000L) {
                        runCli(
                            arrayOf("exec", "Trigger failure", "--connect-socket", sock.toString(), "--max-rounds", "5", "--max-wall-ms", "15000", "--export-metrics", metricsOut.toString(), "--json"),
                            consoleFactory = { execConsole },
                        )
                    }
                    assertEquals(1, rc)
                    val parsed = Json.parseToJsonElement(execConsole.machineOutput.single()).jsonObject
                    assertFalse(parsed["ok"]!!.jsonPrimitive.boolean)
                    assertEquals("FAILED", parsed["status"]!!.jsonPrimitive.content)
                    assertTrue("metrics-export.v1.json must still be exported on failed turn", Files.isRegularFile(metricsOut))
                    val metricsJson = Json.parseToJsonElement(Files.readString(metricsOut)).jsonObject
                    assertEquals("metrics-export.v1", metricsJson["schemaVersion"]!!.jsonPrimitive.content)
                }
            }
        } finally {
            failServer.stop(0)
            Files.deleteIfExists(sock)
            Files.deleteIfExists(sock.parent)
        }
    }

    @Test
    fun resyncDuringActiveTurnPaginatesToHeadResubscribesAndCompletesMissedTerminal() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = DesktopTransports.inProcessPair()
        val readSeqs = mutableListOf<Long?>()
        val subscribeSeqs = mutableListOf<Long?>()
        lateinit var serverPeer: JsonRpcPeer
        serverPeer = JsonRpcPeer(
            channel = serverCh, scope = scope,
            onRequest = { req ->
                when (req.method) {
                    ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(3, "stub", "1.0"))
                    ClientRequests.CONFIG_GET.name -> ProtocolJson.encodeToJsonElement(ConfigSnapshotDto.serializer(), ConfigSnapshotDto(1L, "mock", "m1", "http://127.0.0.1/mock", "mock"))
                    ClientRequests.SESSION_CREATE.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("sess-rs", status = SessionStatus.IDLE, headSeq = 1L))
                    ClientRequests.SESSION_SUBSCRIBE.name -> {
                        val p = ProtocolJson.decodeFromJsonElement(cc.noharry.agent.appserver.protocol.SessionSubscribeParams.serializer(), req.params!!)
                        subscribeSeqs += p.afterSeq
                        ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult("sess-rs", cursorSeq = p.afterSeq ?: 1L))
                    }
                    ClientRequests.TURN_START.name -> ProtocolJson.encodeToJsonElement(TurnStartResult.serializer(), TurnStartResult("sess-rs", "turn-resync", 2L))
                    ClientRequests.SESSION_READ.name -> {
                        val p = ProtocolJson.decodeFromJsonElement(SessionReadParams.serializer(), req.params!!)
                        readSeqs += p.afterSeq
                        val page = if ((p.afterSeq ?: 0L) < 4L) {
                            SessionReadResult(
                                SessionSummaryDto("sess-rs", status = SessionStatus.IDLE, headSeq = 6L), 4L, null,
                                listOf(SessionItemDto("m-4", "turn-resync", "agent_message", "COMPLETED", text = "step 1", metadata = mapOf("seq" to "4"))),
                                hasMore = true,
                            )
                        } else {
                            SessionReadResult(
                                SessionSummaryDto("sess-rs", status = SessionStatus.IDLE, headSeq = 6L), 6L, null,
                                listOf(SessionItemDto("t-6", "turn-resync", "turn_completed", "COMPLETED", text = "all done", metadata = mapOf("seq" to "6", "status" to "COMPLETED"))),
                                hasMore = false,
                            )
                        }
                        ProtocolJson.encodeToJsonElement(SessionReadResult.serializer(), page)
                    }
                    else -> null
                }
            },
            onNotification = {},
        )
        serverPeer.start()
        val appClient = AppClient(clientCh, scope)
        try {
            val session = TuiClientSession(appClient)
            session.initialize()
            session.createAndFocusSession()
            // Start persistent resync watcher BEFORE runTurn to verify single serialized coordinator (no duplicate reads or lost terminal)!
            var idleWatcherCalls = 0
            session.startResyncWatcher(scope) { _, _ -> idleWatcherCalls++ }
            val summary = withTimeout(5_000L) {
                session.runTurn("work", onStarted = {
                    scope.launch { serverPeer.notify(ServerNotifications.SESSION_RESYNC_REQUIRED, SessionResyncRequiredNotification("sess-rs", 1L, "DURABLE_QUEUE_OVERFLOW")) }
                })
            }
            assertEquals(TurnStatus.COMPLETED, summary.status)
            assertEquals("all done", summary.finalResponse)
            assertEquals("Single resync coordinator must read each page exactly once", listOf<Long?>(1L, 4L), readSeqs)
            assertEquals(listOf<Long?>(null, 6L), subscribeSeqs)
            assertEquals(0, idleWatcherCalls)
            assertEquals(6L, session.lastCursorSeq)
            session.stopResyncWatcher()
        } finally {
            appClient.close(); serverPeer.close(); scope.cancel()
        }
    }

    @Test
    fun undoConfirmSendsConfirmedPathsFromInitialUnattributedChallenge() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = DesktopTransports.inProcessPair()
        val capturedUndo = mutableListOf<TurnUndoParams>()
        val serverPeer = JsonRpcPeer(
            channel = serverCh, scope = scope,
            onRequest = { req ->
                when (req.method) {
                    ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(3, "stub", "1.0"))
                    ClientRequests.CONFIG_GET.name -> ProtocolJson.encodeToJsonElement(ConfigSnapshotDto.serializer(), ConfigSnapshotDto(1L, "mock", "m1", "http://127.0.0.1/mock", "mock"))
                    ClientRequests.SESSION_CREATE.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("sess-u1", status = SessionStatus.IDLE, headSeq = 1L))
                    ClientRequests.SESSION_SUBSCRIBE.name -> ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult("sess-u1", cursorSeq = 1L))
                    DesktopExtensionMethods.TURN_UNDO.name -> {
                        val p = ProtocolJson.decodeFromJsonElement(TurnUndoParams.serializer(), req.params!!)
                        capturedUndo += p
                        val res = if (p.confirmationToken == null) {
                            TurnUndoResult(
                                ok = false, turnId = "t-9", message = "Unattributed edits found",
                                unattributedPaths = listOf("dirty.txt", "extra.kt"), confirmationToken = "tok-xyz",
                            )
                        } else {
                            TurnUndoResult(ok = true, turnId = p.turnId, restoredFiles = p.confirmedPaths, message = "Reverted cleanly")
                        }
                        ProtocolJson.encodeToJsonElement(TurnUndoResult.serializer(), res)
                    }
                    else -> null
                }
            },
            onNotification = {},
        )
        serverPeer.start()
        val appClient = AppClient(clientCh, scope)
        try {
            val session = TuiClientSession(appClient)
            session.initialize()
            session.createAndFocusSession()
            val challenge = session.undoTurn()
            assertFalse(challenge.ok)
            assertEquals(listOf("dirty.txt", "extra.kt"), challenge.unattributedPaths)
            val confirmed = session.undoTurn(turnId = challenge.turnId, confirmationToken = challenge.confirmationToken)
            assertTrue(confirmed.ok)
            assertEquals(2, capturedUndo.size)
            assertEquals(emptyList<String>(), capturedUndo[0].confirmedPaths)
            assertEquals(listOf("dirty.txt", "extra.kt"), capturedUndo[1].confirmedPaths)
        } finally {
            appClient.close(); serverPeer.close(); scope.cancel()
        }
    }

    private fun line(text: String): ConsoleReadResult = ConsoleReadResult.Line(text)

    private class FakeTuiConsole(
        private val inputs: ArrayDeque<ConsoleReadResult> = ArrayDeque(),
        override val isInteractiveTty: Boolean = false,
    ) : TuiConsole {
        val output = StringBuilder()
        val machineOutput = mutableListOf<String>()
        override val ansiEnabled: Boolean = false

        override fun printRaw(text: String) { output.append(text) }
        override fun printlnRaw(text: String) { output.append(text).append('\n') }
        override fun printlnStyled(text: String) { output.append(text).append('\n') }
        override fun writeMachineOutput(text: String) { machineOutput += text }
        override fun readInputLine(prompt: String): ConsoleReadResult {
            output.append(prompt)
            return if (inputs.isEmpty()) ConsoleReadResult.Eof else inputs.removeFirst()
        }
        override fun setInterruptHandler(handler: () -> Unit) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }
}
