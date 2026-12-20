package cc.noharry.bothy.server.server

import android.util.Log
import cc.noharry.agent.appserver.protocol.OverlayCommand
import cc.noharry.agent.appserver.protocol.PresentCardParams
import cc.noharry.agent.appserver.protocol.PresentationReports
import cc.noharry.agent.appserver.protocol.PresentationRequests
import cc.noharry.agent.appserver.protocol.PresentationState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcCodec
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcResponse
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.agent.appserver.protocol.transport.BoundedMessageChannel
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Decorates a client↔[cc.noharry.agent.appserver.core.AppServer] [MessageChannel] so Bothy can:
 * 1. Forward all canonical Protocol v3 traffic (`initialize`, `session/...`, `turn/...`, `config/...`, extension RPCs)
 *    straight to/from `AppServer` untouched.
 * 2. Broadcast Bothy domain notifications (`bothy/domainChanged`, `voice/dismissed`, `presentation/...`) to every
 *    connected client on the same wire.
 * 3. Send reverse presentation requests (`PresentationRequests.*`, `BothyPresentationRequests.*`) to the active
 *    presentation client (`OverlayService` / `PhoneAssistantService`) using isolated `"bothy-srv-*"` IDs.
 */
internal object BothyConnectionHub {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "multiplexer task failed: ${error.javaClass.simpleName}")
        },
    )
    private val connections = CopyOnWriteArrayList<MultiplexedPeer>()
    private val nextRequestId = AtomicLong(1L)
    private val pendingReplies = ConcurrentHashMap<String, CompletableDeferred<JsonRpcResponse>>()
    private val presenterReadyListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    private val appInFrontListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    private var presenterPeer: MultiplexedPeer? = null

    @Volatile
    var presenterReady: Boolean = false
        private set

    @Volatile
    var appInFront: Boolean = false
        private set

    fun wrap(serverEnd: MessageChannel, clientEnd: MessageChannel): MessageChannel {
        val (outerClient, outerServer) = BoundedMessageChannel.pair(capacity = CHANNEL_CAPACITY)
        val peer = MultiplexedPeer(clientEnd = clientEnd, outerServer = outerServer)
        connections += peer
        peer.start()
        return outerClient
    }

    fun attachExternal(externalChannel: MessageChannel, attachToServer: (MessageChannel) -> Unit) {
        val (toServerClient, toServerEnd) = BoundedMessageChannel.pair(capacity = CHANNEL_CAPACITY)
        attachToServer(toServerEnd)
        val peer = MultiplexedPeer(clientEnd = toServerClient, outerServer = externalChannel)
        connections += peer
        peer.start()
    }

    fun <P> broadcast(method: NotificationMethod<P>, params: P) {
        val frame = JsonRpcCodec.encode(
            JsonRpcNotification(method.name, ProtocolJson.encodeToJsonElement(method.params, params)),
        )
        broadcastRaw(frame)
    }

    fun broadcastRaw(frame: String) {
        connections.forEach { it.enqueueToClient(frame) }
    }

    fun onPresenterReady(listener: (Boolean) -> Unit) {
        presenterReadyListeners += listener
    }

    fun onAppInFront(listener: (Boolean) -> Unit) {
        appInFrontListeners += listener
    }

    fun reportAppInFront(inFront: Boolean) {
        appInFront = inFront
        appInFrontListeners.forEach { runCatching { it(inFront) } }
    }

    suspend fun <P, R> askPresenter(method: RequestMethod<P, R>, params: P, timeoutMs: Long = 5_000L): R? {
        val target = presenterPeer ?: connections.firstOrNull { !it.isClosed } ?: return null
        val id = "$BOTHY_REQ_PREFIX${nextRequestId.getAndIncrement()}"
        val deferred = CompletableDeferred<JsonRpcResponse>()
        pendingReplies[id] = deferred
        val frame = JsonRpcCodec.encode(
            JsonRpcRequest(JsonPrimitive(id), method.name, ProtocolJson.encodeToJsonElement(method.params, params)),
        )
        if (!target.enqueueToClient(frame)) {
            pendingReplies.remove(id)
            return null
        }
        val response = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pendingReplies.remove(id)
        if (response == null || response.error != null) return null
        return runCatching {
            ProtocolJson.decodeFromJsonElement(method.result, response.result ?: JsonNull)
        }.getOrNull()
    }

    fun reset() {
        connections.forEach { it.close() }
        connections.clear()
        pendingReplies.values.forEach { it.cancel() }
        pendingReplies.clear()
        presenterReadyListeners.clear()
        appInFrontListeners.clear()
        presenterPeer = null
        presenterReady = false
        appInFront = false
    }

    private fun handleClientFrame(peer: MultiplexedPeer, frame: String): Boolean {
        val message = runCatching { JsonRpcCodec.decode(frame) }.getOrNull() ?: return false
        return when (message) {
            is JsonRpcResponse -> {
                val id = if (message.id.isString) message.id.content else return false
                if (!id.startsWith(BOTHY_REQ_PREFIX)) return false
                pendingReplies.remove(id)?.complete(message)
                true
            }
            is JsonRpcNotification -> handleClientNotification(peer, message)
            is JsonRpcRequest -> false
        }
    }

    private fun handleClientNotification(peer: MultiplexedPeer, notification: JsonRpcNotification): Boolean {
        if (notification.method != PresentationReports.STATE.name) return false
        val report = runCatching {
            ProtocolJson.decodeFromJsonElement(PresentationState.serializer(), notification.params ?: JsonNull)
        }.getOrNull() ?: return true
        val wasReady = presenterReady
        presenterReady = report.ready
        presenterPeer = if (report.ready) peer else if (presenterPeer === peer) null else presenterPeer
        if (wasReady != presenterReady) {
            presenterReadyListeners.forEach { runCatching { it(presenterReady) } }
        }
        return true
    }

    private fun detachPeer(peer: MultiplexedPeer) {
        connections.remove(peer)
        if (presenterPeer === peer) {
            presenterPeer = null
            if (presenterReady) {
                presenterReady = false
                presenterReadyListeners.forEach { runCatching { it(false) } }
            }
        }
    }

    private class MultiplexedPeer(
        private val clientEnd: MessageChannel,
        private val outerServer: MessageChannel,
    ) {
        private val closed = AtomicBoolean(false)
        private val outbound = Channel<String>(capacity = CHANNEL_CAPACITY)

        val isClosed: Boolean get() = closed.get()

        fun start() {
            scope.launch { pumpClientToAppServer() }
            scope.launch { pumpAppServerToOutbound() }
            scope.launch { drainOutboundToClient() }
        }

        fun enqueueToClient(frame: String): Boolean = !closed.get() && outbound.trySend(frame).isSuccess

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            outbound.close()
            runCatching { clientEnd.close() }
            runCatching { outerServer.close() }
            detachPeer(this)
        }

        private suspend fun pumpClientToAppServer() {
            try {
                while (!closed.get()) {
                    val frame = outerServer.receive() ?: break
                    if (!handleClientFrame(this, frame)) clientEnd.send(frame)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.d(TAG, "client->server pump ended: ${error.javaClass.simpleName}")
            } finally {
                close()
            }
        }

        private suspend fun pumpAppServerToOutbound() {
            try {
                while (!closed.get()) {
                    val frame = clientEnd.receive() ?: break
                    outbound.send(frame)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.d(TAG, "server->client pump ended: ${error.javaClass.simpleName}")
            } finally {
                close()
            }
        }

        private suspend fun drainOutboundToClient() {
            try {
                for (frame in outbound) {
                    if (closed.get()) break
                    outerServer.send(frame)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.d(TAG, "outbound writer ended: ${error.javaClass.simpleName}")
            } finally {
                close()
            }
        }
    }

    private const val TAG = "BothyConnectionHub"
    private const val BOTHY_REQ_PREFIX = "bothy-srv-"
    private const val CHANNEL_CAPACITY = 256
}

/** Convenience wrapper executing [PresentationRequests.CARD] over [BothyConnectionHub]. */
internal suspend fun sendOverlayCardCommand(command: OverlayCommand): String? {
    val result = BothyConnectionHub.askPresenter(PresentationRequests.CARD, PresentCardParams(command))
        ?: return "悬浮窗未连接"
    return result.refusal?.takeIf { it.isNotBlank() }
}
