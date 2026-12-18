package cc.noharry.bothy.app.overlay

import android.app.Application
import android.util.Log
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.PresentResult
import cc.noharry.agent.appserver.protocol.PresentationNotifications
import cc.noharry.agent.appserver.protocol.PresentationReports
import cc.noharry.agent.appserver.protocol.PresentationRequests
import cc.noharry.agent.appserver.protocol.PresentationState
import cc.noharry.agent.appserver.protocol.TakenResult
import cc.noharry.agent.appserver.protocol.client.AppClient as ProtocolAppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcRequest
import cc.noharry.agent.appserver.protocol.jsonrpc.paramsOf
import cc.noharry.agent.appserver.protocol.jsonrpc.resultOf
import cc.noharry.bothy.app.BuildConfig
import cc.noharry.bothy.protocol.BothyPresentationRequests
import cc.noharry.bothy.protocol.WakeOrigin
import cc.noharry.bothy.server.server.BothyServer
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonElement

/**
 * The app's own connection to the server, from the process's start: it presents the assistant on this screen as the
 * server asks ([PresentationRequests]: bring the overlay up, open or fold its card, take a wake, show a plan coming due,
 * draw Android Use) and tells the server how the assistant stands ([report]) and what changed in the app around it.
 * Everything runs on the main thread.
 */
internal object HostConnection {
    private const val CLIENT_NAME = "host"
    private const val TAG = "HostConnection"

    private val main = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
            Log.w(TAG, "host connection coroutine failed: ${error.javaClass.simpleName}", error)
        },
    )
    private val reported = MutableStateFlow(PresentationState())
    @Volatile private var connected = CompletableDeferred<ProtocolAppClient>()
    private var activeClient: ProtocolAppClient? = null
    private var sessionJob: Job? = null

    fun start(app: Application) {
        sessionJob?.cancel()
        activeClient?.close()
        if (connected.isCompleted) connected = CompletableDeferred()
        val pending = connected
        val client = ProtocolAppClient(
            channel = BothyServer.connect(app),
            scope = main,
            onServerRequest = { request -> handlePresentationRequest(app, request) },
            onError = { error -> Log.w(TAG, error.message.orEmpty()) },
        )
        activeClient = client
        sessionJob = main.launch {
            launch(start = CoroutineStart.UNDISPATCHED) { client.notifications.collect { shown(app, it) } }
            try {
                client.initialize(
                    InitializeParams(
                        clientName = CLIENT_NAME,
                        clientVersion = BuildConfig.VERSION_NAME,
                        capabilities = setOf("presentation"),
                    ),
                )
            } catch (refused: JsonRpcException) {
                Log.w(TAG, "host handshake failed: ${refused.message}")
                return@launch
            }
            pending.complete(client)
            reported.collect { client.notify(PresentationReports.STATE, it) }
        }
    }

    /** How the assistant stands changed: the server hears the whole of it. Any thread. */
    fun report(change: PresentationState.() -> PresentationState) = reported.update(change)

    /** The screens' language changed: what the server words in it follows. */
    fun languageChanged() {
        main.launch {
            runCatching { connected.await().request(FeatureRequests.LANGUAGE_CHANGED, Empty) }
                .onFailure { Log.w(TAG, "languageChanged failed: ${it.message}") }
        }
    }

    private suspend fun handlePresentationRequest(app: Application, request: JsonRpcRequest): JsonElement = when (request.method) {
        PresentationRequests.ENSURE_RUNNING.name ->
            resultOf(PresentationRequests.ENSURE_RUNNING, OverlayControl.ensureRunning(app))
        PresentationRequests.START.name -> {
            val params = request.paramsOf(PresentationRequests.START)
            resultOf(PresentationRequests.START, PresentResult(OverlayControl.start(app, params.open)))
        }
        PresentationRequests.CARD.name -> {
            val params = request.paramsOf(PresentationRequests.CARD)
            resultOf(PresentationRequests.CARD, PresentResult(OverlayControl.apply(app, params.command)))
        }
        PresentationRequests.WAKE.name -> {
            val wake = request.paramsOf(PresentationRequests.WAKE)
            val taken = WakeOrigin.entries.any { it.name == wake.origin && OverlayControl.wake(it) }
            resultOf(PresentationRequests.WAKE, TakenResult(taken))
        }
        BothyPresentationRequests.PREVIEW_MASCOT.name -> {
            val params = request.paramsOf(BothyPresentationRequests.PREVIEW_MASCOT)
            resultOf(BothyPresentationRequests.PREVIEW_MASCOT, TakenResult(OverlayControl.previewMascot(params.name)))
        }
        PresentationRequests.ANDROID_USE_BEGIN.name ->
            resultOf(PresentationRequests.ANDROID_USE_BEGIN, androidUse { done -> begin(done) })
        PresentationRequests.ANDROID_USE_POINT.name -> {
            val p = request.paramsOf(PresentationRequests.ANDROID_USE_POINT)
            resultOf(PresentationRequests.ANDROID_USE_POINT, androidUse { done -> point(p.x, p.y, p.press, done) })
        }
        PresentationRequests.ANDROID_USE_DRAG.name -> {
            val p = request.paramsOf(PresentationRequests.ANDROID_USE_DRAG)
            resultOf(PresentationRequests.ANDROID_USE_DRAG, androidUse { done -> drag(p.fromX, p.fromY, p.toX, p.toY, p.durationMs, done) })
        }
        PresentationRequests.ANDROID_USE_HIDE.name ->
            resultOf(PresentationRequests.ANDROID_USE_HIDE, androidUse { done -> hide(done) })
        else -> throw JsonRpcException(JsonRpcErrorCodes.METHOD_NOT_FOUND, "Unhandled host request '${request.method}'.")
    }

    private fun shown(app: Application, notification: JsonRpcNotification) {
        when (notification.method) {
            PresentationNotifications.PLAN_DUE.name -> OverlayControl.planDue(app, notification.paramsOf(PresentationNotifications.PLAN_DUE))
            PresentationNotifications.PLAN_RAN.name ->
                notification.paramsOf(PresentationNotifications.PLAN_RAN).let { OverlayControl.planRan(it.planId, it.outcome) }
            PresentationNotifications.ANDROID_USE_REVEAL.name -> OverlayControl.androidUse?.reveal()
        }
    }

    /** Android Use on the running overlay, answered once it is shown; at once when no overlay is up. */
    private suspend fun androidUse(call: AndroidUseOverlay.(done: () -> Unit) -> Unit): Empty {
        val overlay = OverlayControl.androidUse ?: return Empty
        suspendCancellableCoroutine { waiting -> overlay.call { if (waiting.isActive) waiting.resume(Unit) } }
        return Empty
    }
}
