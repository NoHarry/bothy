@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cc.noharry.bothy.mobile.core.ios

import cc.noharry.agent.appserver.a2ui.CardsPlugin
import cc.noharry.agent.appserver.a2ui.CardsReadParams
import cc.noharry.agent.appserver.a2ui.CardsReadResult
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.mobile.core.MOBILE_FEATURE_FLAG
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_NAME
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

class BothyIosMobileBridgeTest {
    @Test
    fun iosBridgeRunsRealProtocolV3CatalogMemoryCardsPagesAndBackgroundDrain() = runBlocking {
        val dir = "${NSTemporaryDirectory()}bothy-ios-bridge-${NSUUID().UUIDString}"
        val bridge = BothyIosMobileBridge(
            profileRoot = dir,
            keychainService = "cc.noharry.bothy.mobile.test.${NSUUID().UUIDString}",
            allowKeychainFallback = true,
        )
        val inbound = Channel<String>(Channel.UNLIMITED)
        val generation = bridge.connect(onFrame = { inbound.trySend(it) }, onClosed = {})
        try {
            val sessionId = verifyInitAndSession(bridge, generation, inbound)
            verifyMemoryCardsAndPages(bridge, generation, inbound, sessionId)
            verifyBackgroundDrain(bridge)
        } finally {
            bridge.disconnect(generation)
            val done = CompletableDeferred<Unit>()
            bridge.shutdown { done.complete(Unit) }
            withTimeout(10_000L) { done.await() }
            NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
        }
    }

    @Test
    fun dataClearDeletesAllSessionsAndMemoriesAndPersistsAcrossRestart() = runBlocking {
        val dir = "${NSTemporaryDirectory()}bothy-ios-clear-${NSUUID().UUIDString}"
        val keychainService = "cc.noharry.bothy.mobile.clear.${NSUUID().UUIDString}"
        try {
            withStartedBridge(dir, keychainService) { bridge, gen, inbound ->
                call(bridge, gen, inbound, 1, ClientRequests.INITIALIZE, InitializeParams("ios-clear-1", "1.0"))
                repeat(5) { idx ->
                    call(bridge, gen, inbound, 10 + idx, ClientRequests.SESSION_CREATE, SessionCreateParams(title = "S-$idx"))
                }
                assertTrue(call(bridge, gen, inbound, 20, MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.HOME, "22C")).saved)
                assertEquals(5, call(bridge, gen, inbound, 21, ClientRequests.SESSION_LIST, SessionListParams()).items.size)

                val cleared = call(bridge, gen, inbound, 22, SettingsRequests.DATA_CLEAR, DataClearParams(also = listOf("memory")))
                assertTrue(cleared.cleared)
                assertTrue(call(bridge, gen, inbound, 23, ClientRequests.SESSION_LIST, SessionListParams()).items.isEmpty())
                val readMem = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
                assertTrue(call(bridge, gen, inbound, 24, readMem, Empty).memories.isEmpty())
            }
            withStartedBridge(dir, keychainService) { bridge, gen, inbound ->
                call(bridge, gen, inbound, 1, ClientRequests.INITIALIZE, InitializeParams("ios-clear-2", "1.0"))
                assertTrue(call(bridge, gen, inbound, 2, ClientRequests.SESSION_LIST, SessionListParams()).items.isEmpty())
                val readMem = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
                assertTrue(call(bridge, gen, inbound, 3, readMem, Empty).memories.isEmpty())
            }
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
        }
    }

    private suspend fun withStartedBridge(
        dir: String,
        keychainService: String,
        block: suspend (BothyIosMobileBridge, Long, Channel<String>) -> Unit,
    ) {
        val bridge = BothyIosMobileBridge(dir, keychainService = keychainService, allowKeychainFallback = true)
        val inbound = Channel<String>(Channel.UNLIMITED)
        val gen = bridge.connect(onFrame = { inbound.trySend(it) }, onClosed = {})
        try {
            block(bridge, gen, inbound)
        } finally {
            bridge.disconnect(gen)
            val done = CompletableDeferred<Unit>()
            bridge.shutdown { done.complete(Unit) }
            withTimeout(10_000L) { done.await() }
        }
    }

    @Test
    fun rapidInProcessReconnectDoesNotDetachNewConnection() = runBlocking {
        val dir = "${NSTemporaryDirectory()}bothy-ios-reconnect-${NSUUID().UUIDString}"
        val bridge = BothyIosMobileBridge(
            profileRoot = dir,
            keychainService = "cc.noharry.bothy.mobile.reconnect.${NSUUID().UUIDString}",
            allowKeychainFallback = true,
        )
        try {
            repeat(5) { cycle ->
                val ch1 = bridge.openInProcessChannel()
                val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val client1 = AppClient(ch1, scope1)
                client1.initialize(InitializeParams("ios-reconn-a-$cycle", "1.0"))
                val created = client1.createSession(SessionCreateParams(title = "Cycle-$cycle"))

                // Close old channel and immediately open a replacement channel while server detach runs asynchronously.
                client1.close()
                ch1.close()
                scope1.cancel()

                val ch2 = bridge.openInProcessChannel()
                val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val client2 = AppClient(ch2, scope2)
                try {
                    client2.initialize(InitializeParams("ios-reconn-b-$cycle", "1.0"))
                    delay(120L)
                    val listed = client2.listSessions(SessionListParams(limit = 50))
                    assertTrue(listed.items.any { it.sessionId == created.sessionId })
                    val second = client2.createSession(SessionCreateParams(title = "After-$cycle"))
                    assertTrue(second.sessionId.isNotBlank())
                } finally {
                    client2.close()
                    ch2.close()
                    scope2.cancel()
                }
            }
        } finally {
            val done = CompletableDeferred<Unit>()
            bridge.shutdown { done.complete(Unit) }
            withTimeout(10_000L) { done.await() }
            NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
        }
    }

    private suspend fun verifyInitAndSession(
        bridge: BothyIosMobileBridge,
        generation: Long,
        inbound: Channel<String>,
    ): String {
        val init = call(bridge, generation, inbound, 1, ClientRequests.INITIALIZE, InitializeParams("bothy-ios-test", "1.0"))
        assertEquals(PROTOCOL_VERSION, init.protocolVersion)
        assertEquals(MOBILE_SERVER_NAME, init.serverName)
        assertTrue("models" in init.features)
        assertTrue(MOBILE_FEATURE_FLAG in init.features)
        assertTrue(ServerFeatures.MEMORY in init.features)
        assertTrue(ServerFeatures.CARDS in init.features)
        assertTrue(PagesPlugin.PLUGIN_ID in init.features)

        val services = call(bridge, generation, inbound, 2, ServiceRequests.LIST, Empty)
        assertTrue(services.services.any { it.id == "openai" })

        val created = call(bridge, generation, inbound, 3, ClientRequests.SESSION_CREATE, SessionCreateParams(title = "iOS Test"))
        val listed = call(bridge, generation, inbound, 4, ClientRequests.SESSION_LIST, SessionListParams())
        assertTrue(listed.items.any { it.sessionId == created.sessionId })

        val cfg1 = call(bridge, generation, inbound, 5, ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("approvalMode", JsonPrimitive("APPROVE_ALL")))
        assertEquals(ApprovalMode.APPROVE_ALL, cfg1.approvalMode)
        val cfg2 = call(bridge, generation, inbound, 6, ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("reasoningEffort", JsonPrimitive("high")))
        assertEquals("high", cfg2.reasoningEffort)
        val cfg3 = call(bridge, generation, inbound, 13, ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("planMode", JsonPrimitive(true)))
        assertTrue(cfg3.planMode)
        val cfg4 = call(bridge, generation, inbound, 14, ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("planMode", JsonPrimitive(false)))
        assertFalse(cfg4.planMode)
        return created.sessionId
    }

    private suspend fun verifyMemoryCardsAndPages(
        bridge: BothyIosMobileBridge,
        generation: Long,
        inbound: Channel<String>,
        sessionId: String,
    ) {
        val writeRes = call(bridge, generation, inbound, 7, MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.IDENTITY, "Prefers concise replies"))
        assertTrue(writeRes.saved)
        val secretRefused = call(bridge, generation, inbound, 8, MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.OTHER, "My password is secret123"))
        assertFalse(secretRefused.saved)
        val readMemMethod = RequestMethod(MemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
        val memView = call(bridge, generation, inbound, 9, readMemMethod, Empty)
        assertTrue(memView.memories.any { it.content == "Prefers concise replies" })

        val cardsMethod = RequestMethod(CardsPlugin.CARDS_READ_METHOD, CardsReadParams.serializer(), CardsReadResult.serializer())
        val cardsRes = call(bridge, generation, inbound, 10, cardsMethod, CardsReadParams(sessionId))
        assertNull(cardsRes.offer)

        call(bridge, generation, inbound, 11, FeatureRequests.APP_IN_FRONT, FlagParams(true))
        val pageRes = call(bridge, generation, inbound, 12, PageRequests.READ, PageReadParams("drawn-pages/missing/page-1.html"))
        assertNull(pageRes.html)
    }

    private suspend fun verifyBackgroundDrain(bridge: BothyIosMobileBridge) {
        val drained = CompletableDeferred<Boolean>()
        bridge.prepareForBackground(5_000L) { drained.complete(it) }
        assertTrue(withTimeout(10_000L) { drained.await() })
        bridge.resumeFromBackground()
    }

    private suspend fun <P, R> call(
        bridge: BothyIosMobileBridge,
        generation: Long,
        inbound: Channel<String>,
        id: Int,
        method: RequestMethod<P, R>,
        params: P,
    ): R {
        val encoded = ProtocolJson.encodeToJsonElement(method.params, params)
        val frame = JsonRpcCodec.encode(JsonRpcRequest(JsonPrimitive(id), method.name, encoded))
        assertEquals("ok", bridge.sendFrame(generation, frame))
        return withTimeout(10_000L) {
            while (true) {
                val msg = JsonRpcCodec.decode(inbound.receive())
                if (msg is JsonRpcResponse && msg.id == JsonPrimitive(id)) {
                    assertNull(msg.error, "RPC ${method.name} failed: ${msg.error}")
                    return@withTimeout ProtocolJson.decodeFromJsonElement(method.result, checkNotNull(msg.result))
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }
}
