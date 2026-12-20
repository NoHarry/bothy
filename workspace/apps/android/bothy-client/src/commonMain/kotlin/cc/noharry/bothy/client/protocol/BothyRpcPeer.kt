@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcError
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.client.transport.BothyTransport
import cc.noharry.bothy.client.transport.ConnectionState
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

typealias ReverseRpcHandler = suspend (JsonRpcRequest) -> JsonElement?
typealias ManagedReverseRpcHandler = (JsonRpcRequest, ReverseRpcResponder) -> Unit

/**
 * Bidirectional `JsonRpcMessage`-native JSON-RPC 2.0 peer over [BothyTransport] supporting
 * unified per-request timeouts, collision-free IDs, ordered notifications, and managed reverse RPCs.
 */
class BothyRpcPeer(
    private val transport: BothyTransport,
    private val onNotification: (suspend (JsonRpcNotification) -> Unit)? = null,
    private val onClosed: (() -> Unit)? = null,
    private val onError: ((Throwable) -> Unit)? = null,
    val defaultTimeoutMs: Long = DEFAULT_TIMEOUT_MS,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val nextId = AtomicLong(1L)
    private val closed = AtomicBoolean(false)
    private val pending = ConcurrentMap<String, CompletableDeferred<JsonElement>>()
    private val handlers = ConcurrentMap<String, ReverseRpcHandler>()
    private val managedHandlers = ConcurrentMap<String, ManagedReverseRpcHandler>()
    private val incomingJob: Job
    private val stateMonitorJob: Job

    val isClosed: Boolean get() = closed.load()
    val pendingRequestCount: Int get() = pending.size

    init {
        incomingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) { collectIncomingMessages() }
        stateMonitorJob = scope.launch(start = CoroutineStart.UNDISPATCHED) { monitorTransportState() }
    }

    /** Registers an async reverse-RPC handler for server-initiated [method] requests. */
    fun registerHandler(method: String, handler: ReverseRpcHandler) {
        managedHandlers.remove(method)
        handlers[method] = handler
    }

    /** Registers a managed reverse-RPC handler receiving an explicit [ReverseRpcResponder]. */
    fun registerManagedHandler(method: String, handler: ManagedReverseRpcHandler) {
        handlers.remove(method)
        managedHandlers[method] = handler
    }

    /** Sends a typed `agent-app-protocol` [RequestMethod] and decodes its typed result. */
    suspend fun <P, R> request(
        method: RequestMethod<P, R>,
        params: P,
        timeoutMs: Long? = null,
    ): R {
        val encoded = try {
            ProtocolJson.encodeToJsonElement(method.params, params)
        } catch (error: Throwable) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.INVALID_PARAMS,
                message = "Failed to encode ${method.name} params: ${error.message}",
                origin = JsonRpcErrorOrigin.LOCAL_VALIDATION,
                cause = error,
            )
        }
        val raw = requestRaw(method.name, encoded, timeoutMs)
        return try {
            ProtocolJson.decodeFromJsonElement(method.result, raw)
        } catch (error: Throwable) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.INVALID_PARAMS,
                message = "Unreadable answer to ${method.name}: ${error.message}",
                origin = JsonRpcErrorOrigin.REMOTE,
                cause = error,
            )
        }
    }

    /** Sends a raw JSON-RPC request under one bounded timeout covering send + reply wait. */
    suspend fun requestRaw(
        method: String,
        params: JsonElement? = JsonObject(emptyMap()),
        timeoutMs: Long? = null,
    ): JsonElement {
        ensureOpen()
        val id = JsonPrimitive(nextId.fetchAndAdd(1L))
        val key = jsonRpcIdKey(id)
        val message = JsonRpcRequest(id = id, method = method, params = params ?: JsonObject(emptyMap()))
        val deferred = CompletableDeferred<JsonElement>()
        pending[key] = deferred
        val effectiveTimeout = (timeoutMs ?: defaultTimeoutMs).coerceAtLeast(1L)
        return awaitRequestOutcome(key, method, message, deferred, effectiveTimeout)
    }

    /** Sends a typed `agent-app-protocol` notification (no ID, no response). */
    suspend fun <P> notify(method: NotificationMethod<P>, params: P) {
        val encoded = try {
            ProtocolJson.encodeToJsonElement(method.params, params)
        } catch (error: Throwable) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.INVALID_PARAMS,
                message = "Failed to encode ${method.name} notification: ${error.message}",
                origin = JsonRpcErrorOrigin.LOCAL_VALIDATION,
                cause = error,
            )
        }
        notifyRaw(method.name, encoded)
    }

    /** Sends a raw JSON-RPC notification (no ID, no response). */
    suspend fun notifyRaw(method: String, params: JsonElement? = JsonObject(emptyMap())) {
        ensureOpen()
        val message = JsonRpcNotification(method = method, params = params ?: JsonObject(emptyMap()))
        sendWithTimeout(message, method, isNotification = true)
    }

    /** Synchronously closes the logical peer and starts bounded asynchronous transport teardown. */
    fun closeImmediately(transportCloseTimeoutMs: Long = DEFAULT_TRANSPORT_CLOSE_TIMEOUT_MS) {
        failPendingAndClose(null)
        incomingJob.cancel()
        stateMonitorJob.cancel()
        scope.launch {
            withTimeoutOrNull(transportCloseTimeoutMs) { runCatching { transport.disconnect() } }
            scope.cancel()
        }
    }

    /** Closes the peer, fails in-flight requests cleanly, and disconnects the underlying transport. */
    suspend fun close() {
        failPendingAndClose(null)
        incomingJob.cancel()
        stateMonitorJob.cancel()
        runCatching { transport.disconnect() }
        scope.cancel()
    }

    private fun ensureOpen() {
        if (closed.load()) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.CONNECTION_CLOSED,
                message = "RPC connection is closed.",
                origin = JsonRpcErrorOrigin.TRANSPORT,
            )
        }
    }

    private suspend fun awaitRequestOutcome(
        key: String,
        method: String,
        message: JsonRpcRequest,
        deferred: CompletableDeferred<JsonElement>,
        timeoutMs: Long,
    ): JsonElement = try {
        withTimeout(timeoutMs) {
            transport.send(message)
            deferred.await()
        }
    } catch (timeout: TimeoutCancellationException) {
        throw BothyRpcException(
            code = JsonRpcErrorCodes.INTERNAL_ERROR,
            message = "RPC request timed out: $method",
            origin = JsonRpcErrorOrigin.TIMEOUT,
            cause = timeout,
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (rpc: BothyRpcException) {
        throw rpc
    } catch (error: Throwable) {
        throw BothyRpcException(
            code = JsonRpcErrorCodes.CONNECTION_CLOSED,
            message = "Failed to send $method: ${error.message}",
            origin = JsonRpcErrorOrigin.TRANSPORT,
            cause = error,
        )
    } finally {
        pending.remove(key)
        if (!deferred.isCompleted) deferred.cancel()
    }

    private suspend fun sendWithTimeout(message: JsonRpcMessage, method: String, isNotification: Boolean) {
        val label = if (isNotification) "notifying" else "sending"
        try {
            withTimeout(defaultTimeoutMs.coerceAtLeast(1L)) { transport.send(message) }
        } catch (timeout: TimeoutCancellationException) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.INTERNAL_ERROR,
                message = "Timed out $label $method.",
                origin = JsonRpcErrorOrigin.TIMEOUT,
                cause = timeout,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            throw BothyRpcException(
                code = JsonRpcErrorCodes.CONNECTION_CLOSED,
                message = "Failed $label $method: ${error.message}",
                origin = JsonRpcErrorOrigin.TRANSPORT,
                cause = error,
            )
        }
    }

    private suspend fun collectIncomingMessages() {
        try {
            transport.incoming.collect { message -> handleIncomingMessage(message) }
            failPendingAndClose(null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onError?.invoke(error)
            failPendingAndClose(error)
        }
    }

    private suspend fun monitorTransportState() {
        try {
            transport.connectionState.collect { state ->
                if (state == ConnectionState.CLOSED || state == ConnectionState.ERROR) {
                    failPendingAndClose(null)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
    }

    private suspend fun handleIncomingMessage(message: JsonRpcMessage) {
        when (message) {
            is JsonRpcResponse -> handleResponse(message)
            is JsonRpcNotification -> handleNotification(message)
            is JsonRpcRequest -> scope.launch(start = CoroutineStart.UNDISPATCHED) { dispatchReverseRequest(message) }
        }
    }

    private fun handleResponse(response: JsonRpcResponse) {
        val waiter = pending.remove(jsonRpcIdKey(response.id)) ?: return
        if (waiter.isCompleted) return
        val err = response.error
        if (err != null) {
            waiter.completeExceptionally(
                BothyRpcException(err.code, err.message, err.data, origin = JsonRpcErrorOrigin.REMOTE),
            )
        } else {
            waiter.complete(response.result ?: JsonNull)
        }
    }

    private suspend fun handleNotification(notification: JsonRpcNotification) {
        try {
            onNotification?.invoke(notification)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            onError?.invoke(error)
        }
    }

    private suspend fun dispatchReverseRequest(request: JsonRpcRequest) {
        val managed = managedHandlers[request.method]
        if (managed != null) {
            invokeManagedHandler(managed, request)
            return
        }
        val handler = handlers[request.method]
        if (handler == null) {
            val outcome = sendReverseResponse(
                JsonRpcResponse(
                    id = request.id,
                    error = JsonRpcError(
                        code = JsonRpcErrorCodes.METHOD_NOT_FOUND,
                        message = "Unhandled reverse RPC method: ${request.method}",
                    ),
                ),
            )
            if (outcome.timedOut) closeImmediately()
            return
        }
        invokeSimpleHandler(handler, request)
    }

    private suspend fun invokeManagedHandler(handler: ManagedReverseRpcHandler, request: JsonRpcRequest) {
        val responder = ReverseRpcResponder(
            requestId = request.id,
            sendResponse = ::sendReverseResponse,
            isPeerClosed = { closed.load() },
            closePeerImmediately = ::closeImmediately,
        )
        try {
            handler(request, responder)
        } catch (error: BothyRpcException) {
            if (!responder.isSettled) runCatching { responder.respondError(error.code, error.message, error.data) }
        } catch (error: Throwable) {
            if (!responder.isSettled) {
                runCatching { responder.respondError(JsonRpcErrorCodes.INTERNAL_ERROR, error.toString()) }
            }
        }
    }

    private suspend fun invokeSimpleHandler(handler: ReverseRpcHandler, request: JsonRpcRequest) {
        val response = try {
            val result = handler(request)
            if (closed.load()) return
            JsonRpcResponse(id = request.id, result = result ?: JsonObject(emptyMap()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: BothyRpcException) {
            JsonRpcResponse(id = request.id, error = error.toError())
        } catch (error: JsonRpcException) {
            JsonRpcResponse(id = request.id, error = error.toError())
        } catch (error: Throwable) {
            JsonRpcResponse(id = request.id, error = JsonRpcError(JsonRpcErrorCodes.INTERNAL_ERROR, error.toString()))
        }
        if (!closed.load()) {
            val outcome = sendReverseResponse(response)
            if (outcome.timedOut) closeImmediately()
        }
    }

    private suspend fun sendReverseResponse(response: JsonRpcResponse): ReverseSendOutcome {
        if (closed.load()) {
            return ReverseSendOutcome.rejected(
                BothyRpcException(
                    JsonRpcErrorCodes.CONNECTION_CLOSED,
                    "RPC connection is closed.",
                    origin = JsonRpcErrorOrigin.TRANSPORT,
                ),
            )
        }
        return transmitReverseMessage(response)
    }

    private suspend fun transmitReverseMessage(response: JsonRpcResponse): ReverseSendOutcome = try {
        withTimeout(defaultTimeoutMs.coerceAtLeast(1L)) { transport.send(response) }
        ReverseSendOutcome.SENT
    } catch (timeout: TimeoutCancellationException) {
        val wrapped = BothyRpcException(
            JsonRpcErrorCodes.INTERNAL_ERROR,
            "Timed out sending reverse RPC response.",
            origin = JsonRpcErrorOrigin.TIMEOUT,
            cause = timeout,
        )
        onError?.invoke(wrapped)
        ReverseSendOutcome.timedOut(wrapped)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        onError?.invoke(error)
        ReverseSendOutcome.rejected(
            BothyRpcException(
                JsonRpcErrorCodes.CONNECTION_CLOSED,
                "Failed to send reverse RPC response: ${error.message}",
                origin = JsonRpcErrorOrigin.TRANSPORT,
                cause = error,
            ),
        )
    }

    private fun failPendingAndClose(cause: Throwable?) {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        val error = BothyRpcException(
            code = JsonRpcErrorCodes.CONNECTION_CLOSED,
            message = if (cause == null) "Connection closed." else "Connection closed: ${cause.message ?: cause}",
            origin = JsonRpcErrorOrigin.TRANSPORT,
            cause = cause,
        )
        pending.drain().values.forEach { deferred ->
            if (!deferred.isCompleted) deferred.completeExceptionally(error)
        }
        onClosed?.invoke()
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 20_000L
        const val DEFAULT_TRANSPORT_CLOSE_TIMEOUT_MS: Long = 250L
    }
}
