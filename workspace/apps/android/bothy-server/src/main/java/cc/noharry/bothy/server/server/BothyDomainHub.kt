package cc.noharry.bothy.server.server

import android.app.Application
import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.ExtensionSection
import cc.noharry.agent.appserver.protocol.jsonrpc.NotificationMethod
import cc.noharry.bothy.protocol.BothyDomainChanged
import cc.noharry.bothy.protocol.BothyHostDomainState
import cc.noharry.bothy.protocol.BothyStateNotifications
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer

/**
 * Process-wide Bothy domain state coordinator layered cleanly beside KMP 1.0 `AppServer`:
 * owns reactive [BothyHostDomainState], extension sections (`voice`, `speech`, `onDevice`, `checks`, `toolSearch`),
 * preference change notifications, clear-data hooks, and plugin shutdown hooks.
 */
internal object BothyDomainHub {
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "domain hub task failed: ${error.javaClass.simpleName}")
        },
    )
    private val mutableDomain = MutableStateFlow(BothyHostDomainState())
    private val mutablePrefsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    private val clearHandlers = CopyOnWriteArrayList<suspend (DataClearParams) -> Boolean>()
    private val stopHandlers = CopyOnWriteArrayList<() -> Unit>()
    private val followers = CopyOnWriteArrayList<kotlinx.coroutines.Job>()

    val domain: StateFlow<BothyHostDomainState> = mutableDomain.asStateFlow()
    val preferencesChanged: SharedFlow<Unit> = mutablePrefsChanged.asSharedFlow()

    fun notifyPreferencesChanged() {
        mutablePrefsChanged.tryEmit(Unit)
    }

    fun updateDomain(transform: (BothyHostDomainState) -> BothyHostDomainState) {
        val next = mutableDomain.updateAndGet(transform)
        BothyConnectionHub.broadcast(BothyStateNotifications.DOMAIN_CHANGED, BothyDomainChanged(domain = next))
    }

    fun <T> updateExtension(name: String, serializer: KSerializer<T>, value: T) {
        val section = ExtensionSection.of(name, serializer, value)
        mutableDomain.update { current ->
            val without = current.extensions.filterNot { it.name == name }
            current.copy(extensions = without + section)
        }
        BothyConnectionHub.broadcast(BothyStateNotifications.DOMAIN_CHANGED, BothyDomainChanged(extension = section))
    }

    fun <T> follow(flow: Flow<T>, block: suspend (T) -> Unit) {
        followers += scope.launch {
            flow.collect { value -> block(value) }
        }
    }

    fun <P> broadcast(method: NotificationMethod<P>, params: P) {
        BothyConnectionHub.broadcast(method, params)
    }

    fun onClearData(handler: suspend (DataClearParams) -> Boolean) {
        clearHandlers += handler
    }

    suspend fun runClearData(params: DataClearParams): Boolean {
        var ok = true
        for (handler in clearHandlers) {
            if (!runCatching { handler(params) }.getOrDefault(false)) ok = false
        }
        return ok
    }

    fun onStop(handler: () -> Unit) {
        stopHandlers += handler
    }

    fun reset() {
        stopHandlers.forEach { runCatching { it() } }
        stopHandlers.clear()
        followers.forEach { it.cancel() }
        followers.clear()
        clearHandlers.clear()
        mutableDomain.value = BothyHostDomainState()
    }

    /** Convenience helper reading an installed application context safely. */
    fun appContext(context: Context): Application =
        (context.applicationContext as? Application) ?: error("Application context unavailable")

    private const val TAG = "BothyDomainHub"
}
