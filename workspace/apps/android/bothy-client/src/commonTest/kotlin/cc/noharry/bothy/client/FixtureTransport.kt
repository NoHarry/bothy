@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcError
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.bothy.client.protocol.ConcurrentMap
import cc.noharry.bothy.client.protocol.jsonRpcIdKey
import cc.noharry.bothy.client.transport.BothyTransport
import cc.noharry.bothy.client.transport.ConnectionState
import cc.noharry.bothy.client.transport.DeviceCapabilitiesBridge
import cc.noharry.bothy.client.transport.DeviceStatus
import cc.noharry.bothy.client.transport.TransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Sentinel returned from [FixtureTransport] request handlers to reply with a JSON-RPC error. */
data class FixtureRpcError(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

/** Deterministic in-memory [BothyTransport] for Protocol v3 RPC, reducer, and store tests. */
class FixtureTransport(
    private val onRequest: (suspend (method: String, params: JsonObject) -> Any?)? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : BothyTransport {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val incomingChannel = Channel<JsonRpcMessage>(capacity = 256)
    private val stateFlow = MutableStateFlow(ConnectionState.CONNECTED)
    private val reverseWaiters = ConcurrentMap<String, CompletableDeferred<JsonObject>>()

    val sentMessages = mutableListOf<JsonObject>()
    val sentMethods = mutableListOf<String>()
    var sendHook: (suspend (JsonRpcMessage) -> Unit)? = null
    var closeHook: (suspend () -> Unit)? = null

    override val incoming: Flow<JsonRpcMessage> = incomingChannel.receiveAsFlow()
    override val connectionState: StateFlow<ConnectionState> = stateFlow.asStateFlow()

    val pendingReverseWaiterCount: Int get() = reverseWaiters.size

    override suspend fun connect() {
        if (stateFlow.value == ConnectionState.DISCONNECTED) {
            stateFlow.value = ConnectionState.CONNECTED
        }
    }

    fun emitNotification(method: String, params: JsonObject = JsonObject(emptyMap())) {
        if (isClosed) return
        incomingChannel.trySend(JsonRpcNotification(method = method, params = params))
    }

    fun sendReverseRequest(
        id: JsonPrimitive,
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
    ): CompletableDeferred<JsonObject> {
        val waiter = CompletableDeferred<JsonObject>()
        reverseWaiters[jsonRpcIdKey(id)] = waiter
        incomingChannel.trySend(JsonRpcRequest(id = id, method = method, params = params))
        return waiter
    }

    fun emitMessage(message: JsonRpcMessage) {
        if (!isClosed) incomingChannel.trySend(message)
    }

    override suspend fun send(message: JsonRpcMessage) {
        if (isClosed) throw TransportException("FixtureTransport is closed.")
        sendHook?.invoke(message)
        val encoded = ProtocolJson.parseToJsonElement(JsonRpcCodec.encode(message)).jsonObject
        sentMessages += encoded
        when (message) {
            is JsonRpcRequest -> {
                sentMethods += message.method
                if (onRequest != null) {
                    val params = message.params as? JsonObject ?: JsonObject(emptyMap())
                    scope.launch { dispatchRequest(message.id, message.method, params) }
                }
            }
            is JsonRpcNotification -> sentMethods += message.method
            is JsonRpcResponse -> reverseWaiters.remove(jsonRpcIdKey(message.id))?.complete(encoded)
        }
    }

    override suspend fun disconnect() {
        if (isClosed) return
        closeHook?.invoke()
        if (isClosed) return
        stateFlow.value = ConnectionState.CLOSED
        incomingChannel.close()
        scope.cancel()
    }

    private suspend fun dispatchRequest(id: JsonPrimitive, method: String, params: JsonObject) {
        if (isClosed) return
        val reply = try {
            val result = onRequest?.invoke(method, params)
            if (isClosed) return
            when (result) {
                is FixtureRpcError -> JsonRpcResponse(
                    id = id,
                    error = JsonRpcError(code = result.code, message = result.message, data = result.data),
                )
                is JsonElement -> JsonRpcResponse(id = id, result = result)
                else -> JsonRpcResponse(id = id, result = JsonObject(emptyMap()))
            }
        } catch (error: Throwable) {
            if (isClosed) return
            JsonRpcResponse(
                id = id,
                error = JsonRpcError(code = -32603, message = error.message ?: error.toString()),
            )
        }
        incomingChannel.send(reply)
    }
}

/** Fake [DeviceCapabilitiesBridge] recording invocations and returning configurable status. */
class FakeDeviceCapabilitiesBridge(
    var status: DeviceStatus = DeviceStatus(
        platform = "android",
        embeddedRuntime = true,
        androidUseSupported = true,
        deviceToolsSupported = true,
        accessibilityEnabled = false,
        accessibilityConnected = false,
        notificationListenerEnabled = false,
        calendarPermissionGranted = false,
        notificationPermissionGranted = true,
        androidApiLevel = 35,
    ),
    var openAccessibilityResult: Boolean = true,
    var openNotificationListenerResult: Boolean = true,
    var requestCalendarResult: Boolean = true,
    var requestNotificationResult: Boolean = true,
) : DeviceCapabilitiesBridge {
    var accessibilityOpenCount: Int = 0
    var notificationListenerOpenCount: Int = 0
    var calendarRequestCount: Int = 0
    var notificationRequestCount: Int = 0

    override suspend fun getDeviceStatus(): DeviceStatus = status

    override suspend fun openAccessibilitySettings(): Boolean {
        accessibilityOpenCount++
        return openAccessibilityResult
    }

    override suspend fun openNotificationListenerSettings(): Boolean {
        notificationListenerOpenCount++
        return openNotificationListenerResult
    }

    override suspend fun requestCalendarPermissions(): Boolean {
        calendarRequestCount++
        return requestCalendarResult
    }

    override suspend fun requestNotificationPermission(): Boolean {
        notificationRequestCount++
        return requestNotificationResult
    }
}

fun sampleInitializeResult(
    serverName: String = "bothy-mobile-server",
    serverVersion: String = "1.0.0",
    configRevision: Long = 1L,
    approvalMode: String = "ASK",
    sandboxMode: String = "AUTO",
    canonicalEndpoint: String? = null,
    workspaceRoot: String? = null,
    shellEnabled: Boolean = false,
    fileEditEnabled: Boolean = false,
    profileId: String = "",
    features: List<String> = listOf("memory", "cards", "web"),
): JsonObject = buildJsonObject {
    put("protocolVersion", 3)
    put("serverName", serverName)
    put("serverVersion", serverVersion)
    put("configRevision", configRevision)
    put("approvalMode", approvalMode)
    put("sandboxMode", sandboxMode)
    canonicalEndpoint?.let { put("canonicalEndpoint", it) }
    workspaceRoot?.let { put("workspaceRoot", it) }
    put("shellEnabled", shellEnabled)
    put("fileEditEnabled", fileEditEnabled)
    if (profileId.isNotEmpty()) put("profileId", profileId)
    put("features", buildJsonArray { features.forEach { add(JsonPrimitive(it)) } })
}

fun sampleConfigSnapshot(
    revision: Long = 1L,
    providerId: String = "deepseek",
    wire: String = "chat_completions",
    baseUrl: String = "https://api.deepseek.com",
    canonicalEndpoint: String? = null,
    model: String = "deepseek-chat",
    hasApiKey: Boolean = true,
    approvalMode: String = "ASK",
    sandboxMode: String = "AUTO",
    shellEnabled: Boolean = false,
    fileEditEnabled: Boolean = false,
    reasoningEffort: String? = null,
): JsonObject = buildJsonObject {
    put("revision", revision)
    put("providerId", providerId)
    put("wire", wire)
    put("baseUrl", baseUrl)
    canonicalEndpoint?.let { put("canonicalEndpoint", it) }
    put("model", model)
    put("hasApiKey", hasApiKey)
    put("approvalMode", approvalMode)
    put("sandboxMode", sandboxMode)
    put("shellEnabled", shellEnabled)
    put("fileEditEnabled", fileEditEnabled)
    reasoningEffort?.let { put("reasoningEffort", it) }
}

fun sampleSessionSummary(
    sessionId: String,
    title: String = "New session",
    updatedAtEpochMillis: Long = 1_700_000_000_000L,
    headSeq: Long = 1L,
    status: String = "IDLE",
): JsonObject = buildJsonObject {
    put("sessionId", sessionId)
    put("title", title)
    put("createdAtEpochMillis", updatedAtEpochMillis - 1000L)
    put("updatedAtEpochMillis", updatedAtEpochMillis)
    put("headSeq", headSeq)
    put("status", status)
}

fun sampleSessionItem(
    itemId: String,
    turnId: String = "turn-1",
    kind: String,
    text: String,
    status: String = "COMPLETED",
    tool: String? = null,
    argumentsJson: String? = null,
    output: String? = null,
    errorCode: String? = null,
    metadata: Map<String, String> = emptyMap(),
): JsonObject = buildJsonObject {
    put("itemId", itemId)
    put("turnId", turnId)
    put("kind", kind)
    put("status", status)
    put("text", text)
    tool?.let { put("tool", it) }
    argumentsJson?.let { put("argumentsJson", it) }
    output?.let { put("output", it) }
    errorCode?.let { put("errorCode", it) }
    if (metadata.isNotEmpty()) {
        put("metadata", buildJsonObject { metadata.forEach { (k, v) -> put(k, v) } })
    }
}

fun sampleSessionRead(
    summary: JsonObject,
    items: List<JsonObject> = emptyList(),
    cursorSeq: Long = 1L,
    hasMore: Boolean = false,
    activeTurnId: String? = null,
): JsonObject = buildJsonObject {
    put("summary", summary)
    put("items", JsonArray(items))
    put("cursorSeq", cursorSeq)
    put("hasMore", hasMore)
    activeTurnId?.let { put("activeTurnId", it) }
}
