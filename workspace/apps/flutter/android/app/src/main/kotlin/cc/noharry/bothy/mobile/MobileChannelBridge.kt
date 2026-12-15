package cc.noharry.bothy.mobile

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.UiThread
import cc.noharry.bothy.mobile.server.BothyMobileServer
import io.flutter.plugin.common.BasicMessageChannel
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StringCodec
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Minimal server transport handle wrapping [BothyMobileServer.connect] without importing SDK types. */
internal interface MobileServerConnection {
    suspend fun send(frame: String)
    suspend fun receive(): String?
    fun close()
}

/** Injectable frame-channel port wrapping Flutter's [BasicMessageChannel]. */
internal interface ProtocolFramePort {
    fun setMessageHandler(handler: ((String?, (String?) -> Unit) -> Unit)?)
    fun send(frame: String, onAck: (String?) -> Unit)
}

/** Injectable control-channel port wrapping Flutter's [MethodChannel]. */
internal interface ProtocolControlPort {
    fun setMethodCallHandler(
        handler: (
            (
                method: String,
                arguments: Any?,
                onSuccess: (Any?) -> Unit,
                onError: (String, String) -> Unit,
                onNotImplemented: () -> Unit,
            ) -> Unit
        )?,
    )

    fun invokeMethod(method: String, arguments: Any?)
}

/**
 * Bridges Flutter's `cc.noharry.bothy.mobile/protocol` [BasicMessageChannel] and
 * `cc.noharry.bothy.mobile/protocol_control` [MethodChannel] to in-process server connections
 * opened via [BothyMobileServer.connect].
 *
 * Enforces strict `"ok"` ACKs, explicit per-frame permit accounting, generation-isolated
 * reconnects/disconnects, unsolicited `onDisconnected` notifications, and main-thread lifecycle.
 */
class MobileChannelBridge internal constructor(
    private val protocolPort: ProtocolFramePort,
    private val controlPort: ProtocolControlPort,
    private val connector: () -> MobileServerConnection,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val mainThreadRunner: (() -> Unit) -> Unit = ::postOnMainThread,
    private val ackTimeoutMs: Long = ACK_TIMEOUT_MS,
    private val maxInFlightFrames: Int = MAX_IN_FLIGHT_FRAMES,
    private val outboundCapacity: Int = OUTBOUND_CAPACITY,
    private val warnLog: (String) -> Unit = { message -> Log.w(TAG, message) },
    private val debugLog: (String) -> Unit = { message -> Log.d(TAG, message) },
) {
    @UiThread
    constructor(
        context: Context,
        messenger: BinaryMessenger,
    ) : this(
        protocolPort = FlutterProtocolFramePort(BasicMessageChannel(messenger, CHANNEL_NAME, StringCodec.INSTANCE)),
        controlPort = FlutterProtocolControlPort(MethodChannel(messenger, CONTROL_CHANNEL_NAME)),
        connector = { connectMobileServer(context.applicationContext) },
    )

    private val stateLock = Any()
    private val generation = AtomicLong(0L)
    private val detached = AtomicBoolean(false)
    private var activeConnection: ActiveConnection? = null
    @Volatile
    private var lastClosedSettledCount: Int = 0
    @Volatile
    private var lastClosedUnsettledCount: Int = 0
    @Volatile
    private var lastClosedAvailablePermits: Int = maxInFlightFrames

    init {
        mainThreadRunner {
            if (!detached.get()) {
                protocolPort.setMessageHandler(::handleDartFrame)
                controlPort.setMethodCallHandler(::handleControlCall)
            }
        }
    }

    /** Closes any active connection and detaches Flutter handlers on the Android main thread. */
    @UiThread
    fun detach() {
        if (!detached.compareAndSet(false, true)) return
        val previous = synchronized(stateLock) {
            generation.incrementAndGet()
            activeConnection.also { activeConnection = null }
        }
        if (previous != null) {
            teardownConnection(previous, "Flutter engine detached")
        }
        mainThreadRunner {
            runCatching { protocolPort.setMessageHandler(null) }.onFailure { error ->
                debugLog("Protocol handler already cleared: ${error.message}")
            }
            runCatching { controlPort.setMethodCallHandler(null) }.onFailure { error ->
                debugLog("Control handler already cleared: ${error.message}")
            }
        }
    }

    internal fun currentGenerationForTest(): Long = generation.get()

    internal fun hasActiveConnectionForTest(): Boolean = synchronized(stateLock) { activeConnection != null }

    internal fun availablePermitsForTest(): Int = synchronized(stateLock) {
        activeConnection?.deliveryWindow?.availablePermits ?: maxInFlightFrames
    }

    internal fun inFlightCountForTest(): Int = synchronized(stateLock) {
        activeConnection?.inFlight?.size ?: 0
    }

    internal fun lastClosedSettledCountForTest(): Int = lastClosedSettledCount

    internal fun lastClosedUnsettledCountForTest(): Int = lastClosedUnsettledCount

    internal fun lastClosedAvailablePermitsForTest(): Int = lastClosedAvailablePermits

    private fun handleControlCall(
        method: String,
        arguments: Any?,
        onSuccess: (Any?) -> Unit,
        onError: (String, String) -> Unit,
        onNotImplemented: () -> Unit,
    ) {
        when (method) {
            METHOD_CONNECT -> handleConnect(onSuccess, onError)
            METHOD_DISCONNECT -> handleDisconnect(extractGeneration(arguments), onSuccess)
            else -> onNotImplemented()
        }
    }

    private fun handleConnect(
        onSuccess: (Any?) -> Unit,
        onError: (String, String) -> Unit,
    ) {
        if (detached.get()) {
            onError(ERROR_DETACHED, "Protocol bridge is detached.")
            return
        }
        val (previous, nextGeneration) = synchronized(stateLock) {
            if (detached.get()) return@synchronized null to -1L
            val prev = activeConnection
            activeConnection = null
            prev to generation.incrementAndGet()
        }
        if (nextGeneration < 0L) {
            onError(ERROR_DETACHED, "Protocol bridge is detached.")
            return
        }
        if (previous != null) {
            teardownConnection(previous, "replaced by reconnect")
        }
        val serverConn = try {
            connector()
        } catch (error: Exception) {
            warnLog("Failed to open server connection: ${error.message}")
            onError(ERROR_CONNECT_FAILED, error.message ?: "Failed to connect to mobile server.")
            return
        }
        installConnection(nextGeneration, serverConn, onSuccess, onError)
    }

    private fun installConnection(
        expectedGeneration: Long,
        serverConn: MobileServerConnection,
        onSuccess: (Any?) -> Unit,
        onError: (String, String) -> Unit,
    ) {
        val created = ActiveConnection(expectedGeneration, serverConn)
        val installed = synchronized(stateLock) {
            if (detached.get() || generation.get() != expectedGeneration) {
                false
            } else {
                activeConnection = created
                true
            }
        }
        if (!installed) {
            runCatching { serverConn.close() }
            if (detached.get()) {
                onError(ERROR_DETACHED, "Protocol bridge detached during connect.")
            } else {
                onError(ERROR_SUPERSEDED, "Connect superseded by a newer generation.")
            }
            return
        }
        created.scope.launch { runOutboundWriter(created) }
        created.scope.launch { runInboundReader(created) }
        onSuccess(expectedGeneration)
    }

    private fun handleDisconnect(requestedGeneration: Long?, onSuccess: (Any?) -> Unit) {
        val previous = synchronized(stateLock) {
            val current = activeConnection
            if (requestedGeneration != null && (current == null || current.generation != requestedGeneration)) {
                return@synchronized null
            }
            if (current == null) return@synchronized null
            generation.incrementAndGet()
            activeConnection = null
            current
        }
        if (previous == null) {
            onSuccess(requestedGeneration == null)
            return
        }
        teardownConnection(previous, "client requested disconnect")
        onSuccess(true)
    }

    private fun handleDartFrame(message: String?, reply: (String?) -> Unit) {
        if (detached.get()) {
            reply(ERROR_PREFIX + "detached")
            return
        }
        if (message.isNullOrBlank()) {
            reply(ERROR_PREFIX + "empty_frame")
            return
        }
        val conn = synchronized(stateLock) { activeConnection }
        if (conn == null || conn.closed.get()) {
            reply(ERROR_PREFIX + "not_connected")
            return
        }
        val queued = conn.outbound.trySend(message)
        if (queued.isSuccess) {
            reply(ACK_OK)
            return
        }
        val reason = if (queued.isClosed) "closed" else "outbound_buffer_full"
        reply(ERROR_PREFIX + reason)
    }

    private suspend fun runOutboundWriter(conn: ActiveConnection) {
        try {
            for (frame in conn.outbound) {
                conn.serverConnection.send(frame)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            warnLog("Outbound protocol writer stopped (gen=${conn.generation}): ${error.message}")
            closeConnection(conn.generation, "outbound writer failed")
        }
    }

    private suspend fun runInboundReader(conn: ActiveConnection) {
        var closeReason = "server stream closed"
        try {
            while (!conn.closed.get() && !detached.get()) {
                val frame = conn.serverConnection.receive() ?: break
                if (!dispatchFrameToFlutter(conn, frame)) break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            closeReason = "inbound reader failed"
            warnLog("Inbound protocol reader stopped (gen=${conn.generation}): ${error.message}")
        } finally {
            closeConnection(conn.generation, closeReason)
        }
    }

    private suspend fun dispatchFrameToFlutter(conn: ActiveConnection, frame: String): Boolean {
        val acquired = withTimeoutOrNull(ackTimeoutMs) { conn.deliveryWindow.acquire() }
        if (acquired == null) {
            warnLog("Flutter delivery window stalled for >${ackTimeoutMs}ms (gen=${conn.generation})")
            closeConnection(conn.generation, "delivery window stalled")
            return false
        }
        val token = DeliveryToken(conn)
        conn.createdTokens.incrementAndGet()
        conn.inFlight.add(token)
        if (conn.closed.get() || detached.get() || generation.get() != conn.generation) {
            token.settle()
            return false
        }
        token.timeoutJob = startAckTimeout(conn, token)
        return sendFrameOnMain(conn, token, frame)
    }

    private suspend fun sendFrameOnMain(
        conn: ActiveConnection,
        token: DeliveryToken,
        frame: String,
    ): Boolean = try {
        withContext(mainDispatcher) {
            if (conn.closed.get() || detached.get() || generation.get() != conn.generation) {
                token.settle()
                false
            } else {
                protocolPort.send(frame) { ack -> handleDeliveryAck(conn, token, ack) }
                true
            }
        }
    } catch (cancelled: CancellationException) {
        token.settle()
        throw cancelled
    } catch (error: Exception) {
        token.settle()
        warnLog("Failed to dispatch frame to Flutter (gen=${conn.generation}): ${error.message}")
        closeConnection(conn.generation, "dispatch failed")
        false
    }

    private fun startAckTimeout(conn: ActiveConnection, token: DeliveryToken): Job = conn.scope.launch {
        delay(ackTimeoutMs)
        if (token.settle()) {
            warnLog("Flutter delivery ack timed out after ${ackTimeoutMs}ms (gen=${conn.generation})")
            closeConnection(conn.generation, "delivery ack timed out")
        }
    }

    private fun handleDeliveryAck(conn: ActiveConnection, token: DeliveryToken, ack: String?) {
        if (!token.settle()) return
        if (ack != ACK_OK) {
            warnLog("Flutter delivery rejected (gen=${conn.generation}, ack=$ack)")
            closeConnection(conn.generation, "invalid flutter ack")
        }
    }

    private fun closeConnection(expectedGeneration: Long, reason: String) {
        val toClose = synchronized(stateLock) {
            val current = activeConnection
            if (current == null || current.generation != expectedGeneration) return
            activeConnection = null
            current
        }
        if (teardownConnection(toClose, reason)) {
            notifyDisconnected(expectedGeneration, reason)
        }
    }

    private fun teardownConnection(conn: ActiveConnection, reason: String): Boolean {
        if (!conn.closed.compareAndSet(false, true)) return false
        debugLog("Closing protocol connection gen=${conn.generation}: $reason")
        conn.outbound.close()
        val pending = synchronized(conn.inFlight) { conn.inFlight.toList() }
        pending.forEach { it.settle() }
        runCatching { conn.serverConnection.close() }
        conn.scope.cancel()
        val settled = conn.settledTokens.get()
        lastClosedSettledCount = settled
        lastClosedUnsettledCount = (conn.createdTokens.get() - settled).coerceAtLeast(0)
        lastClosedAvailablePermits = conn.deliveryWindow.availablePermits
        return true
    }

    private fun notifyDisconnected(closedGeneration: Long, reason: String) {
        if (detached.get() || generation.get() != closedGeneration) return
        mainThreadRunner {
            if (!detached.get() && generation.get() == closedGeneration) {
                runCatching {
                    controlPort.invokeMethod(
                        METHOD_ON_DISCONNECTED,
                        mapOf("generation" to closedGeneration, "reason" to reason),
                    )
                }.onFailure { error ->
                    debugLog("Failed to notify Dart of disconnect (gen=$closedGeneration): ${error.message}")
                }
            }
        }
    }

    private inner class ActiveConnection(
        val generation: Long,
        val serverConnection: MobileServerConnection,
    ) {
        val outbound = Channel<String>(capacity = outboundCapacity)
        val deliveryWindow = Semaphore(permits = maxInFlightFrames)
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val closed = AtomicBoolean(false)
        val inFlight: MutableSet<DeliveryToken> = Collections.synchronizedSet(HashSet())
        val createdTokens = AtomicInteger(0)
        val settledTokens = AtomicInteger(0)
    }

    private inner class DeliveryToken(
        private val conn: ActiveConnection,
    ) {
        private val settled = AtomicBoolean(false)
        @Volatile
        var timeoutJob: Job? = null

        fun settle(): Boolean {
            if (!settled.compareAndSet(false, true)) return false
            timeoutJob?.cancel()
            conn.inFlight.remove(this)
            conn.settledTokens.incrementAndGet()
            conn.deliveryWindow.release()
            return true
        }
    }

    companion object {
        const val CHANNEL_NAME = "cc.noharry.bothy.mobile/protocol"
        const val CONTROL_CHANNEL_NAME = "cc.noharry.bothy.mobile/protocol_control"
        const val METHOD_CONNECT = "connect"
        const val METHOD_DISCONNECT = "disconnect"
        const val METHOD_ON_DISCONNECTED = "onDisconnected"
        private const val ACK_OK = "ok"
        private const val ERROR_PREFIX = "error:"
        private const val ERROR_DETACHED = "DETACHED"
        private const val ERROR_CONNECT_FAILED = "CONNECT_FAILED"
        private const val ERROR_SUPERSEDED = "SUPERSEDED"
        private const val TAG = "MobileChannelBridge"
        private const val OUTBOUND_CAPACITY = 256
        private const val MAX_IN_FLIGHT_FRAMES = 64
        private const val ACK_TIMEOUT_MS = 15_000L
    }
}

private fun extractGeneration(arguments: Any?): Long? = when (arguments) {
    is Number -> arguments.toLong()
    is Map<*, *> -> (arguments["generation"] as? Number)?.toLong()
    else -> null
}

private fun connectMobileServer(appContext: Context): MobileServerConnection {
    val channel = BothyMobileServer.connect(appContext)
    return object : MobileServerConnection {
        override suspend fun send(frame: String) = channel.send(frame)
        override suspend fun receive(): String? = channel.receive()
        override fun close() = channel.close()
    }
}

private fun postOnMainThread(action: () -> Unit) {
    val mainLooper = Looper.getMainLooper()
    if (Looper.myLooper() == mainLooper) {
        action()
    } else {
        Handler(mainLooper).post(action)
    }
}

private class FlutterProtocolFramePort(
    private val channel: BasicMessageChannel<String>,
) : ProtocolFramePort {
    override fun setMessageHandler(handler: ((String?, (String?) -> Unit) -> Unit)?) {
        if (handler == null) {
            channel.setMessageHandler(null)
        } else {
            channel.setMessageHandler { message, reply -> handler(message, reply::reply) }
        }
    }

    override fun send(frame: String, onAck: (String?) -> Unit) {
        channel.send(frame, onAck)
    }
}

private class FlutterProtocolControlPort(
    private val channel: MethodChannel,
) : ProtocolControlPort {
    override fun setMethodCallHandler(
        handler: (
            (
                method: String,
                arguments: Any?,
                onSuccess: (Any?) -> Unit,
                onError: (String, String) -> Unit,
                onNotImplemented: () -> Unit,
            ) -> Unit
        )?,
    ) {
        if (handler == null) {
            channel.setMethodCallHandler(null)
        } else {
            channel.setMethodCallHandler { call, result ->
                handler(
                    call.method,
                    call.arguments,
                    result::success,
                    { code, message -> result.error(code, message, null) },
                    result::notImplemented,
                )
            }
        }
    }

    override fun invokeMethod(method: String, arguments: Any?) {
        channel.invokeMethod(method, arguments)
    }
}
