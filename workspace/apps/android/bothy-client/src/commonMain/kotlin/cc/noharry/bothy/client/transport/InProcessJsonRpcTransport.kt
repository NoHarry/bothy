package cc.noharry.bothy.client.transport

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Callback-driven in-process session adapter for bridges such as iOS host bridges. */
interface CallbackTransportSession {
    /** Sends one JSON-RPC line frame; returns null on success or an error description on failure. */
    fun sendFrame(frame: String): String?

    /** Closes the underlying callback bridge session. */
    fun close()
}

/**
 * Zero-socket, zero-MethodChannel in-process [BothyTransport] bridging directly to a KMP
 * [MessageChannel] (passing [JsonRpcMessage] objects directly with zero JSON string roundtrips)
 * or a callback-based host bridge backed by a strict single-consumer ordered FIFO [Channel].
 */
class InProcessJsonRpcTransport private constructor(
    private val channelOpener: (suspend () -> MessageChannel)?,
    private val callbackOpener: (suspend (onFrame: (String) -> Unit, onClosed: (String?) -> Unit) -> CallbackTransportSession)?,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : BothyTransport {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lifecycleMutex = Mutex()
    private val writeMutex = Mutex()
    private val messageChannel = Channel<JsonRpcMessage>(
        capacity = if (callbackOpener != null) Channel.UNLIMITED else INCOMING_BUFFER_CAPACITY,
    )
    private val stateFlow = MutableStateFlow(ConnectionState.DISCONNECTED)

    private var activeChannel: MessageChannel? = null
    private var activeCallbackSession: CallbackTransportSession? = null
    private var readerJob: Job? = null

    override val incoming: Flow<JsonRpcMessage> = messageChannel.receiveAsFlow()
    override val connectionState: StateFlow<ConnectionState> = stateFlow.asStateFlow()

    override suspend fun connect() {
        lifecycleMutex.withLock {
            when (stateFlow.value) {
                ConnectionState.CONNECTED -> return
                ConnectionState.CLOSED, ConnectionState.CLOSING ->
                    throw TransportException("InProcessJsonRpcTransport is already closed.")
                else -> Unit
            }
            stateFlow.value = ConnectionState.CONNECTING
            try {
                openUnderlying()
                stateFlow.value = ConnectionState.CONNECTED
            } catch (cancelled: CancellationException) {
                stateFlow.value = ConnectionState.CLOSED
                messageChannel.close()
                throw cancelled
            } catch (error: Throwable) {
                stateFlow.value = ConnectionState.ERROR
                messageChannel.close()
                throw TransportException("Failed to open in-process transport: ${error.message}", error)
            }
        }
    }

    override suspend fun send(message: JsonRpcMessage) {
        if (stateFlow.value != ConnectionState.CONNECTED) {
            throw TransportException("InProcessJsonRpcTransport is not connected (state=${stateFlow.value}).")
        }
        writeMutex.withLock {
            val channel = activeChannel
            if (channel != null) {
                sendToChannel(channel, message)
                return
            }
            sendToCallbackSession(JsonRpcCodec.encode(message))
        }
    }

    override suspend fun disconnect() {
        lifecycleMutex.withLock {
            if (stateFlow.value == ConnectionState.CLOSED) return
            stateFlow.value = ConnectionState.CLOSING
            val job = readerJob.also { readerJob = null }
            val channel = activeChannel.also { activeChannel = null }
            val session = activeCallbackSession.also { activeCallbackSession = null }
            job?.cancel()
            runCatching { channel?.close() }
            runCatching { session?.close() }
            messageChannel.close()
            stateFlow.value = ConnectionState.CLOSED
            scope.cancel()
        }
    }

    private suspend fun openUnderlying() {
        val chOpener = channelOpener
        if (chOpener != null) {
            val channel = chOpener()
            activeChannel = channel
            readerJob = scope.launch { pumpChannelIncoming(channel) }
            return
        }
        val cbOpener = requireNotNull(callbackOpener) { "No opener configured." }
        activeCallbackSession = cbOpener(
            { frame -> onCallbackFrame(frame) },
            { _ -> scope.launch { disconnect() } },
        )
    }

    private suspend fun sendToChannel(channel: MessageChannel, message: JsonRpcMessage) {
        try {
            channel.send(message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            scope.launch { disconnect() }
            throw TransportException("In-process channel send failed: ${error.message}", error)
        }
    }

    private fun sendToCallbackSession(frame: String) {
        val session = activeCallbackSession
            ?: throw TransportException("In-process callback session is not active.")
        val failure = session.sendFrame(frame)
        if (failure != null) {
            if (isTerminalCallbackFailure(failure)) scope.launch { disconnect() }
            throw TransportException("In-process callback send failed: $failure")
        }
    }

    private suspend fun pumpChannelIncoming(channel: MessageChannel) {
        try {
            while (stateFlow.value == ConnectionState.CONNECTED || stateFlow.value == ConnectionState.CONNECTING) {
                val message = channel.receiveMessage() ?: break
                messageChannel.send(message)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Channel terminated or failed; finally closes messageChannel and marks CLOSED.
        } finally {
            messageChannel.close()
            if (stateFlow.value != ConnectionState.CLOSED) {
                stateFlow.value = ConnectionState.CLOSED
            }
        }
    }

    /** Decodes callback frames at the boundary and enqueues synchronously in strict FIFO order. */
    private fun onCallbackFrame(frame: String) {
        if (frame.isBlank() || isClosed) return
        val decoded = try {
            JsonRpcCodec.decode(frame)
        } catch (_: JsonRpcException) {
            // Drop malformed JSON frames at the callback boundary without disrupting FIFO delivery.
            return
        }
        messageChannel.trySend(decoded)
    }

    private fun isTerminalCallbackFailure(reason: String): Boolean =
        reason != "error:outbound_buffer_full" && reason != "error:empty_frame"

    companion object {
        private const val INCOMING_BUFFER_CAPACITY = 256

        /** Wraps an already-opened [MessageChannel] for zero-serialization in-process RPC. */
        fun fromMessageChannel(
            channel: MessageChannel,
            dispatcher: CoroutineDispatcher = Dispatchers.Default,
        ): InProcessJsonRpcTransport = InProcessJsonRpcTransport(
            channelOpener = { channel },
            callbackOpener = null,
            dispatcher = dispatcher,
        )

        /** Wraps a lazy [MessageChannel] factory opened on [connect] for zero-serialization RPC. */
        fun fromChannelFactory(
            dispatcher: CoroutineDispatcher = Dispatchers.Default,
            factory: suspend () -> MessageChannel,
        ): InProcessJsonRpcTransport = InProcessJsonRpcTransport(
            channelOpener = factory,
            callbackOpener = null,
            dispatcher = dispatcher,
        )

        /** Wraps a callback-driven in-process host bridge with strict FIFO message ordering. */
        fun fromCallbacks(
            dispatcher: CoroutineDispatcher = Dispatchers.Default,
            opener: suspend (onFrame: (String) -> Unit, onClosed: (String?) -> Unit) -> CallbackTransportSession,
        ): InProcessJsonRpcTransport = InProcessJsonRpcTransport(
            channelOpener = null,
            callbackOpener = opener,
            dispatcher = dispatcher,
        )
    }
}

/** Adapts any [BothyTransport] into an `agent-app-protocol` [MessageChannel] with zero serialization. */
@OptIn(ExperimentalAtomicApi::class)
fun BothyTransport.asMessageChannel(scope: CoroutineScope): MessageChannel =
    TransportMessageChannelAdapter(this, scope)

@OptIn(ExperimentalAtomicApi::class)
private class TransportMessageChannelAdapter(
    private val transport: BothyTransport,
    private val scope: CoroutineScope,
) : MessageChannel {
    private val incomingChannel = Channel<JsonRpcMessage>(Channel.BUFFERED)
    private val closed = AtomicBoolean(false)
    private val pumpJob: Job = scope.launch {
        try {
            transport.incoming.collect { message -> incomingChannel.send(message) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            incomingChannel.close(error)
        } finally {
            incomingChannel.close()
        }
    }

    override val incoming: ReceiveChannel<JsonRpcMessage> = incomingChannel

    override suspend fun send(message: JsonRpcMessage) {
        transport.send(message)
    }

    override fun close() = close(null)

    override fun close(cause: Throwable?) {
        if (!closed.compareAndSet(expectedValue = false, newValue = true)) return
        pumpJob.cancel()
        incomingChannel.close(cause)
        scope.launch { runCatching { transport.disconnect() } }
    }
}
