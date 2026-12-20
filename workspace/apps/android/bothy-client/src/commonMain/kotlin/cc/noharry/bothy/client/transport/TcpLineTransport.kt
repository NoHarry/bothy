package cc.noharry.bothy.client.transport

/**
 * Newline-delimited UTF-8 JSON-RPC 2.0 transport over a TCP socket.
 *
 * Used for connecting to a remote `bothy-desktop-server` or local debug server on Android, JVM, and iOS.
 */
expect class TcpLineTransport(
    host: String = DEFAULT_TCP_HOST,
    port: Int = DEFAULT_TCP_PORT,
    connectTimeoutMs: Long = 10_000L,
) : BothyTransport
