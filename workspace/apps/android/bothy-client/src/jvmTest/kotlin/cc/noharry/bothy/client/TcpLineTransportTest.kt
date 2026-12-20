package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.bothy.client.protocol.BothyClient
import cc.noharry.bothy.client.transport.ConnectionState
import cc.noharry.bothy.client.transport.TcpLineTransport
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class TcpLineTransportTest {
    @Test
    fun connectsOverLoopbackTcpAndRoundTripsJsonRpc() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true, name = "tcp-test-server") {
                server.accept().use { clientSocket ->
                    val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8))
                    val line = reader.readLine() ?: return@use
                    val req = JsonRpcCodec.decode(line) as JsonRpcRequest
                    val reply = JsonRpcCodec.encode(
                        JsonRpcResponse(id = req.id, result = sampleConfigSnapshot(model = "tcp-model")),
                    )
                    clientSocket.getOutputStream().write("$reply\n".toByteArray(StandardCharsets.UTF_8))
                    clientSocket.getOutputStream().flush()
                }
            }
            val transport = TcpLineTransport(host = "127.0.0.1", port = server.localPort, connectTimeoutMs = 5_000L)
            transport.connect()
            assertEquals(ConnectionState.CONNECTED, transport.connectionState.value)
            val client = BothyClient(transport = transport)
            val config = client.getConfig()
            assertEquals("tcp-model", config.model)
            client.close()
            assertEquals(ConnectionState.CLOSED, transport.connectionState.value)
            worker.join(3_000L)
        }
    }
}
