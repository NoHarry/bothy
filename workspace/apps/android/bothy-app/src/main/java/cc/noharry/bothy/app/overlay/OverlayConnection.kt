package cc.noharry.bothy.app.overlay

import android.content.Context
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.app.frontend.FrontEndClient
import cc.noharry.bothy.app.frontend.ServerAccess
import cc.noharry.bothy.protocol.VoiceNotifications
import cc.noharry.bothy.protocol.VoiceView
import cc.noharry.bothy.protocol.voice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * The overlay's connection to the server, as a protocol client like the console's: [OverlayService] opens it while it
 * runs, and every part of the overlay reads [state] and sends through it. The state stays readable (empty) before the
 * service is up and after it went, so a part that outlives it never reaches the runtime.
 */
internal object OverlayConnection {
    private const val CLIENT_NAME = "overlay"

    @Volatile private var front: FrontEndClient? = null
    /** The service that opened [front]: the overlay, or the phone's assistant. */
    private var owner: Context? = null
    private var follow: CoroutineScope? = null
    private val mutableState = MutableStateFlow(ServerState(connected = false))
    private val mutableDismissals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    val state: StateFlow<ServerState> = mutableState.asStateFlow()

    /** The speaker sent a woken session away by voice. */
    val dismissals: SharedFlow<Unit> = mutableDismissals.asSharedFlow()

    val voice: VoiceView get() = mutableState.value.voice

    /** Connects for the overlay service; [onState] hears every state on the main thread. */
    fun open(context: Context, onState: (ServerState) -> Unit) {
        disconnect()
        owner = context
        val opened = FrontEndClient(context, CLIENT_NAME)
        front = opened
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate + kotlinx.coroutines.CoroutineExceptionHandler { _, error ->
                android.util.Log.w("OverlayConnection", "overlay follow coroutine failed: ${error.javaClass.simpleName}", error)
            },
        ).also { follow = it }
        scope.launch {
            opened.client.notifications.filter { it.method == VoiceNotifications.DISMISSED.name }.collect { mutableDismissals.emit(Unit) }
        }
        opened.start { next ->
            mutableState.value = next
            onState(next)
        }
    }

    /** [state] with this connection to answer through, for panes that read and save where they sit ([ServerAccess]). */
    fun access(state: ServerState): ServerAccess = ServerAccess(state, front)

    fun <P, R> send(method: RequestMethod<P, R>, params: P, onRefused: (JsonRpcException) -> Unit = {}, onAnswer: (R) -> Unit = {}) {
        front?.send(method, params, onRefused, onAnswer)
    }

    /** Closes the connection [context] opened; one that the other assistant's service opened since stays. */
    fun close(context: Context) {
        if (owner === context) disconnect()
    }

    private fun disconnect() {
        owner = null
        follow?.cancel()
        follow = null
        front?.close()
        front = null
        mutableState.value = ServerState(connected = false)
    }
}
