@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cc.noharry.bothy.mobile.core.ios

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.PROTOCOL_VERSION
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.mobile.core.MOBILE_FEATURE_FLAG
import cc.noharry.bothy.mobile.core.MOBILE_SERVER_NAME
import cc.noharry.bothy.mobile.core.MobileKmpMemoryPlugin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

class BothyIosMobileBridgeTest {
    @Test
    fun iosBridgeRunsRealProtocolV3CatalogMemoryAndBackgroundDrain() = runBlocking {
        val dir = "${NSTemporaryDirectory()}bothy-ios-bridge-${NSUUID().UUIDString}"
        val bridge = BothyIosMobileBridge(
            profileRoot = dir,
            keychainService = "cc.noharry.bothy.mobile.test.${NSUUID().UUIDString}",
            allowKeychainFallback = true,
        )
        val inbound = Channel<String>(Channel.UNLIMITED)
        val generation = bridge.connect(onFrame = { inbound.trySend(it) }, onClosed = {})
        try {
            val init = call(bridge, generation, inbound, 1, ClientRequests.INITIALIZE, InitializeParams("bothy-ios-test", "1.0"))
            assertEquals(PROTOCOL_VERSION, init.protocolVersion)
            assertEquals(MOBILE_SERVER_NAME, init.serverName)
            assertTrue("models" in init.features)
            assertTrue(MOBILE_FEATURE_FLAG in init.features)
            assertTrue("memory" in init.features)

            val services = call(bridge, generation, inbound, 2, ServiceRequests.LIST, Empty)
            assertTrue(services.services.any { it.id == "openai" })

            val created = call(bridge, generation, inbound, 3, ClientRequests.SESSION_CREATE, SessionCreateParams(title = "iOS Test"))
            val listed = call(bridge, generation, inbound, 4, ClientRequests.SESSION_LIST, SessionListParams())
            assertTrue(listed.items.any { it.sessionId == created.sessionId })

            val cfg1 = call(bridge, generation, inbound, 5, ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("approvalMode", JsonPrimitive("APPROVE_ALL")))
            assertEquals(ApprovalMode.APPROVE_ALL, cfg1.approvalMode)
            val cfg2 = call(bridge, generation, inbound, 6, ClientRequests.CONFIG_SET_OPTION, ConfigSetOptionParams("reasoningEffort", JsonPrimitive("high")))
            assertEquals("high", cfg2.reasoningEffort)

            val writeRes = call(bridge, generation, inbound, 7, MemoryRequests.WRITE, MemoryWriteParams(MemoryCategory.IDENTITY, "Prefers concise replies"))
            assertTrue(writeRes.saved)
            val readMemMethod = RequestMethod(MobileKmpMemoryPlugin.MEMORY_READ_METHOD, Empty.serializer(), MemoryView.serializer())
            val memView = call(bridge, generation, inbound, 8, readMemMethod, Empty)
            assertTrue(memView.memories.any { it.content == "Prefers concise replies" })

            val drained = CompletableDeferred<Boolean>()
            bridge.prepareForBackground(5_000L) { drained.complete(it) }
            assertTrue(withTimeout(10_000L) { drained.await() })
            bridge.resumeFromBackground()
        } finally {
            bridge.disconnect(generation)
            val done = CompletableDeferred<Unit>()
            bridge.shutdown { done.complete(Unit) }
            withTimeout(10_000L) { done.await() }
            NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
        }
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
