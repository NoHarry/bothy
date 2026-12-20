@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.system.exitProcess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select

/**
 * Standalone desktop app-server daemon binary (`bothy-desktop-server`):
 * - `--stdio` speaks NDJSON JSON-RPC 2.0 on stdin/stdout (logs on stderr)
 * - `--socket [path]` runs an owner-only Unix domain socket server
 * - `--broker --lock <file> (--socket <path> | --endpoint-file <file>) [--idle-timeout-sec <n>]`
 * - `--spec <json-file> [--export-metrics <path>]` runs a headless benchmark spec
 */
fun main(args: Array<String>) {
    val rc = runServerCli(args)
    exitProcess(rc)
}

internal fun runServerCli(args: Array<String>): Int = runBlocking {
    if (args.any { it == "--help" || it == "-h" }) {
        writeStdoutLine("Usage: bothy-desktop-server --stdio | --acp | --socket [path] | --broker [options] | --spec <file> [--export-metrics <file>]")
        return@runBlocking 0
    }
    try {
        val parsed = parseServerArgs(args)
        when {
            parsed.specFile != null -> {
                val raw = Files.readString(parsed.specFile, StandardCharsets.UTF_8)
                val exec = DesktopSpecRunner.execute(DesktopSpecRunner.parseSpec(raw), exportMetricsPath = parsed.exportMetricsPath)
                writeStdoutLine(exec.resultJson.toString())
                if (exec.ok) 0 else 1
            }
            parsed.acpMode -> { serveDesktopAcp(parsed.overrides); 0 }
            parsed.brokerMode -> { serveBrokerDaemon(parsed); 0 }
            else -> { serveDesktopAppServer(parsed.overrides, parsed.useStdio, parsed.socketPath); 0 }
        }
    } catch (e: IllegalArgumentException) {
        System.err.println("Argument error: ${e.message}")
        2
    } catch (e: Exception) {
        System.err.println("Server error: ${e.message ?: e::class.simpleName}")
        1
    }
}

private fun writeStdoutLine(line: String) {
    System.out.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
    System.out.flush()
}

private data class ServerArgs(
    val overrides: DesktopConfigOverrides,
    val useStdio: Boolean,
    val socketPath: Path?,
    val acpMode: Boolean = false,
    val brokerMode: Boolean = false,
    val lockFile: Path? = null,
    val endpointFile: Path? = null,
    val idleTimeoutSeconds: Long? = null,
    val specFile: Path? = null,
    val exportMetricsPath: Path? = null,
)

private fun parseServerArgs(args: Array<String>): ServerArgs {
    var s = ServerArgs(DesktopConfigOverrides(), useStdio = false, socketPath = null)
    var i = 0
    while (i < args.size) {
        val flag = args[i++]
        fun nextVal(): String = args.getOrNull(i++) ?: throw IllegalArgumentException("Missing value for $flag")
        s = when (flag) {
            "--stdio" -> s.copy(useStdio = true)
            "--acp" -> s.copy(acpMode = true)
            "--broker" -> s.copy(brokerMode = true)
            "--lock" -> s.copy(lockFile = Path.of(nextVal()))
            "--endpoint-file" -> s.copy(endpointFile = Path.of(nextVal()))
            "--idle-timeout-sec" -> s.copy(idleTimeoutSeconds = nextVal().toLongOrNull() ?: throw IllegalArgumentException("Invalid --idle-timeout-sec"))
            "--spec" -> s.copy(specFile = Path.of(nextVal()))
            "--export-metrics" -> s.copy(exportMetricsPath = Path.of(nextVal()))
            "--socket" -> {
                val next = args.getOrNull(i)?.takeUnless { it.startsWith("--") }
                s.copy(socketPath = if (next == null) DesktopLauncher.defaultSocket() else Path.of(nextVal()))
            }
            else -> s.copy(overrides = parseOverrideFlag(s.overrides, flag, ::nextVal))
        }
    }
    require(s.specFile != null || s.acpMode || s.useStdio || s.socketPath != null || s.endpointFile != null) {
        "Specify --stdio, --acp, --socket [path], --endpoint-file <path>, or --spec <file>."
    }
    if (s.specFile == null) DesktopConfigLoader.load(s.overrides)
    return s
}

private fun parseOverrideFlag(o: DesktopConfigOverrides, flag: String, nextVal: () -> String): DesktopConfigOverrides = when (flag) {
    "--config" -> o.copy(configFile = Path.of(nextVal()))
    "--workspace" -> o.copy(workspaceDir = Path.of(nextVal()))
    "--storage" -> o.copy(storageDir = Path.of(nextVal()))
    "--protocol" -> o.copy(protocol = nextVal())
    "--model" -> o.copy(model = nextVal())
    "--reasoning", "--effort" -> o.copy(reasoningEffort = nextVal())
    "--base-url" -> o.copy(baseUrl = nextVal())
    "--api-key-env" -> o.copy(apiKeyEnv = nextVal())
    "--approval" -> o.copy(approvalPolicy = nextVal())
    "--max-rounds" -> o.copy(maxModelRounds = nextVal().toIntOrNull() ?: throw IllegalArgumentException("Invalid --max-rounds"))
    "--max-tools" -> o.copy(maxToolCallsPerTurn = nextVal().toIntOrNull() ?: throw IllegalArgumentException("Invalid --max-tools"))
    "--max-wall-ms" -> o.copy(maxWallClockMillis = nextVal().toLongOrNull() ?: throw IllegalArgumentException("Invalid --max-wall-ms"))
    "--context-window" -> o.copy(contextWindowTokens = nextVal().toLongOrNull() ?: throw IllegalArgumentException("Invalid --context-window"))
    "--no-shell" -> o.copy(enableShellTools = false)
    "--no-patch" -> o.copy(enablePatchTool = false)
    "--plan" -> o.copy(planMode = true)
    "--sandbox" -> o.copy(sandboxMode = nextVal())
    else -> throw IllegalArgumentException("Unknown server argument: $flag")
}

private suspend fun serveBrokerDaemon(args: ServerArgs) {
    var lockChannel: FileChannel? = null
    var lock: FileLock? = null
    val metaFile = args.lockFile?.let(DesktopBrokerLauncher::metaPathForLock)
    args.lockFile?.let { lockPath ->
        Files.createDirectories(lockPath.parent)
        lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        lock = runCatching { lockChannel!!.tryLock() }.getOrNull()
        if (lock == null) { runCatching { lockChannel?.close() }; return }
    }
    try {
        DesktopProfileHost.openFromOverrides(args.overrides, allowUnconfiguredModel = true).use { host ->
            metaFile?.let { DesktopBrokerLauncher.writeBrokerMeta(it) }
            args.socketPath?.let { path ->
                host.listenUnixSocket(path)
                System.err.println("bothy-desktop-broker listening on unix://${path.toAbsolutePath()}")
            }
            args.endpointFile?.let { epFile ->
                val handle = host.listenLoopbackBroker()
                DesktopBrokerLauncher.writeEndpointFile(epFile, handle.port, handle.token)
                System.err.println("bothy-desktop-broker listening on 127.0.0.1:${handle.port}")
            }
            awaitStopOrIdle(host, (args.idleTimeoutSeconds ?: 300L).coerceAtLeast(1L) * 1_000L, args.endpointFile)
        }
    } finally {
        metaFile?.let(DesktopBrokerLauncher::deleteOwnBrokerMeta)
        runCatching { lock?.release() }
        runCatching { lockChannel?.close() }
    }
}

private suspend fun awaitStopOrIdle(host: DesktopProfileHost, idleMs: Long, endpointFile: Path?) {
    val stop = CompletableDeferred<Unit>()
    val idle = CompletableDeferred<Unit>()
    val hook = Thread { stop.complete(Unit) }
    Runtime.getRuntime().addShutdownHook(hook)
    val idleJob = CoroutineScope(Dispatchers.IO).launch { host.awaitIdleShutdown(idleMs); idle.complete(Unit) }
    try {
        select<Unit> { stop.onAwait {}; idle.onAwait {} }
        idleJob.cancel()
    } finally {
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        endpointFile?.let { runCatching { Files.deleteIfExists(it) } }
    }
}

suspend fun serveDesktopAppServer(overrides: DesktopConfigOverrides, useStdio: Boolean, socketPath: Path?) {
    DesktopProfileHost.openFromOverrides(overrides, allowUnconfiguredModel = true).use { host ->
        socketPath?.let { host.listenUnixSocket(it) }
        if (useStdio) {
            host.serveStdio()
        } else {
            val stop = CompletableDeferred<Unit>()
            val hook = Thread { stop.complete(Unit) }
            Runtime.getRuntime().addShutdownHook(hook)
            try { stop.await() } finally { runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
        }
    }
}
