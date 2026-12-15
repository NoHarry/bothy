package cc.noharry.bothy.mobile

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileChannelBridgeTest {
    @Test
    fun enforcesSixtyFourInFlightWindowAndExplicitConnectLifecycle() = runTest {
        val harness = BridgeHarness(this, ackTimeoutMs = 5_000L)
        assertEquals("error:not_connected", harness.sendFromDart("""{"id":1,"method":"ping"}"""))
        assertEquals("error:empty_frame", harness.sendFromDart("   "))

        assertEquals(true, harness.invokeControl(MobileChannelBridge.METHOD_CONNECT).successValue)
        val server = harness.connections.single()
        assertEquals("ok", harness.sendFromDart("""{"id":1,"method":"initialize"}"""))
        runCurrent()
        assertEquals(listOf("""{"id":1,"method":"initialize"}"""), server.receivedFromDart)

        repeat(65) { index -> server.emitToFlutter("""{"seq":$index}""") }
        runCurrent()
        assertEquals(64, harness.framePort.sentFrames.size)
        assertEquals(64, harness.bridge.inFlightCountForTest())
        assertEquals(0, harness.bridge.availablePermitsForTest())

        harness.framePort.ack(0, "ok")
        runCurrent()
        assertEquals(65, harness.framePort.sentFrames.size)
        assertEquals(64, harness.bridge.inFlightCountForTest())

        for (index in 1 until 65) {
            harness.framePort.ack(index, "ok")
        }
        runCurrent()
        assertEquals(0, harness.bridge.inFlightCountForTest())
        assertEquals(64, harness.bridge.availablePermitsForTest())
        assertTrue(harness.bridge.hasActiveConnectionForTest())
        harness.bridge.detach()
    }

    @Test
    fun nullAckClosesConnectionAndReleasesPermits() = runTest {
        val harness = BridgeHarness(this, ackTimeoutMs = 5_000L)
        harness.invokeControl(MobileChannelBridge.METHOD_CONNECT)
        val server = harness.connections.single()

        server.emitToFlutter("""{"event":"a"}""")
        server.emitToFlutter("""{"event":"b"}""")
        runCurrent()
        assertEquals(2, harness.bridge.inFlightCountForTest())

        harness.framePort.ack(0, null)
        runCurrent()
        assertFalse(harness.bridge.hasActiveConnectionForTest())
        assertTrue(server.closed.get())
        assertEquals(0, harness.bridge.inFlightCountForTest())
        assertNotNull("Handlers stay attached until full detach", harness.framePort.handler)
        harness.bridge.detach()
    }

    @Test
    fun nonOkAckClosesConnection() = runTest {
        val harness = BridgeHarness(this, ackTimeoutMs = 5_000L)
        harness.invokeControl(MobileChannelBridge.METHOD_CONNECT)
        val server = harness.connections.single()

        server.emitToFlutter("""{"event":"a"}""")
        runCurrent()
        harness.framePort.ack(0, "error:rejected")
        runCurrent()

        assertFalse(harness.bridge.hasActiveConnectionForTest())
        assertTrue(server.closed.get())
        harness.bridge.detach()
    }

    @Test
    fun ackTimeoutClosesConnectionAndIgnoresLateCallbackAfterReconnect() = runTest {
        val harness = BridgeHarness(this, ackTimeoutMs = 1_000L)
        harness.invokeControl(MobileChannelBridge.METHOD_CONNECT)
        val firstServer = harness.connections[0]

        firstServer.emitToFlutter("""{"event":"slow"}""")
        runCurrent()
        assertEquals(1, harness.bridge.inFlightCountForTest())

        advanceTimeBy(1_001L)
        runCurrent()
        assertFalse(harness.bridge.hasActiveConnectionForTest())
        assertTrue(firstServer.closed.get())

        // Reconnect creates generation 2; late null/ok callback from generation 1 must not hurt gen 2.
        assertEquals(true, harness.invokeControl(MobileChannelBridge.METHOD_CONNECT).successValue)
        val secondServer = harness.connections[1]
        val gen2 = harness.bridge.currentGenerationForTest()

        harness.framePort.ack(0, null)
        runCurrent()
        assertTrue("Stale late callback must not close gen 2", harness.bridge.hasActiveConnectionForTest())
        assertFalse(secondServer.closed.get())
        assertEquals(gen2, harness.bridge.currentGenerationForTest())

        secondServer.emitToFlutter("""{"event":"fresh"}""")
        runCurrent()
        harness.framePort.ack(1, "ok")
        runCurrent()
        assertEquals(64, harness.bridge.availablePermitsForTest())
        harness.bridge.detach()
    }

    @Test
    fun detachSettlesInFlightFramesAndClearsHandlersOnMainThread() = runTest {
        val harness = BridgeHarness(this, ackTimeoutMs = 5_000L)
        harness.invokeControl(MobileChannelBridge.METHOD_CONNECT)
        val server = harness.connections.single()

        repeat(10) { index -> server.emitToFlutter("""{"idx":$index}""") }
        runCurrent()
        assertEquals(10, harness.bridge.inFlightCountForTest())
        val mainDispatchesBeforeDetach = harness.mainThreadDispatches.get()
        val staleFrameHandler = checkNotNull(harness.framePort.handler)
        val staleControlHandler = checkNotNull(harness.controlPort.handler)

        harness.bridge.detach()
        runCurrent()

        assertTrue(server.closed.get())
        assertFalse(harness.bridge.hasActiveConnectionForTest())
        assertEquals(0, harness.bridge.inFlightCountForTest())
        assertNull(harness.framePort.handler)
        assertNull(harness.controlPort.handler)
        assertTrue(harness.mainThreadDispatches.get() > mainDispatchesBeforeDetach)

        // Late acks and raced callbacks after detach are harmless/rejected cleanly.
        repeat(10) { index -> harness.framePort.ack(index, "ok") }
        var staleReply: String? = null
        staleFrameHandler("""{"id":2}""") { ack -> staleReply = ack }
        assertEquals("error:detached", staleReply)

        var connectError: String? = null
        staleControlHandler(MobileChannelBridge.METHOD_CONNECT, {}, { code, _ -> connectError = code }, {})
        assertEquals("DETACHED", connectError)
    }

    @Test
    fun reconnectAndDisconnectIsolateGenerationsCleanly() = runTest {
        val harness = BridgeHarness(this, ackTimeoutMs = 5_000L)
        assertEquals(true, harness.invokeControl(MobileChannelBridge.METHOD_CONNECT).successValue)
        val firstServer = harness.connections[0]
        val firstGen = harness.bridge.currentGenerationForTest()

        assertEquals(true, harness.invokeControl(MobileChannelBridge.METHOD_CONNECT).successValue)
        val secondServer = harness.connections[1]
        assertTrue(firstServer.closed.get())
        assertTrue(harness.bridge.currentGenerationForTest() > firstGen)
        assertTrue(harness.bridge.hasActiveConnectionForTest())

        assertEquals("ok", harness.sendFromDart("""{"id":99}"""))
        runCurrent()
        assertEquals(listOf("""{"id":99}"""), secondServer.receivedFromDart)

        assertEquals(true, harness.invokeControl(MobileChannelBridge.METHOD_DISCONNECT).successValue)
        assertTrue(secondServer.closed.get())
        assertFalse(harness.bridge.hasActiveConnectionForTest())
        assertEquals("error:not_connected", harness.sendFromDart("""{"id":100}"""))
        harness.bridge.detach()
    }

    private class BridgeHarness(
        scope: TestScope,
        ackTimeoutMs: Long,
    ) {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val framePort = FakeProtocolFramePort()
        val controlPort = FakeProtocolControlPort()
        val connections = CopyOnWriteArrayList<FakeServerConnection>()
        val mainThreadDispatches = AtomicInteger(0)
        val bridge = MobileChannelBridge(
            protocolPort = framePort,
            controlPort = controlPort,
            connector = { FakeServerConnection().also { connections += it } },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            mainThreadRunner = { action ->
                mainThreadDispatches.incrementAndGet()
                action()
            },
            ackTimeoutMs = ackTimeoutMs,
            warnLog = {},
            debugLog = {},
        )

        fun sendFromDart(frame: String?): String? {
            var reply: String? = null
            val handler = checkNotNull(framePort.handler) { "Protocol handler is detached" }
            handler(frame) { ack -> reply = ack }
            return reply
        }

        fun invokeControl(method: String): ControlReply {
            val reply = ControlReply()
            val handler = checkNotNull(controlPort.handler) { "Control handler is detached" }
            handler(
                method,
                { value -> reply.successValue = value },
                { code, message -> reply.errorCode = code; reply.errorMessage = message },
                { reply.notImplemented = true },
            )
            return reply
        }
    }

    private data class ControlReply(
        var successValue: Any? = null,
        var errorCode: String? = null,
        var errorMessage: String? = null,
        var notImplemented: Boolean = false,
    )

    private class FakeServerConnection : MobileServerConnection {
        val receivedFromDart = CopyOnWriteArrayList<String>()
        val closed = AtomicBoolean(false)
        private val inbound = Channel<String>(Channel.UNLIMITED)

        fun emitToFlutter(frame: String) {
            inbound.trySend(frame)
        }

        override suspend fun send(frame: String) {
            receivedFromDart += frame
        }

        override suspend fun receive(): String? = inbound.receiveCatching().getOrNull()

        override fun close() {
            closed.set(true)
            inbound.close()
        }
    }

    private class FakeProtocolFramePort : ProtocolFramePort {
        var handler: ((String?, (String?) -> Unit) -> Unit)? = null
        val sentFrames = CopyOnWriteArrayList<Pair<String, (String?) -> Unit>>()

        override fun setMessageHandler(handler: ((String?, (String?) -> Unit) -> Unit)?) {
            this.handler = handler
        }

        override fun send(frame: String, onAck: (String?) -> Unit) {
            sentFrames += frame to onAck
        }

        fun ack(index: Int, value: String?) {
            sentFrames[index].second(value)
        }
    }

    private class FakeProtocolControlPort : ProtocolControlPort {
        var handler: ((String, (Any?) -> Unit, (String, String) -> Unit, () -> Unit) -> Unit)? = null

        override fun setMethodCallHandler(
            handler: ((String, (Any?) -> Unit, (String, String) -> Unit, () -> Unit) -> Unit)?,
        ) {
            this.handler = handler
        }
    }
}
