package cc.noharry.bothy.client.transport

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

actual class TcpLineTransport actual constructor(
    private val host: String,
    private val port: Int,
    private val connectTimeoutMs: Long,
) : BothyTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val writeMutex = Mutex()
    private val incomingChannel = Channel<JsonRpcMessage>(capacity = INCOMING_BUFFER_CAPACITY)
    private val stateFlow = MutableStateFlow(ConnectionState.DISCONNECTED)

    private var socket: Socket? = null
    private var readerJob: Job? = null

    override val incoming: Flow<JsonRpcMessage> = incomingChannel.receiveAsFlow()
    override val connectionState: StateFlow<ConnectionState> = stateFlow.asStateFlow()

    override suspend fun connect() {
        lifecycleMutex.withLock {
            if (stateFlow.value == ConnectionState.CONNECTED) return
            if (stateFlow.value == ConnectionState.CLOSED || stateFlow.value == ConnectionState.CLOSING) {
                throw TransportException("TCP transport is already closed.")
            }
            stateFlow.value = ConnectionState.CONNECTING
            try {
                val opened = openSocket()
                socket = opened
                stateFlow.value = ConnectionState.CONNECTED
                readerJob = scope.launch { readLoop(opened) }
            } catch (cancelled: CancellationException) {
                stateFlow.value = ConnectionState.CLOSED
                throw cancelled
            } catch (error: Throwable) {
                stateFlow.value = ConnectionState.ERROR
                throw TransportException("Failed to connect to TCP server $host:$port", error)
            }
        }
    }

    override suspend fun send(message: JsonRpcMessage) {
        if (stateFlow.value != ConnectionState.CONNECTED) {
            throw TransportException("TCP transport is not connected (state=${stateFlow.value}).")
        }
        val sanitized = JsonRpcCodec.encode(message).replace('\r', ' ').replace('\n', ' ')
        val bytes = "$sanitized\n".toByteArray(StandardCharsets.UTF_8)
        writeMutex.withLock {
            val active = socket ?: throw TransportException("TCP transport is closed.")
            try {
                withContext(Dispatchers.IO) {
                    val out = active.getOutputStream()
                    out.write(bytes)
                    out.flush()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                scope.launch { disconnect() }
                throw TransportException("TCP write failed: ${error.message}", error)
            }
        }
    }

    override suspend fun disconnect() {
        lifecycleMutex.withLock {
            if (stateFlow.value == ConnectionState.CLOSED) return
            stateFlow.value = ConnectionState.CLOSING
            val job = readerJob.also { readerJob = null }
            val active = socket.also { socket = null }
            runCatching { active?.close() }
            job?.cancel()
            incomingChannel.close()
            stateFlow.value = ConnectionState.CLOSED
            scope.cancel()
        }
    }

    private suspend fun openSocket(): Socket = withContext(Dispatchers.IO) {
        val candidate = Socket()
        try {
            candidate.tcpNoDelay = true
            candidate.connect(InetSocketAddress(host, port), connectTimeoutMs.coerceAtLeast(1L).toInt())
            candidate
        } catch (error: Throwable) {
            runCatching { candidate.close() }
            throw error
        }
    }

    private suspend fun readLoop(active: Socket) {
        try {
            val stream = BufferedInputStream(active.getInputStream())
            while (stateFlow.value == ConnectionState.CONNECTED) {
                val line = readBoundedLine(stream) ?: break
                emitDecodedLine(line)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Peer closed or I/O failed; finally transitions state to CLOSED.
        } finally {
            runCatching { active.close() }
            incomingChannel.close()
            if (stateFlow.value != ConnectionState.CLOSED) {
                stateFlow.value = ConnectionState.CLOSED
            }
        }
    }

    private fun readBoundedLine(stream: InputStream): String? {
        val buf = ByteArrayOutputStream(INITIAL_LINE_CAPACITY)
        var sawAny = false
        while (true) {
            val byteRead = stream.read()
            if (byteRead < 0) return if (!sawAny) null else buf.toString(StandardCharsets.UTF_8.name())
            sawAny = true
            if (byteRead == '\n'.code) {
                return buf.toString(StandardCharsets.UTF_8.name()).trimEnd('\r')
            }
            if (buf.size() >= MAX_FRAME_BYTES) {
                throw IOException("JSON-RPC frame exceeded maxFrameBytes=$MAX_FRAME_BYTES")
            }
            buf.write(byteRead)
        }
    }

    private suspend fun emitDecodedLine(line: String) {
        if (line.isBlank()) return
        val decoded = try {
            JsonRpcCodec.decode(line)
        } catch (_: JsonRpcException) {
            // Drop malformed JSON-RPC frame at the TCP socket boundary without breaking the link.
            return
        }
        incomingChannel.send(decoded)
    }

    private companion object {
        const val INCOMING_BUFFER_CAPACITY = 256
        const val INITIAL_LINE_CAPACITY = 256
        const val MAX_FRAME_BYTES = 8 * 1024 * 1024
    }
}
