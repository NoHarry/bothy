package cc.noharry.bothy.desktop.tools.mcp

import cc.noharry.agent.mcp.McpCallOptions
import cc.noharry.agent.mcp.McpCallOutcome
import cc.noharry.agent.mcp.McpClient
import cc.noharry.agent.mcp.McpConnectResult
import cc.noharry.agent.mcp.McpDialectKind
import cc.noharry.agent.mcp.McpJsonRpcClassifier
import cc.noharry.agent.mcp.McpListChangedKind
import cc.noharry.agent.mcp.McpMethods
import cc.noharry.agent.mcp.McpProtocolMode
import cc.noharry.agent.mcp.McpProtocolVersions
import cc.noharry.agent.mcp.McpRpcErrorCodes
import cc.noharry.agent.mcp.McpServerNotification
import cc.noharry.agent.mcp.McpSseEvent
import cc.noharry.agent.mcp.McpStatus
import cc.noharry.agent.mcp.McpSubscriptionRequest
import cc.noharry.bothy.desktop.process.ProcessTreeKiller
import cc.noharry.bothy.desktop.tools.process.BoundedOutputBuffer
import cc.noharry.bothy.desktop.tools.process.EnvironmentInheritanceMode
import cc.noharry.bothy.desktop.tools.process.ProcessEnvironmentSanitizer
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class StdioMcpServerConfig(
    val id: String,
    val command: List<String>,
    val workingDir: Path? = null,
    val env: Map<String, String> = emptyMap(),
    val allowedParentEnvKeys: Set<String> = emptySet(),
    val initializeTimeoutMillis: Long = 15_000L,
    val exchangeTimeoutMillis: Long = 60_000L,
    val maxFrameBytes: Int = 4 * 1024 * 1024,
) {
    override fun toString(): String = "StdioMcpServerConfig([REDACTED])"
}

/**
 * Hardened JVM stdio implementation of SDK [McpClient]:
 * - Per-connection generation isolation (old child cleanup can never corrupt a reconnected child).
 * - Bounded async writer queue & single end-to-end exchange deadline; shutdown kills child without blocking on writes.
 * - Strict post-dispatch [McpCallOutcome.UnknownOutcome] on any write/flush/timeout/EOF failure for non-idempotent calls.
 * - Bounded frame reader, version validation, server-initiated `ping` / method-not-found handling (numeric & string IDs).
 */
class StdioMcpClient(
    private val config: StdioMcpServerConfig,
    private val clientName: String = "bothy-desktop",
    private val clientVersion: String = "0.1.0",
    private val secretsToRedact: () -> Collection<String> = { emptyList() },
) : McpClient {
    override val protocolMode: McpProtocolMode = McpProtocolMode.LEGACY_2025

    override val negotiatedDialect: McpDialectKind? get() = activeGen.get()?.dialect

    private val json = Json { ignoreUnknownKeys = true }
    private val lifecycleMutex = Mutex()
    private val nextId = AtomicLong(0L)
    private val listeners = CopyOnWriteArrayList<(McpServerNotification) -> Unit>()
    private val stderrBuffer = BoundedOutputBuffer(16_384)
    private val closed = AtomicBoolean(false)

    private val activeGen = AtomicReference<Generation?>()

    private val shutdown = ProcessTreeKiller.onShutdown { closeSync() }

    fun recentStderr(): String = redact(stderrBuffer.readTail(4_096))

    override suspend fun connect(): McpConnectResult = lifecycleMutex.withLock {
        if (closed.get()) return@withLock McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "StdioMcpClient is closed.")
        if (activeGen.get()?.isUsable() == true) return@withLock McpConnectResult(McpStatus.OK)
        require(config.command.isNotEmpty()) { "Stdio MCP server '${config.id}' command must not be empty." }
        startNewGenerationLocked()
    }

    override suspend fun discover(): McpCallOutcome =
        call(McpMethods.SERVER_DISCOVER, JsonObject(emptyMap()), McpCallOptions(idempotent = true))

    override suspend fun call(method: String, params: JsonObject, options: McpCallOptions): McpCallOutcome {
        val idempotent = options.idempotent ?: (method in McpMethods.DEFAULT_IDEMPOTENT_METHODS)
        val deadline = deadline(options.timeoutMillis ?: config.exchangeTimeoutMillis)
        val gen = withTimeoutOrNull(remaining(deadline)) { ensureConnectedGeneration() }
            ?: return McpCallOutcome.TransportFailure("Stdio MCP server '${config.id}' failed to connect", retryable = true)
        return exchangeOnGeneration(gen, method, params, deadline, idempotent)
    }

    override fun listenSubscriptions(request: McpSubscriptionRequest): Flow<McpServerNotification> = emptyFlow()

    override fun openEventStream(): Flow<McpSseEvent> = emptyFlow()

    override fun addNotificationListener(listener: (McpServerNotification) -> Unit): () -> Unit {
        listeners += listener
        return { listeners.remove(listener) }
    }

    override suspend fun close() {
        withContext(NonCancellable + Dispatchers.IO) { closeSync() }
    }

    fun closeSync() {
        if (!closed.compareAndSet(false, true)) return
        activeGen.get()?.let { terminateGeneration(it, "Stdio MCP client closed") }
        shutdown.close()
    }

    private suspend fun ensureConnectedGeneration(): Generation? {
        if (closed.get()) return null
        val existing = activeGen.get()
        if (existing != null && existing.isUsable()) return existing
        val conn = connect()
        return if (conn.ok) activeGen.get()?.takeIf { it.isUsable() } else null
    }

    private suspend fun startNewGenerationLocked(): McpConnectResult {
        activeGen.get()?.let { terminateGeneration(it, "Reconnecting stdio MCP server") }
        val child = try {
            spawnChildProcess()
        } catch (e: Exception) {
            return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = redact("Spawn failed: ${e.message}"))
        }
        val gen = Generation(child)
        if (!activeGen.compareAndSet(null, gen) || closed.get()) {
            terminateGeneration(gen, "Closed while starting")
            return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "Client closed")
        }
        return try {
            gen.startThreads()
            performHandshake(gen)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { terminateGeneration(gen, "Initialize cancelled") }
            throw cancelled
        } catch (e: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { terminateGeneration(gen, "Initialize failed") }
            McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = redact("${e.message}. stderr=${recentStderr().take(300)}"))
        }
    }

    private fun spawnChildProcess(): Process {
        val pb = ProcessBuilder(config.command)
        config.workingDir?.let { pb.directory(it.toFile()) }
        pb.environment().clear()
        pb.environment().putAll(
            ProcessEnvironmentSanitizer.buildEnvironment(
                allowedParentKeys = config.allowedParentEnvKeys,
                extraEnv = config.env,
                nonInteractiveDefaults = false,
                inheritMode = EnvironmentInheritanceMode.CORE_ALLOWLIST,
            ),
        )
        return ProcessTreeKiller.start(pb)
    }

    private suspend fun performHandshake(gen: Generation): McpConnectResult {
        val params = buildJsonObject {
            put("protocolVersion", McpProtocolVersions.LEGACY_2025_11)
            put("capabilities", JsonObject(emptyMap()))
            put("clientInfo", buildJsonObject {
                put("name", clientName)
                put("version", clientVersion)
            })
        }
        return when (val outcome = exchangeOnGeneration(gen, McpMethods.INITIALIZE, params, deadline(config.initializeTimeoutMillis), idempotent = true)) {
            is McpCallOutcome.Complete -> validateHandshakeResult(gen, outcome.result)
            is McpCallOutcome.RpcFailure -> {
                terminateGeneration(gen, outcome.message)
                McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "MCP initialize RPC error ${outcome.code}: ${outcome.message}")
            }
            is McpCallOutcome.TransportFailure -> {
                terminateGeneration(gen, outcome.message)
                McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = redact(outcome.message))
            }
            else -> {
                terminateGeneration(gen, outcome.toString())
                McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = redact(outcome.toString()))
            }
        }
    }

    private fun validateHandshakeResult(gen: Generation, result: JsonElement): McpConnectResult {
        val version = (result as? JsonObject)?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
        if (version.isNullOrEmpty() || version !in setOf("2025-11-25", "2025-06-18", "2025-03-26")) {
            terminateGeneration(gen, "Unsupported protocol version: $version")
            return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "Unsupported MCP protocolVersion '$version'.")
        }
        val initializedFrame = buildNotificationFrame(McpMethods.NOTIFICATIONS_INITIALIZED, JsonObject(emptyMap()))
        if (!gen.offerFrame(initializedFrame)) {
            terminateGeneration(gen, "Failed to enqueue notifications/initialized")
            return McpConnectResult(McpStatus.CONNECT_ERROR, errorMessage = "Failed to send notifications/initialized.")
        }
        gen.dialect = McpDialectKind.Legacy2025(version)
        gen.markReady()
        check(!closed.get() && gen.isUsable())
        return McpConnectResult(McpStatus.OK)
    }

    private suspend fun exchangeOnGeneration(
        gen: Generation,
        method: String,
        params: JsonObject,
        deadline: Long,
        idempotent: Boolean,
    ): McpCallOutcome {
        val id = nextId.incrementAndGet()
        val item = QueuedFrame(buildRequestFrame(id, method, params), deadline)
        val response = CompletableDeferred<String>()
        val key = JsonPrimitive(id)
        gen.pending[key] = response
        try {
            if (!gen.enqueue(item)) return McpCallOutcome.TransportFailure("Write queue closed or full", retryable = true)
            return withTimeoutOrNull(remaining(deadline)) {
                item.done.await()
                val outcome = McpJsonRpcClassifier.classifyRawResponse(
                    response.await(), expectedId = key, allowNullIdOnError = false,
                    validateToolCallResult = method == "tools/call",
                    ambiguousFailureIsUnknown = !idempotent,
                )
                when {
                    outcome is McpCallOutcome.RpcFailure -> outcome.copy(message = redact(outcome.message))
                    outcome is McpCallOutcome.Complete && outcome.result !is JsonObject ->
                        throw IOException("Expected MCP result object")
                    outcome is McpCallOutcome.UnknownOutcome -> {
                        gen.offerFrame(buildCancelFrame(id, "Invalid response"))
                        outcome
                    }
                    else -> outcome
                }
            } ?: throw IOException("Request deadline expired")
        } catch (e: IOException) {
            if (item.cancelQueued()) return McpCallOutcome.TransportFailure("Request not dispatched", retryable = true)
            gen.offerFrame(buildCancelFrame(id, "Transport failure"))
            return postDispatchFailure(e.message.orEmpty(), idempotent)
        } catch (e: CancellationException) {
            if (!item.cancelQueued()) gen.offerFrame(buildCancelFrame(id, "Cancelled"))
            throw e
        } finally {
            gen.pending.remove(key)
        }
    }

    private fun deadline(timeout: Long) = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.coerceAtLeast(0))

    private fun remaining(deadline: Long) = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0)

    private fun postDispatchFailure(message: String, idempotent: Boolean): McpCallOutcome =
        if (idempotent) {
            McpCallOutcome.TransportFailure(message = redact(message), retryable = true)
        } else {
            McpCallOutcome.UnknownOutcome(
                message = redact("Non-idempotent MCP stdio call had ambiguous post-dispatch failure: $message"),
                causeMessage = redact(message),
            )
        }

    // Decode only routing metadata. Never materialize or reserialize a response before SDK validation.
    @kotlinx.serialization.Serializable
    private data class Route(val id: JsonPrimitive? = null, val method: JsonPrimitive? = null)

    private fun handleIncomingLine(gen: Generation, line: String) {
        val route = runCatching { json.decodeFromString<Route>(line) }.getOrNull()
            ?: throw IOException("Malformed JSON-RPC frame")
        if (route.method == null && route.id != null) {
            gen.pending.remove(route.id)?.complete(line)
            return
        }
        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
            ?: throw IOException("Malformed JSON-RPC frame")
        if (obj["jsonrpc"] != JsonPrimitive("2.0")) throw IOException("Invalid JSON-RPC version")
        val id = obj["id"] as? JsonPrimitive
        if ("id" in obj && (id == null || (!id.isString && id.longOrNull == null))) throw IOException("Invalid ID")
        val method = (obj["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if ("method" in obj && (method == null || "result" in obj || "error" in obj)) throw IOException("Invalid request")
        when {
            id != null && method != null -> handleServerRequest(gen, id, method)
            method != null -> {
                val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
                runCatching { parseNotification(method, params) }.getOrNull()?.let(::dispatchNotification)
            }
            else -> throw IOException("Missing RPC method or ID")
        }
    }

    private fun handleServerRequest(gen: Generation, idElem: JsonPrimitive, method: String) {
        val reply = if (method == "ping") {
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", idElem)
                put("result", JsonObject(emptyMap()))
            }.toString()
        } else {
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", idElem)
                put(
                    "error",
                    buildJsonObject {
                        put("code", McpRpcErrorCodes.METHOD_NOT_FOUND)
                        put("message", "Method not supported by stdio client: $method")
                    },
                )
            }.toString()
        }
        gen.offerFrame(reply)
    }

    private fun parseNotification(method: String, params: JsonObject): McpServerNotification = when (method) {
        McpMethods.NOTIFICATIONS_TOOLS_LIST_CHANGED -> McpServerNotification.ListChanged(McpListChangedKind.TOOLS, params)
        McpMethods.NOTIFICATIONS_RESOURCES_LIST_CHANGED -> McpServerNotification.ListChanged(McpListChangedKind.RESOURCES, params)
        McpMethods.NOTIFICATIONS_PROMPTS_LIST_CHANGED -> McpServerNotification.ListChanged(McpListChangedKind.PROMPTS, params)
        McpMethods.NOTIFICATIONS_RESOURCES_UPDATED -> McpServerNotification.ResourceUpdated(
            uri = (params["uri"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
            params = params,
        )
        McpMethods.NOTIFICATIONS_PROGRESS -> McpServerNotification.Progress(
            progressToken = params["progressToken"],
            progress = (params["progress"] as? JsonPrimitive)?.doubleOrNull,
            total = (params["total"] as? JsonPrimitive)?.doubleOrNull,
            message = (params["message"] as? JsonPrimitive)?.contentOrNull,
            params = params,
        )
        else -> McpServerNotification.Custom(method, params)
    }

    private fun dispatchNotification(notification: McpServerNotification) {
        listeners.forEach { listener -> runCatching { listener(notification) } }
    }

    private fun terminateGeneration(gen: Generation, reason: String) {
        try {
            gen.shutdown(reason)
        } finally {
            activeGen.compareAndSet(gen, null)
        }
    }

    private fun buildRequestFrame(id: Long, method: String, params: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }.toString()

    private fun buildNotificationFrame(method: String, params: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", method)
        put("params", params)
    }.toString()

    private fun buildCancelFrame(id: Long, reason: String): String = buildNotificationFrame(
        "notifications/cancelled",
        buildJsonObject {
            put("requestId", id)
            put("reason", reason)
        },
    )

    private val configuredCredentials by lazy {
        CredentialValues().apply {
            stdio(config.command, config.env)
            inherited(config.allowedParentEnvKeys, System::getenv)
        }.snapshot()
    }

    private fun redact(text: String): String {
        var result = text
        for (secret in (configuredCredentials + secretsToRedact()).sortedByDescending { it.length }) {
            if (secret.isNotEmpty()) result = result.replace(secret, "[REDACTED]")
        }
        return result
    }

    private enum class State { QUEUED, WRITING, SENT, CANCELLED }

    private class QueuedFrame(val frame: String, val deadline: Long) {
        val state = AtomicReference(State.QUEUED)
        val done = CompletableDeferred<Unit>()
        fun cancelQueued() = state.compareAndSet(State.QUEUED, State.CANCELLED) || state.get() == State.CANCELLED
    }

    private inner class Generation(private val child: Process) {
        @Volatile var dialect: McpDialectKind? = null
        val pending = ConcurrentHashMap<JsonPrimitive, CompletableDeferred<String>>()
        private val writeQueue = LinkedBlockingQueue<QueuedFrame>(128)
        private val shutdownFlag = AtomicBoolean(false)
        private val readyFlag = AtomicBoolean(false)
        @Volatile private var writerThread: Thread? = null

        fun isAlive(): Boolean = !shutdownFlag.get() && child.isAlive
        fun isUsable(): Boolean = readyFlag.get() && isAlive()
        fun markReady() { readyFlag.set(true) }

        fun enqueue(item: QueuedFrame): Boolean {
            if (!isAlive() || !writeQueue.offer(item)) return false
            return !shutdownFlag.get() || !writeQueue.remove(item)
        }

        fun offerFrame(frame: String) = enqueue(QueuedFrame(frame, deadline(config.exchangeTimeoutMillis)))

        fun startThreads() {
            writerThread = thread(isDaemon = true, name = "mcp-stdio-wr-${config.id}") { runWriter() }
            thread(isDaemon = true, name = "mcp-stdio-rd-${config.id}") { runReader() }
            thread(isDaemon = true, name = "mcp-stdio-err-${config.id}") { runStderrDrain() }
        }

        @Synchronized fun shutdown(reason: String) {
            if (!shutdownFlag.compareAndSet(false, true)) return
            readyFlag.set(false)
            try {
                ProcessTreeKiller.killTree(child)
            } finally {
                writerThread?.interrupt()
                failAll(IOException(reason))
            }
        }

        private fun runWriter() {
            val out = child.outputStream
            try {
                while (!shutdownFlag.get() && child.isAlive) {
                    val item = writeQueue.poll(100L, TimeUnit.MILLISECONDS) ?: continue
                    if (System.nanoTime() >= item.deadline || !item.state.compareAndSet(State.QUEUED, State.WRITING)) {
                        item.cancelQueued()
                        item.done.completeExceptionally(IOException("Frame expired"))
                        continue
                    }
                    try {
                        val bytes = (item.frame + "\n").toByteArray(StandardCharsets.UTF_8)
                        out.write(bytes)
                        out.flush()
                        item.state.set(State.SENT)
                        item.done.complete(Unit)
                    } catch (io: IOException) {
                        item.done.completeExceptionally(io)
                        throw io
                    }
                }
            } catch (_: Exception) {
                // Child exited or writer interrupted during shutdown.
            } finally {
                terminateGeneration(this, "Stdio MCP writer terminated")
            }
        }

        private fun runReader() {
            val input = BufferedInputStream(child.inputStream)
            try {
                while (!shutdownFlag.get()) {
                    val line = readBoundedLine(input, config.maxFrameBytes) ?: break
                    if (line.isNotBlank()) handleIncomingLine(this, line)
                }
            } catch (_: IOException) {
                // Child exited, stream closed, or frame limit exceeded.
            } finally {
                terminateGeneration(this, "Stdio MCP reader terminated")
            }
        }

        private fun runStderrDrain() {
            val buf = ByteArray(4096)
            try {
                while (true) {
                    val n = child.errorStream.read(buf)
                    if (n < 0) break
                    stderrBuffer.append(buf, n)
                }
            } catch (_: IOException) {
                // Stderr closed on process exit.
            } finally {
                stderrBuffer.finish()
            }
        }

        private fun failAll(err: IOException) {
            while (true) {
                val queued = writeQueue.poll() ?: break
                queued.cancelQueued()
                queued.done.completeExceptionally(err)
            }
            pending.keys.toList().forEach { key -> pending.remove(key)?.completeExceptionally(err) }
        }
    }

    private fun readBoundedLine(input: InputStream, maxBytes: Int): String? {
        val buf = ByteArrayOutputStream(256)
        var sawAny = false
        while (true) {
            val b = input.read()
            if (b < 0) return if (!sawAny) null else buf.toString(StandardCharsets.UTF_8)
            sawAny = true
            if (b == '\n'.code) return buf.toString(StandardCharsets.UTF_8).trimEnd('\r')
            if (buf.size() >= maxBytes) throw IOException("Stdio MCP frame exceeded maxFrameBytes=$maxBytes")
            buf.write(b)
        }
    }
}
