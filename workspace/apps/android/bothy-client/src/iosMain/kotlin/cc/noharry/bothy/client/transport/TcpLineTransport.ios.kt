@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.transport

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import kotlin.concurrent.atomics.AtomicInt
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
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
import platform.posix.AF_UNSPEC
import platform.posix.EINPROGRESS
import platform.posix.F_GETFL
import platform.posix.F_SETFL
import platform.posix.IPPROTO_TCP
import platform.posix.O_NONBLOCK
import platform.posix.POLLOUT
import platform.posix.SHUT_RDWR
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_ERROR
import platform.posix.SO_NOSIGPIPE
import platform.posix.TCP_NODELAY
import platform.posix.addrinfo
import platform.posix.close as posixClose
import platform.posix.connect as posixConnect
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.getsockopt
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.recv
import platform.posix.send as posixSend
import platform.posix.setsockopt
import platform.posix.shutdown
import platform.posix.socket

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
    private val socketFd = AtomicInt(-1)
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
                val fd = withContext(Dispatchers.IO) { openPosixSocket(host, port, connectTimeoutMs) }
                socketFd.store(fd)
                stateFlow.value = ConnectionState.CONNECTED
                readerJob = scope.launch { readLoop(fd) }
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
        val bytes = "$sanitized\n".encodeToByteArray()
        writeMutex.withLock {
            val fd = socketFd.load()
            if (fd < 0) throw TransportException("TCP transport is closed.")
            try {
                withContext(Dispatchers.IO) { writeAll(fd, bytes) }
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
            closeFd()
            readerJob?.cancel()
            readerJob = null
            incomingChannel.close()
            stateFlow.value = ConnectionState.CLOSED
            scope.cancel()
        }
    }

    private fun closeFd() {
        val fd = socketFd.exchange(-1)
        if (fd >= 0) {
            shutdown(fd, SHUT_RDWR)
            posixClose(fd)
        }
    }

    private suspend fun readLoop(fd: Int) {
        val chunk = ByteArray(READ_CHUNK_BYTES)
        val pending = ByteArrayBuffer()
        try {
            while (stateFlow.value == ConnectionState.CONNECTED) {
                val count = chunk.usePinned { pinned ->
                    recv(fd, pinned.addressOf(0), chunk.size.convert(), 0).toInt()
                }
                if (count <= 0) break
                emitCompleteLines(chunk, count, pending)
            }
            if (pending.size > 0) {
                emitDecodedLine(pending.takeUtf8Line())
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // Socket closed or read error; finally closes descriptor and marks CLOSED.
        } finally {
            closeFd()
            incomingChannel.close()
            if (stateFlow.value != ConnectionState.CLOSED) {
                stateFlow.value = ConnectionState.CLOSED
            }
        }
    }

    private suspend fun emitCompleteLines(chunk: ByteArray, count: Int, pending: ByteArrayBuffer) {
        for (i in 0 until count) {
            val b = chunk[i]
            if (b == '\n'.code.toByte()) {
                emitDecodedLine(pending.takeUtf8Line())
            } else {
                if (pending.size >= MAX_FRAME_BYTES) {
                    throw TransportException("JSON-RPC frame exceeded maxFrameBytes=$MAX_FRAME_BYTES")
                }
                pending.append(b)
            }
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
        const val READ_CHUNK_BYTES = 4096
        const val MAX_FRAME_BYTES = 8 * 1024 * 1024
    }
}

private fun openPosixSocket(host: String, port: Int, timeoutMs: Long): Int = memScoped {
    val hints = alloc<addrinfo>().apply {
        ai_family = AF_UNSPEC
        ai_socktype = SOCK_STREAM
    }
    val resPtr = alloc<kotlinx.cinterop.CPointerVar<addrinfo>>()
    val status = getaddrinfo(host, port.toString(), hints.ptr, resPtr.ptr)
    if (status != 0) throw TransportException("getaddrinfo failed for $host:$port (code=$status)")
    try {
        var current = resPtr.value
        var lastErr = 0
        while (current != null) {
            val info = current.pointed
            val fd = tryConnectAddr(info, timeoutMs)
            if (fd >= 0) return fd
            lastErr = errno
            current = info.ai_next
        }
        throw TransportException("Unable to connect to $host:$port (errno=$lastErr)")
    } finally {
        freeaddrinfo(resPtr.value)
    }
}

private fun tryConnectAddr(info: addrinfo, timeoutMs: Long): Int {
    val fd = socket(info.ai_family, info.ai_socktype, info.ai_protocol)
    if (fd < 0) return -1
    configureSocketOptions(fd)
    val origFlags = fcntl(fd, F_GETFL, 0)
    fcntl(fd, F_SETFL, origFlags or O_NONBLOCK)
    val rc = posixConnect(fd, info.ai_addr, info.ai_addrlen)
    if (rc == 0) {
        fcntl(fd, F_SETFL, origFlags)
        return fd
    }
    if (errno != EINPROGRESS || !waitConnectWritable(fd, timeoutMs)) {
        posixClose(fd)
        return -1
    }
    fcntl(fd, F_SETFL, origFlags)
    return fd
}

private fun configureSocketOptions(fd: Int) = memScoped {
    val one = alloc<IntVar>().apply { value = 1 }
    val len = sizeOf<IntVar>().convert<platform.posix.socklen_t>()
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, one.ptr, len)
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, one.ptr, len)
}

private fun waitConnectWritable(fd: Int, timeoutMs: Long): Boolean = memScoped {
    val pfd = alloc<pollfd>().apply {
        this.fd = fd
        events = POLLOUT.toShort()
    }
    val ready = poll(pfd.ptr, 1u, timeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt())
    if (ready <= 0) return false
    val soError = alloc<IntVar>()
    val len = alloc<UIntVar>().apply { value = sizeOf<IntVar>().convert() }
    val optRc = getsockopt(fd, SOL_SOCKET, SO_ERROR, soError.ptr, len.ptr)
    optRc == 0 && soError.value == 0
}

private fun writeAll(fd: Int, bytes: ByteArray) {
    var offset = 0
    bytes.usePinned { pinned ->
        while (offset < bytes.size) {
            val sent = posixSend(fd, pinned.addressOf(offset), (bytes.size - offset).convert(), 0).toInt()
            if (sent <= 0) throw TransportException("Socket send failed (errno=$errno)")
            offset += sent
        }
    }
}

private class ByteArrayBuffer {
    private var data = ByteArray(256)
    var size: Int = 0
        private set

    fun append(value: Byte) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = value
    }

    fun takeUtf8Line(): String {
        var end = size
        if (end > 0 && data[end - 1] == '\r'.code.toByte()) end--
        val text = data.decodeToString(0, end)
        size = 0
        return text
    }
}
