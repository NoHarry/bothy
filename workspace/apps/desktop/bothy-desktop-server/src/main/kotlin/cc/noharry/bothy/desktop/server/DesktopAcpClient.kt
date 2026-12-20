@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.acp.AcpTransport
import cc.noharry.agent.acp.StreamAcpTransport
import cc.noharry.bothy.desktop.protocol.DesktopAcpPendingPermissionDto
import cc.noharry.bothy.desktop.protocol.DesktopAcpPermissionOptionDto
import cc.noharry.bothy.desktop.protocol.DesktopAcpToolCallDto
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Streaming callbacks emitted by [DesktopAcpClient] while executing a standard ACP v1 prompt turn. */
internal interface DesktopAcpRunObserver {
    fun onSessionReady(acpSessionId: String) {}
    fun onMessageChunk(text: String) {}
    fun onThoughtChunk(text: String) {}
    fun onToolCall(call: DesktopAcpToolCallDto) {}
    fun onPlan(steps: List<String>) {}
    suspend fun onPermissionRequest(req: DesktopAcpPendingPermissionDto): Pair<String?, Boolean> = null to true
}

/** Result of one completed [DesktopAcpClient.runPrompt] turn. */
internal data class DesktopAcpPromptResult(
    val acpSessionId: String,
    val stopReason: String,
)

/**
 * Standard Agent Client Protocol (ACP v1) JSON-RPC 2.0 client communicating over any [AcpTransport]
 * (subprocess stdio or in-memory test pipe). Never injects foreign system prompts or wraps models.
 */
internal class DesktopAcpClient(
    private val transport: AcpTransport,
    private val scope: CoroutineScope,
    private val onCloseExtra: () -> Unit = {},
) : AutoCloseable {
    private val writeMutex = Mutex()
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    @Volatile private var observer: DesktopAcpRunObserver? = null
    @Volatile private var loadSessionSupported: Boolean = false
    @Volatile private var activeSessionId: String? = null
    private var readerJob: Job? = null

    fun startReader() {
        if (readerJob != null) return
        readerJob = scope.launch(Dispatchers.IO) { readLoop() }
    }

    suspend fun initialize(clientName: String = "bothy-desktop", clientVersion: String = "1.0.0"): JsonObject {
        startReader()
        val result = request(
            "initialize",
            buildJsonObject {
                put("protocolVersion", 1)
                put("clientCapabilities", buildJsonObject {})
                put("clientInfo", buildJsonObject { put("name", clientName); put("version", clientVersion) })
            },
        )
        val caps = result["agentCapabilities"] as? JsonObject
        loadSessionSupported = (caps?.get("loadSession") as? JsonPrimitive)?.booleanOrNull == true
        return result
    }

    suspend fun runPrompt(
        prompt: String,
        cwd: String,
        resumeSessionId: String? = null,
        mode: String? = null,
        runObserver: DesktopAcpRunObserver,
    ): DesktopAcpPromptResult {
        val sid = openOrResumeSession(cwd, resumeSessionId)
        activeSessionId = sid
        runObserver.onSessionReady(sid)
        if (!mode.isNullOrBlank()) {
            runCatching {
                request("session/set_mode", buildJsonObject { put("sessionId", sid); put("modeId", mode.trim()) })
            }
        }
        // Attach observer only after session/load history replay completes so resume turns show only new output.
        observer = runObserver
        val promptRes = request(
            "session/prompt",
            buildJsonObject {
                put("sessionId", sid)
                put("prompt", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", prompt) }) })
            },
        )
        val stopReason = (promptRes["stopReason"] as? JsonPrimitive)?.contentOrNull ?: "end_turn"
        return DesktopAcpPromptResult(acpSessionId = sid, stopReason = stopReason)
    }

    suspend fun cancelActiveSession() {
        val sid = activeSessionId ?: return
        notify("session/cancel", buildJsonObject { put("sessionId", sid) })
    }

    override fun close() {
        readerJob?.cancel()
        pending.values.forEach { it.cancel() }
        pending.clear()
        runCatching { transport.close() }
        runCatching { onCloseExtra() }
    }

    private suspend fun openOrResumeSession(cwd: String, resumeSessionId: String?): String {
        val wanted = resumeSessionId?.trim()?.takeIf { it.isNotEmpty() }
        if (wanted != null && loadSessionSupported) {
            val loaded = runCatching {
                request(
                    "session/load",
                    buildJsonObject { put("sessionId", wanted); put("cwd", cwd); put("mcpServers", JsonArray(emptyList())) },
                )
            }
            if (loaded.isSuccess) return wanted
        }
        val created = request(
            "session/new",
            buildJsonObject { put("cwd", cwd); put("mcpServers", JsonArray(emptyList())) },
        )
        return (created["sessionId"] as? JsonPrimitive)?.contentOrNull
            ?: throw IllegalStateException("ACP agent returned session/new without sessionId.")
    }

    private suspend fun request(method: String, params: JsonObject): JsonObject {
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id.toString()] = deferred
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        writeMutex.withLock { transport.send(payload.toString()) }
        return deferred.await()
    }

    private suspend fun notify(method: String, params: JsonObject) {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }
        writeMutex.withLock { transport.send(payload.toString()) }
    }

    private suspend fun readLoop() {
        try {
            while (true) {
                val line = transport.receive() ?: break
                if (line.isBlank()) continue
                val msg = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: continue
                handleIncoming(msg)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            pending.values.forEach { it.completeExceptionally(t) }
        } finally {
            val eof = IllegalStateException("ACP transport closed before response.")
            pending.values.forEach { if (!it.isCompleted) it.completeExceptionally(eof) }
        }
    }

    private fun handleIncoming(msg: JsonObject) {
        val method = (msg["method"] as? JsonPrimitive)?.contentOrNull
        val idEl = msg["id"]
        if (method == null) {
            resolveResponse(idEl, msg)
            return
        }
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        if (idEl == null) {
            if (method == "session/update") dispatchSessionUpdate(params)
        } else if (method == "session/request_permission") {
            scope.launch { handlePermissionRequest(idEl, params) }
        } else {
            scope.launch { respondError(idEl, -32601, "Unsupported client method: $method") }
        }
    }

    private fun resolveResponse(idEl: JsonElement?, msg: JsonObject) {
        val key = (idEl as? JsonPrimitive)?.contentOrNull ?: return
        val deferred = pending.remove(key) ?: return
        val err = msg["error"] as? JsonObject
        if (err != null) {
            val code = (err["code"] as? JsonPrimitive)?.intOrNull ?: -32000
            val text = (err["message"] as? JsonPrimitive)?.contentOrNull ?: "ACP RPC error ($code)"
            deferred.completeExceptionally(IllegalStateException("ACP error $code: $text"))
        } else {
            deferred.complete(msg["result"] as? JsonObject ?: JsonObject(emptyMap()))
        }
    }

    private fun dispatchSessionUpdate(params: JsonObject) {
        val obs = observer ?: return
        val update = params["update"] as? JsonObject ?: return
        when ((update["sessionUpdate"] as? JsonPrimitive)?.contentOrNull) {
            "agent_message_chunk" -> extractChunkText(update)?.let(obs::onMessageChunk)
            "agent_thought_chunk" -> extractChunkText(update)?.let(obs::onThoughtChunk)
            "tool_call", "tool_call_update" -> obs.onToolCall(parseToolCallUpdate(update))
            "plan" -> obs.onPlan(parsePlanEntries(update))
        }
    }

    private suspend fun handlePermissionRequest(idEl: JsonElement, params: JsonObject) {
        val obs = observer
        val reqDto = parsePermissionRequest(idEl, params)
        val (optionId, cancelled) = if (obs != null) {
            runCatching { obs.onPermissionRequest(reqDto) }.getOrDefault(null to true)
        } else {
            null to true
        }
        val outcome = if (!cancelled && !optionId.isNullOrBlank()) {
            buildJsonObject { put("outcome", "selected"); put("optionId", optionId) }
        } else {
            buildJsonObject { put("outcome", "cancelled") }
        }
        val reply = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", idEl)
            put("result", buildJsonObject { put("outcome", outcome) })
        }
        writeMutex.withLock { transport.send(reply.toString()) }
    }

    private suspend fun respondError(idEl: JsonElement, code: Int, message: String) {
        val reply = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", idEl)
            put("error", buildJsonObject { put("code", code); put("message", message) })
        }
        writeMutex.withLock { transport.send(reply.toString()) }
    }

    companion object {
        fun spawnProcess(
            command: List<String>,
            workingDir: Path,
            env: Map<String, String>,
            scope: CoroutineScope,
        ): DesktopAcpClient {
            require(command.isNotEmpty()) { "ACP command must not be empty." }
            val pb = ProcessBuilder(command).directory(workingDir.toFile())
            pb.environment().putAll(env)
            val proc = pb.start()
            val stderrDrain = scope.launch(Dispatchers.IO) {
                runCatching { proc.errorStream.bufferedReader().use { r -> while (r.readLine() != null) { /* drain stderr */ } } }
            }
            val transport = StreamAcpTransport(proc.inputStream, proc.outputStream)
            return DesktopAcpClient(transport, scope) {
                stderrDrain.cancel()
                if (proc.isAlive) {
                    proc.destroy()
                    if (!proc.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) proc.destroyForcibly()
                }
            }
        }
    }
}

private fun extractChunkText(update: JsonObject): String? {
    val content = update["content"] as? JsonObject ?: return null
    return (content["text"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
}

private fun parseToolCallUpdate(update: JsonObject): DesktopAcpToolCallDto {
    val callId = (update["toolCallId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val title = (update["title"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val kind = (update["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val status = (update["status"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val rawOut = update["rawOutput"]?.toString()?.take(600).orEmpty()
    return DesktopAcpToolCallDto(callId = callId, title = title, kind = kind, status = status, output = rawOut)
}

private fun parsePlanEntries(update: JsonObject): List<String> =
    (update["entries"] as? JsonArray)?.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val content = (obj["content"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val st = (obj["status"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        if (st != null) "[$st] $content" else content
    }.orEmpty()

private fun parsePermissionRequest(idEl: JsonElement, params: JsonObject): DesktopAcpPendingPermissionDto {
    val reqId = (idEl as? JsonPrimitive)?.contentOrNull ?: idEl.toString()
    val tc = params["toolCall"] as? JsonObject
    val title = (tc?.get("title") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val kind = (tc?.get("kind") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val toolName = (tc?.get("toolCallId") as? JsonPrimitive)?.contentOrNull.orEmpty()
    val options = (params["options"] as? JsonArray)?.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val oid = (o["optionId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
        val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: oid
        val oKind = (o["kind"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        DesktopAcpPermissionOptionDto(optionId = oid, name = name, kind = oKind)
    }.orEmpty()
    return DesktopAcpPendingPermissionDto(requestId = reqId, title = title, toolName = toolName, kind = kind, options = options)
}
