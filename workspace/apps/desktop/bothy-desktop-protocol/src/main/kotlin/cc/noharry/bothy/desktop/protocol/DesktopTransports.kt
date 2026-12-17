package cc.noharry.bothy.desktop.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcMessage
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import cc.noharry.bothy.desktop.process.ProcessTreeKiller
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Bounded NDJSON [MessageChannel] over any JVM byte stream (stdio, Unix socket, or TCP loopback). */
class StreamMessageChannel(
    private val input: InputStream,
    private val output: OutputStream,
    private val maxFrameBytes: Int = 8 * 1024 * 1024,
    private val onCloseExtra: () -> Unit = {},
    name: String = "rpc-stream",
) : MessageChannel {
    private val incomingChannel = Channel<JsonRpcMessage>(256)
    override val incoming: ReceiveChannel<JsonRpcMessage> = incomingChannel
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val closed = AtomicBoolean(false)

    init { scope.launch { readLoop() } }

    private suspend fun readLoop() {
        val buffered = BufferedInputStream(input)
        try {
            while (!closed.get()) {
                val line = readBoundedLine(buffered, maxFrameBytes) ?: break
                if (line.isNotBlank()) incomingChannel.send(JsonRpcCodec.decode(line))
            }
        } catch (_: Throwable) {
            // Stream closed or frame decode aborted; finally closes incomingChannel.
        } finally { incomingChannel.close() }
    }

    override suspend fun send(message: JsonRpcMessage) = writeMutex.withLock {
        if (closed.get()) throw IOException("MessageChannel is closed")
        val bytes = (JsonRpcCodec.encode(message) + "\n").toByteArray(StandardCharsets.UTF_8)
        withContext(Dispatchers.IO) { output.write(bytes); output.flush() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        incomingChannel.close(); scope.cancel()
        runCatching { onCloseExtra() }; runCatching { output.close() }; runCatching { input.close() }
    }

    private fun readBoundedLine(stream: InputStream, limit: Int): String? {
        val buf = ByteArrayOutputStream(256)
        var sawAny = false
        while (true) {
            val b = stream.read()
            if (b < 0) return if (!sawAny) null else buf.toString(StandardCharsets.UTF_8)
            sawAny = true
            if (b == '\n'.code) return buf.toString(StandardCharsets.UTF_8).trimEnd('\r')
            if (buf.size() >= limit) throw IOException("JSON-RPC frame exceeded maxFrameBytes=$limit")
            buf.write(b)
        }
    }
}

/** Thin JVM transport factories for Unix Domain Sockets, stdio subprocesses, and in-process channels. */
object DesktopTransports {
    private const val MAX_SUN_PATH_BYTES = 103
    private val OWNER_RW = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)

    fun inProcessPair(capacity: Int = 256): Pair<MessageChannel, MessageChannel> = InProcessChannels.pair(capacity)

    fun spawnStdio(command: List<String>, extraEnv: Map<String, String> = emptyMap()): MessageChannel {
        require(command.isNotEmpty()) { "Stdio server command must not be empty." }
        val pb = ProcessBuilder(command).apply { environment().putAll(extraEnv); redirectError(ProcessBuilder.Redirect.DISCARD) }
        val proc = ProcessTreeKiller.start(pb)
        return StreamMessageChannel(proc.inputStream, proc.outputStream, onCloseExtra = { ProcessTreeKiller.killTree(proc) }, name = "stdio")
    }

    fun connectUnixSocket(socketPath: Path): MessageChannel {
        val abs = validateSocketPath(socketPath)
        val ch = SocketChannel.open(StandardProtocolFamily.UNIX)
        try { ch.connect(UnixDomainSocketAddress.of(abs)) } catch (t: Throwable) { runCatching { ch.close() }; throw t }
        return StreamMessageChannel(SocketIn(ch), SocketOut(ch), onCloseExtra = { runCatching { ch.close() } }, name = "uds-client")
    }

    fun listenUnixSocket(socketPath: Path, onClientConnected: (MessageChannel) -> Unit): AutoCloseable {
        val abs = validateSocketPath(socketPath)
        Files.createDirectories(abs.parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        removeStaleSocket(abs)
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            server.bind(UnixDomainSocketAddress.of(abs))
            runCatching { Files.setPosixFilePermissions(abs, OWNER_RW) }
        } catch (t: Throwable) {
            runCatching { server.close() }; runCatching { Files.deleteIfExists(abs) }; throw t
        }
        val closed = AtomicBoolean(false)
        thread(isDaemon = true, name = "uds-accept") {
            try {
                while (!closed.get() && server.isOpen) {
                    val c = server.accept()
                    onClientConnected(StreamMessageChannel(SocketIn(c), SocketOut(c), onCloseExtra = { runCatching { c.close() } }, name = "uds-conn"))
                }
            } catch (_: IOException) {
                // Expected when the listener socket closes during shutdown.
            }
        }
        return AutoCloseable { if (closed.compareAndSet(false, true)) { runCatching { server.close() }; runCatching { Files.deleteIfExists(abs) } } }
    }

    private fun validateSocketPath(socketPath: Path): Path = socketPath.toAbsolutePath().normalize().also { abs ->
        val bytes = abs.toString().toByteArray(StandardCharsets.UTF_8).size
        require(bytes <= MAX_SUN_PATH_BYTES) { "Unix socket path exceeds sun_path limit ($bytes > $MAX_SUN_PATH_BYTES): $abs" }
    }

    private fun removeStaleSocket(abs: Path) {
        if (!Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) return
        val mode = (Files.readAttributes(abs, "unix:mode", LinkOption.NOFOLLOW_LINKS)["mode"] as? Int) ?: 0
        require(mode and 0xf000 == 0xc000) { "Refusing to overwrite non-socket path: $abs" }
        SocketChannel.open(StandardProtocolFamily.UNIX).use { probe ->
            try {
                probe.configureBlocking(false); probe.connect(UnixDomainSocketAddress.of(abs))
                throw IllegalStateException("Active server already listening on $abs")
            } catch (_: ConnectException) { Files.deleteIfExists(abs) }
        }
    }

    private class SocketIn(private val ch: SocketChannel) : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) <= 0) -1 else it[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else ch.read(ByteBuffer.wrap(b, off, len))
    }

    private class SocketOut(private val ch: SocketChannel) : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            val buf = ByteBuffer.wrap(b, off, len)
            while (buf.hasRemaining()) if (ch.write(buf) < 0) throw IOException("SocketChannel closed")
        }
    }
}
