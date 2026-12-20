package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Distinguishes explicit remote JSON-RPC rejections from local client/transport failures. */
enum class JsonRpcErrorOrigin {
    /** Explicit JSON-RPC error response received from the remote peer. */
    REMOTE,

    /** Local encoding or parameter validation error before any frame was transmitted. */
    LOCAL_VALIDATION,

    /** Local timeout while sending or awaiting the remote peer's response (outcome uncertain). */
    TIMEOUT,

    /** Local transport or connection failure (outcome uncertain if the request may have been sent). */
    TRANSPORT,
}

/**
 * Protocol or transport exception raised by [BothyRpcPeer] and [BothyClient],
 * preserving [origin] so callers can distinguish definitive remote rejections from
 * uncertain timeouts or transport drops.
 */
class BothyRpcException(
    val code: Int,
    override val message: String,
    val data: JsonElement? = null,
    val origin: JsonRpcErrorOrigin = JsonRpcErrorOrigin.REMOTE,
    override val cause: Throwable? = null,
) : Exception(message, cause) {
    /** True when the server explicitly returned a JSON-RPC error response. */
    val isRemoteRejection: Boolean get() = origin == JsonRpcErrorOrigin.REMOTE

    /** True when delivery or application status is unknown (timeout or transport error). */
    val isUncertainDelivery: Boolean
        get() = origin == JsonRpcErrorOrigin.TIMEOUT || origin == JsonRpcErrorOrigin.TRANSPORT

    fun toError(): JsonRpcError = JsonRpcError(code = code, message = message, data = data)

    override fun toString(): String = "BothyRpcException($code, $origin): $message"
}

/** Collision-free map key distinguishing numeric and string JSON-RPC IDs (`1` vs `"1"`). */
fun jsonRpcIdKey(id: JsonPrimitive): String =
    if (id.isString) "s:${id.content}" else "n:${id.longOrNull ?: id.content}"
