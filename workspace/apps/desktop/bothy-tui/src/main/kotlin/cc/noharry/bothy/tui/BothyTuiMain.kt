package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import cc.noharry.bothy.desktop.server.DesktopLauncher
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun reportError(message: String) = System.err.println(sanitizeTerminalText(message))

fun main(args: Array<String>) {
    val exitCode = runCli(args)
    if (exitCode != 0) exitProcess(exitCode)
}

internal fun runCli(
    args: Array<String>,
    consoleFactory: () -> TuiConsole = { JLineMordantConsole() },
    stdinProvider: () -> String = { System.`in`.bufferedReader(StandardCharsets.UTF_8).readText() },
): Int = runBlocking {
    val command = try {
        TuiCliArgs.parse(args)
    } catch (e: IllegalArgumentException) {
        reportError("Argument error: ${e.message}")
        return@runBlocking 2
    }
    try {
        executeCommand(command, consoleFactory, stdinProvider)
    } catch (e: IllegalArgumentException) {
        reportError("Configuration error: ${e.message}")
        2
    } catch (e: Exception) {
        reportError("Error: ${e.message ?: e::class.simpleName}")
        1
    }
}

private suspend fun executeCommand(
    command: TuiCommand,
    consoleFactory: () -> TuiConsole,
    stdinProvider: () -> String,
): Int = when (command) {
    TuiCommand.Help -> { consoleFactory().use { it.printlnRaw(TuiCliArgs.helpText()) }; 0 }
    TuiCommand.Version -> {
        consoleFactory().use { it.printlnRaw("bothy-tui 0.1.0 (agent-runtime ${sanitizeTerminalText(DesktopLauncher.runtimeVersion())})") }
        0
    }
    is TuiCommand.Serve -> { DesktopLauncher.serve(command.overrides, command.useStdio, command.socketPath); 0 }
    is TuiCommand.Acp -> { DesktopLauncher.serveAcp(command.overrides); 0 }
    is TuiCommand.RunSpec -> executeRunSpec(command, consoleFactory, stdinProvider)
    is TuiCommand.ExecOnce -> executeSingleTurn(command, consoleFactory)
    is TuiCommand.Chat -> executeChat(command, consoleFactory)
}

private suspend fun executeChat(command: TuiCommand.Chat, consoleFactory: () -> TuiConsole): Int =
    consoleFactory().use { console ->
        val approvalDelegate = AtomicReference<(suspend (ApprovalRequestParams) -> ApprovalRespondParams)?>(null)
        val approvalCallback: suspend (ApprovalRequestParams) -> ApprovalRespondParams = { req ->
            approvalDelegate.get()?.invoke(req)
                ?: ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.DENY)
        }
        withConnectedClient(
            connection = command.connection,
            overrides = command.overrides,
            allowUnconfiguredModel = true,
            preferBroker = true,
            onApprovalRequest = approvalCallback,
        ) { client, preInit, label, reconnect ->
            val policy = command.overrides.approvalPolicy?.let(::parseApprovalModeStrict)
            val session = TuiClientSession(
                initialClient = client,
                preInitialized = preInit,
                reconnectClient = reconnect,
                defaultMaxRounds = command.overrides.maxModelRounds,
                defaultDeadlineMillis = command.overrides.maxWallClockMillis,
                defaultMaxToolCallsPerTurn = command.overrides.maxToolCallsPerTurn,
                defaultReasoningEffort = command.overrides.reasoningEffort,
            )
            val rawTerm = (console as? JLineMordantConsole)?.rawTerminal
            if (rawTerm != null && console.isInteractiveTty && console.ansiEnabled) {
                val app = FullScreenTuiApp(session, rawTerm, command.resumeSessionId, label, policy)
                approvalDelegate.set { req -> app.handleApprovalRequest(req) }
                app.runLoop()
            } else {
                val app = InteractiveTuiApp(session, console, command.resumeSessionId, label, policy)
                approvalDelegate.set { req -> runInterruptible(Dispatchers.IO) { app.promptApproval(req) } }
                app.runLoop()
            }
        }
    }

private suspend fun executeRunSpec(
    command: TuiCommand.RunSpec,
    consoleFactory: () -> TuiConsole,
    stdinProvider: () -> String,
): Int {
    val rawSpec = if (command.specPath == null || command.specPath == "-") stdinProvider()
    else File(command.specPath).readText(StandardCharsets.UTF_8)
    val result = DesktopLauncher.runSpec(rawSpec)
    val encoded = result.toString()
    if (command.outputPath != null) {
        val out = File(command.outputPath)
        out.parentFile?.mkdirs()
        out.writeText(encoded + "\n", StandardCharsets.UTF_8)
    } else {
        consoleFactory().use { it.writeMachineOutput(encoded) }
    }
    return if (result["ok"] == JsonPrimitive(true)) 0 else 1
}

private suspend fun executeSingleTurn(command: TuiCommand.ExecOnce, consoleFactory: () -> TuiConsole): Int =
    consoleFactory().use { console ->
        val headlessOverrides = command.overrides.copy(headless = true)
        val clientPolicy = DesktopLauncher.effectiveApprovalMode(headlessOverrides)
        val allowAutoApprove = AtomicReference(false)
        val renderer = TuiRenderer(console)
        val (summary, sandboxStatus) = withConnectedClient(
            connection = command.connection,
            overrides = headlessOverrides,
            allowUnconfiguredModel = false,
            preferBroker = true,
            onApprovalRequest = { req ->
                val dec = if (allowAutoApprove.get()) ApprovalDecision.APPROVE_ONCE else ApprovalDecision.DENY
                ApprovalRespondParams(req.sessionId, req.approvalId, dec)
            },
        ) { client, preInit, _, _ ->
            runSingleTurnSession(command, client, preInit, clientPolicy, allowAutoApprove, renderer)
        }
        if (command.jsonOutput) {
            console.writeMachineOutput(encodeExecSummary(summary, sandboxStatus, command.exportMetricsPath))
        } else {
            renderer.renderTurnFooter(summary)
        }
        if (summary.succeeded) 0 else 1
    }

private suspend fun runSingleTurnSession(
    command: TuiCommand.ExecOnce,
    client: AppClient,
    preInit: InitializeResult?,
    clientPolicy: ApprovalMode,
    allowAutoApprove: AtomicReference<Boolean>,
    renderer: TuiRenderer,
): Pair<TuiTurnSummary, String?> {
    val session = TuiClientSession(
        initialClient = client,
        preInitialized = preInit,
        defaultMaxRounds = command.overrides.maxModelRounds,
        defaultDeadlineMillis = command.overrides.maxWallClockMillis,
        defaultMaxToolCallsPerTurn = command.overrides.maxToolCallsPerTurn,
        defaultReasoningEffort = command.overrides.reasoningEffort,
    )
    val snap = session.initialize(interactive = false, maxApprovalMode = clientPolicy)
    val effectivePolicy = stricterApprovalMode(clientPolicy, snap.init.approvalMode)
    allowAutoApprove.set(effectivePolicy == ApprovalMode.APPROVE_ALL)
    if (!command.resumeSessionId.isNullOrBlank()) {
        session.openAndFocusSession(command.resumeSessionId)
    } else {
        session.createAndFocusSession(approvalMode = effectivePolicy)
    }
    val summary = try {
        session.runTurn(
            prompt = command.prompt,
            listener = if (command.jsonOutput) TuiTurnListener.NOOP else renderer,
            approvalMode = effectivePolicy,
            interactive = false,
            maxRounds = command.overrides.maxModelRounds,
            deadlineMillis = command.overrides.maxWallClockMillis,
            maxToolCallsPerTurn = command.overrides.maxToolCallsPerTurn,
            reasoningEffort = command.overrides.reasoningEffort,
        )
    } finally {
        command.exportMetricsPath?.let { path -> runCatching { writeMetricsExport(session, path) } }
    }
    return summary to snap.sandboxLabel
}

private suspend fun writeMetricsExport(session: TuiClientSession, target: Path) {
    val exported = session.exportMetrics()
    target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
    Files.writeString(target, exported.metricsJson + "\n", StandardCharsets.UTF_8)
}

private suspend fun <T> withConnectedClient(
    connection: RemoteConnection,
    overrides: DesktopConfigOverrides,
    allowUnconfiguredModel: Boolean = true,
    preferBroker: Boolean = false,
    onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)? = null,
    block: suspend (AppClient, InitializeResult?, String, (suspend () -> AppClient)?) -> T,
): T {
    val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    return try {
        when (connection) {
            RemoteConnection.Embedded -> openEmbedded(overrides, rpcScope, allowUnconfiguredModel, preferBroker, onApprovalRequest, block)
            is RemoteConnection.UnixSocket -> openChannelClient(
                channel = DesktopTransports.connectUnixSocket(connection.path),
                rpcScope = rpcScope,
                label = "unix://${connection.path}",
                onApprovalRequest = onApprovalRequest,
                reconnect = { AppClient(DesktopTransports.connectUnixSocket(connection.path), rpcScope, onApprovalRequest) },
                block = block,
            )
            is RemoteConnection.StdioCommand -> openChannelClient(
                channel = DesktopTransports.spawnStdio(connection.command),
                rpcScope = rpcScope,
                label = "stdio",
                onApprovalRequest = onApprovalRequest,
                reconnect = null,
                block = block,
            )
        }
    } finally {
        rpcScope.cancel()
    }
}

private suspend fun <T> openEmbedded(
    overrides: DesktopConfigOverrides,
    rpcScope: CoroutineScope,
    allowUnconfiguredModel: Boolean,
    preferBroker: Boolean,
    onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)?,
    block: suspend (AppClient, InitializeResult?, String, (suspend () -> AppClient)?) -> T,
): T {
    if (preferBroker) {
        DesktopLauncher.connectInteractive(overrides, rpcScope, onApprovalRequest, allowUnconfiguredModel).use { lease ->
            val reconnect: suspend () -> AppClient = {
                DesktopLauncher.tryConnectRunningBroker(overrides, rpcScope, onApprovalRequest)?.client
                    ?: DesktopLauncher.connectInteractive(overrides, rpcScope, onApprovalRequest, allowUnconfiguredModel).client
            }
            return block(lease.client, lease.initializeResult, lease.label, reconnect)
        }
    }
    val running = DesktopLauncher.tryConnectRunningBroker(overrides, rpcScope, onApprovalRequest)
    if (running != null) {
        running.use { lease ->
            val reconnect: suspend () -> AppClient = {
                DesktopLauncher.tryConnectRunningBroker(overrides, rpcScope, onApprovalRequest)?.client
                    ?: error("Running broker disappeared during reconnect.")
            }
            return block(lease.client, lease.initializeResult, lease.label, reconnect)
        }
    }
    DesktopLauncher.open(overrides, allowUnconfiguredModel = allowUnconfiguredModel).use { launcher ->
        val client = launcher.openInProcessClient(rpcScope, onApprovalRequest)
        try {
            return block(client, null, "in-process") { launcher.openInProcessClient(rpcScope, onApprovalRequest) }
        } finally {
            client.close()
        }
    }
}

private suspend fun <T> openChannelClient(
    channel: cc.noharry.agent.appserver.protocol.transport.MessageChannel,
    rpcScope: CoroutineScope,
    label: String,
    onApprovalRequest: (suspend (ApprovalRequestParams) -> ApprovalRespondParams)?,
    reconnect: (suspend () -> AppClient)?,
    block: suspend (AppClient, InitializeResult?, String, (suspend () -> AppClient)?) -> T,
): T {
    val client = AppClient(channel = channel, scope = rpcScope, onApprovalRequest = onApprovalRequest)
    return try { block(client, null, label, reconnect) } finally { client.close(); runCatching { channel.close() } }
}

private fun encodeExecSummary(summary: TuiTurnSummary, sandboxStatus: String?, exportMetricsPath: Path?): String = buildJsonObject {
    put("ok", summary.succeeded)
    put("sessionId", summary.sessionId)
    put("turnId", summary.turnId)
    sandboxStatus?.let { put("sandboxStatus", it) }
    exportMetricsPath?.let { put("metricsExportPath", it.toAbsolutePath().toString()) }
    put("status", summary.status.name)
    summary.errorCode?.let { put("errorCode", it) }
    summary.errorMessage?.let { put("errorMessage", it) }
    put("finalResponse", summary.finalResponse)
    put("durationMs", summary.durationMs)
    put("toolCallCount", summary.toolCallCount)
    put("cacheHitRatePercent", summary.usage.cacheHitRatePercent())
    put("usage", encodeUsage(summary.usage))
}.toString()

private fun encodeUsage(u: UsageDto) = buildJsonObject {
    put("inputTokens", u.inputTokens)
    put("outputTokens", u.outputTokens)
    put("reasoningTokens", u.reasoningTokens)
    put("cacheReadTokens", u.cacheReadTokens)
    put("cacheWriteTokens", u.cacheWriteTokens)
}
