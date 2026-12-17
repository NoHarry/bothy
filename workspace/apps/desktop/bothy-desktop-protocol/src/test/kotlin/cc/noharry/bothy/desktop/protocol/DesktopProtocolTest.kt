@file:OptIn(cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class)

package cc.noharry.bothy.desktop.protocol

import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopProtocolTest {
    @Test
    fun loopbackBrokerTransportAuthenticatesAndExchangesFrames() = runBlocking {
        val accepted = CompletableDeferred<MessageChannel>()
        val listener = LoopbackBrokerTransport.listen { ch -> accepted.complete(ch) }
        try {
            assertThrows(IOException::class.java) {
                LoopbackBrokerTransport.connect(listener.port, "wrong-token")
            }
            val client = LoopbackBrokerTransport.connect(listener.port, listener.token)
            val server = withTimeout(5_000) { accepted.await() }
            try {
                val frame = JsonRpcNotification("test/ping", buildJsonObject { put("ok", true) })
                client.send(frame)
                val received = withTimeout(5_000) { server.receiveMessage() } as JsonRpcNotification
                assertEquals("test/ping", received.method)
            } finally {
                client.close()
                server.close()
            }
        } finally {
            listener.close()
        }
    }

    @Test
    fun unixSocketTransportRoundTripsAndRejectsNonSocketPath() = runBlocking {
        val dir = Files.createTempDirectory(java.nio.file.Path.of("/tmp"), "uds-t")
        try {
            val regular = dir.resolve("regular.txt").also { Files.writeString(it, "nope") }
            assertThrows(IllegalArgumentException::class.java) {
                DesktopTransports.listenUnixSocket(regular) {}
            }
            val sock = dir.resolve("broker.sock")
            val accepted = CompletableDeferred<MessageChannel>()
            val listener = DesktopTransports.listenUnixSocket(sock) { ch -> accepted.complete(ch) }
            try {
                val client = DesktopTransports.connectUnixSocket(sock)
                val server = withTimeout(5_000) { accepted.await() }
                try {
                    client.send(JsonRpcNotification("uds/hello", buildJsonObject { put("n", 42) }))
                    val received = withTimeout(5_000) { server.receiveMessage() } as JsonRpcNotification
                    assertEquals("uds/hello", received.method)
                } finally {
                    client.close()
                    server.close()
                }
            } finally {
                listener.close()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun extensionDtosRoundTripCleanlyAndOverridesRedactSecrets() {
        val undo = TurnUndoResult(ok = true, turnId = "t1", restoredFiles = listOf("a.kt"))
        val decoded = ProtocolJson.decodeFromString(TurnUndoResult.serializer(), ProtocolJson.encodeToString(TurnUndoResult.serializer(), undo))
        assertEquals(undo, decoded)
        assertTrue(DesktopConfigOverrides(apiKeyEnv = "SECRET").toString().contains("REDACTED"))
        assertTrue(DesktopMcpHttpConfig("id", "https://secret", mapOf("Auth" to "tok")).toString().contains("REDACTED"))
    }
}
