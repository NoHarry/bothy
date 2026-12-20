package cc.noharry.bothy.client.transport

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Default loopback host for remote/debug TCP JSON-RPC server connections. */
const val DEFAULT_TCP_HOST: String = "127.0.0.1"

/** Default port for remote/debug TCP JSON-RPC server connections. */
const val DEFAULT_TCP_PORT: Int = 8792

/** Lifecycle state of a [BothyTransport] link. */
enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    CLOSING,
    CLOSED,
    ERROR,
}

/** Raised when connecting, sending, or receiving a JSON-RPC message fails. */
class TransportException(
    override val message: String,
    override val cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Bidirectional `JsonRpcMessage`-native transport between `:bothy-client` and an embedded or
 * remote Bothy app server.
 *
 * In-process transports pass [JsonRpcMessage] objects directly over SDK
 * [MessageChannel][cc.noharry.agent.appserver.protocol.transport.MessageChannel] with zero
 * JSON string roundtrips; byte/line transports ([TcpLineTransport]) encode/decode lines strictly
 * at the socket boundary.
 */
interface BothyTransport {
    /** Strict single-consumer ordered stream of inbound [JsonRpcMessage] values. */
    val incoming: Flow<JsonRpcMessage>

    /** Observable lifecycle state of this transport. */
    val connectionState: StateFlow<ConnectionState>

    /** True once this transport has transitioned to [ConnectionState.CLOSED] or [ConnectionState.ERROR]. */
    val isClosed: Boolean
        get() = connectionState.value == ConnectionState.CLOSED ||
            connectionState.value == ConnectionState.ERROR

    /** Establishes the underlying connection (idempotent when already connected). */
    suspend fun connect()

    /** Sends one structured [JsonRpcMessage] to the peer. */
    suspend fun send(message: JsonRpcMessage)

    /** Closes the transport and releases underlying resources (idempotent). */
    suspend fun disconnect()

    /** Alias for [disconnect] matching resource-closing conventions. */
    suspend fun close() = disconnect()
}
