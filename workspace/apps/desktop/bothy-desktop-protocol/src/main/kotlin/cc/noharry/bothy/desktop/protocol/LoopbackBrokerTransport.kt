package cc.noharry.bothy.desktop.protocol

import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Authenticated `127.0.0.1` NDJSON [MessageChannel] broker transport (fallback when Unix sockets are unavailable). */
object LoopbackBrokerTransport {
    private const val AUTH_PREFIX = "BOTHY_BROKER_AUTH "

    data class ListenerHandle(val port: Int, val token: String, private val closer: AutoCloseable) : AutoCloseable {
        override fun close() = closer.close()
    }

    fun generateToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.let { HexFormat.of().formatHex(it) }

    fun listen(token: String = generateToken(), onClientConnected: (MessageChannel) -> Unit): ListenerHandle {
        val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)) }
        val closed = AtomicBoolean(false)
        val expected = token.toByteArray(StandardCharsets.UTF_8)
        thread(isDaemon = true, name = "broker-loopback-accept") {
            try {
                while (!closed.get() && !server.isClosed) {
                    val socket = server.accept()
                    thread(isDaemon = true, name = "broker-loopback-auth") { authAndDispatch(socket, expected, onClientConnected) }
                }
            } catch (_: IOException) {
                // Expected when the loopback server socket closes during shutdown.
            }
        }
        return ListenerHandle(server.localPort, token) { if (closed.compareAndSet(false, true)) runCatching { server.close() } }
    }

    fun connect(port: Int, token: String, connectTimeoutMs: Int = 2_000): MessageChannel {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), connectTimeoutMs)
            socket.soTimeout = 3_000
            socket.getOutputStream().apply { write("$AUTH_PREFIX$token\n".toByteArray(StandardCharsets.UTF_8)); flush() }
            if (readLineAscii(socket) != "OK") throw IOException("Broker loopback authentication rejected.")
            socket.soTimeout = 0
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        return StreamMessageChannel(socket.getInputStream(), socket.getOutputStream(), onCloseExtra = { runCatching { socket.close() } }, name = "loopback-client")
    }

    private fun authAndDispatch(socket: Socket, expected: ByteArray, onClientConnected: (MessageChannel) -> Unit) {
        try {
            socket.soTimeout = 3_000
            val line = readLineAscii(socket)
            val supplied = line?.takeIf { it.startsWith(AUTH_PREFIX) }?.removePrefix(AUTH_PREFIX)?.toByteArray(StandardCharsets.UTF_8)
            if (supplied == null || !MessageDigest.isEqual(expected, supplied)) {
                runCatching { socket.close() }
                return
            }
            socket.getOutputStream().apply { write("OK\n".toByteArray(StandardCharsets.UTF_8)); flush() }
            socket.soTimeout = 0
            onClientConnected(StreamMessageChannel(socket.getInputStream(), socket.getOutputStream(), onCloseExtra = { runCatching { socket.close() } }, name = "loopback-conn"))
        } catch (_: Exception) {
            runCatching { socket.close() }
        }
    }

    private fun readLineAscii(socket: Socket): String? {
        val input = socket.getInputStream()
        val buf = StringBuilder(96)
        while (buf.length < 256) {
            val b = input.read()
            if (b < 0) return if (buf.isEmpty()) null else buf.toString()
            if (b == '\n'.code) return buf.toString().trimEnd('\r')
            buf.append(b.toChar())
        }
        return null
    }
}
