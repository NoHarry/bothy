package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcError
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class ReverseSendOutcome(
    val error: BothyRpcException? = null,
    val timedOut: Boolean = false,
) {
    companion object {
        val SENT = ReverseSendOutcome()
        fun rejected(error: BothyRpcException) = ReverseSendOutcome(error = error, timedOut = false)
        fun timedOut(error: BothyRpcException) = ReverseSendOutcome(error = error, timedOut = true)
    }
}

/**
 * Explicit settlement handle for a server-initiated reverse JSON-RPC request.
 *
 * A definitive non-timeout transport send rejection leaves [isSettled] `false` (unless the peer
 * closed), permitting bounded retry or fallback settlement. A send timeout leaves delivery
 * uncertain, so the responder permanently marks itself [isCompromised] and immediately closes
 * the peer to guarantee two conflicting wire responses can never be sent for the same request ID.
 */
class ReverseRpcResponder internal constructor(
    val requestId: JsonPrimitive,
    private val sendResponse: suspend (JsonRpcResponse) -> ReverseSendOutcome,
    private val isPeerClosed: () -> Boolean,
    private val closePeerImmediately: () -> Unit,
) {
    private val mutex = Mutex()
    private var settled: Boolean = false
    private var settledByError: Boolean = false
    private var compromised: Boolean = false
    private var sending: Boolean = false

    /** True once a response was delivered, send timed out (compromised), or the peer closed. */
    val isSettled: Boolean get() = settled || compromised || isPeerClosed()

    /** True after a reverse send timed out with an in-flight frame that may still complete. */
    val isCompromised: Boolean get() = compromised

    /** True while a wire response delivery is currently in flight. */
    val isSending: Boolean get() = sending

    /** Delivers a JSON-RPC result response for this reverse request. */
    suspend fun respondResult(result: JsonElement? = JsonObject(emptyMap())) {
        deliver(JsonRpcResponse(id = requestId, result = result ?: JsonObject(emptyMap())))
    }

    /** Delivers a JSON-RPC error response for this reverse request. */
    suspend fun respondError(code: Int, message: String, data: JsonElement? = null) {
        deliver(
            JsonRpcResponse(
                id = requestId,
                error = JsonRpcError(code = code, message = message, data = data),
            ),
        )
    }

    private suspend fun deliver(response: JsonRpcResponse) = mutex.withLock {
        val isError = response.error != null
        if (checkTerminalState(isError)) return@withLock
        sending = true
        try {
            val outcome = sendResponse(response)
            handleSendOutcome(outcome, isError)
        } finally {
            sending = false
        }
    }

    private fun checkTerminalState(isError: Boolean): Boolean {
        if (compromised) {
            if (isError) return true
            throw BothyRpcException(
                code = JsonRpcErrorCodes.CONNECTION_CLOSED,
                message = "Reverse RPC send timed out; connection closed to prevent duplicate responses.",
                origin = JsonRpcErrorOrigin.TIMEOUT,
            )
        }
        if (settled) {
            if (settledByError && !isError) {
                throw BothyRpcException(
                    code = JsonRpcErrorCodes.REJECTED,
                    message = "Reverse RPC already settled with an error response.",
                )
            }
            return true
        }
        if (isPeerClosed()) {
            settled = true
            settledByError = true
            if (isError) return true
            throw BothyRpcException(
                code = JsonRpcErrorCodes.CONNECTION_CLOSED,
                message = "RPC connection closed before reverse response could be sent.",
                origin = JsonRpcErrorOrigin.TRANSPORT,
            )
        }
        return false
    }

    private fun handleSendOutcome(outcome: ReverseSendOutcome, isError: Boolean) {
        val error = outcome.error
        if (error == null) {
            settled = true
            settledByError = isError
            return
        }
        if (outcome.timedOut) {
            compromised = true
            closePeerImmediately()
            throw error
        }
        if (isPeerClosed()) {
            settled = true
            settledByError = true
            if (isError) return
        }
        throw error
    }
}
