package cc.noharry.bothy.mobile

import android.content.Context
import android.util.Log
import cc.noharry.bothy.mobile.server.BothyMobileServer
import io.flutter.plugin.common.BasicMessageChannel
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.StringCodec
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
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

/**
 * Bridges Flutter's `cc.noharry.bothy.mobile/protocol` [BasicMessageChannel] to an in-process
 * connection opened via [BothyMobileServer.connect].
 *
 * Uses a single ordered reader coroutine behind a bounded 64-frame delivery window (15s ack timeout)
 * and a single serialized 256-frame outbound writer channel off the main thread.
 */
class MobileChannelBridge(
    context: Context,
    messenger: BinaryMessenger,
) {
    private val protocolChannel = BasicMessageChannel(messenger, CHANNEL_NAME, StringCodec.INSTANCE)
    private val serverChannel = BothyMobileServer.connect(context.applicationContext)
    private val outbound = Channel<String>(capacity = OUTBOUND_CAPACITY)
    private val deliveryWindow = Semaphore(permits = MAX_IN_FLIGHT_FRAMES)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)

    init {
        protocolChannel.setMessageHandler(::handleDartFrame)
        scope.launch { runOutboundWriter() }
        scope.launch { runInboundReader() }
    }

    /** Closes the server channel, cancels bridge coroutines, and detaches the Flutter handler. */
    fun detach() {
        closeConnection("Flutter engine detached")
    }

    private fun handleDartFrame(message: String?, reply: BasicMessageChannel.Reply<String>) {
        if (closed.get()) {
            reply.reply("error:closed")
            return
        }
        if (message.isNullOrBlank()) {
            reply.reply("error:empty_frame")
            return
        }
        val queued = outbound.trySend(message)
        if (queued.isSuccess) {
            reply.reply("ok")
            return
        }
        val reason = if (queued.isClosed) "closed" else "outbound_buffer_full"
        reply.reply("error:$reason")
    }

    private suspend fun runOutboundWriter() {
        try {
            for (frame in outbound) {
                serverChannel.send(frame)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Outbound protocol writer stopped: ${error.message}")
            closeConnection("outbound writer failed")
        }
    }

    private suspend fun runInboundReader() {
        try {
            while (!closed.get()) {
                val frame = serverChannel.receive() ?: break
                if (!dispatchFrameToFlutter(frame)) break
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Inbound protocol reader stopped: ${error.message}")
        } finally {
            closeConnection("inbound reader ended")
        }
    }

    private suspend fun dispatchFrameToFlutter(frame: String): Boolean {
        val acquired = withTimeoutOrNull(ACK_TIMEOUT_MS) { deliveryWindow.acquire() }
        if (acquired == null) {
            Log.w(TAG, "Flutter delivery window stalled for >${ACK_TIMEOUT_MS}ms; closing connection")
            closeConnection("delivery window stalled")
            return false
        }
        val released = AtomicBoolean(false)
        val timeoutJob = startAckTimeout(released)
        return try {
            withContext(Dispatchers.Main.immediate) {
                if (closed.get()) {
                    releasePermitOnce(released, timeoutJob)
                    false
                } else {
                    protocolChannel.send(frame) { _ -> releasePermitOnce(released, timeoutJob) }
                    true
                }
            }
        } catch (cancelled: CancellationException) {
            releasePermitOnce(released, timeoutJob)
            throw cancelled
        } catch (error: Exception) {
            releasePermitOnce(released, timeoutJob)
            Log.w(TAG, "Failed to dispatch frame to Flutter: ${error.message}")
            closeConnection("dispatch failed")
            false
        }
    }

    private fun startAckTimeout(released: AtomicBoolean): Job = scope.launch {
        delay(ACK_TIMEOUT_MS)
        if (released.compareAndSet(false, true)) {
            deliveryWindow.release()
            Log.w(TAG, "Flutter delivery ack timed out after ${ACK_TIMEOUT_MS}ms; closing connection")
            closeConnection("delivery ack timed out")
        }
    }

    private fun releasePermitOnce(released: AtomicBoolean, timeoutJob: Job) {
        timeoutJob.cancel()
        if (released.compareAndSet(false, true)) {
            deliveryWindow.release()
        }
    }

    private fun closeConnection(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        Log.d(TAG, "Closing protocol bridge: $reason")
        runCatching { protocolChannel.setMessageHandler(null) }.onFailure { error ->
            Log.d(TAG, "Protocol handler already cleared: ${error.message}")
        }
        outbound.close()
        serverChannel.close()
        scope.cancel()
    }

    companion object {
        const val CHANNEL_NAME = "cc.noharry.bothy.mobile/protocol"
        private const val TAG = "MobileChannelBridge"
        private const val OUTBOUND_CAPACITY = 256
        private const val MAX_IN_FLIGHT_FRAMES = 64
        private const val ACK_TIMEOUT_MS = 15_000L
    }
}
