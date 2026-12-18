package cc.noharry.bothy.app.frontend

import androidx.compose.runtime.compositionLocalOf
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.protocol.BothyState

/** What sends a screen's requests to the server: a front end's connection ([FrontEndClient]), or a test's stand-in. */
internal interface ServerSender {
    fun <P, R> send(method: RequestMethod<P, R>, params: P, onRefused: (JsonRpcException) -> Unit = {}, onAnswer: (R) -> Unit = {})
}

/** The server as a screen's composables reach it: the [state] to draw, and [send] to ask it for something. */
internal class ServerAccess(val state: BothyState, private val client: ServerSender?) {
    fun <P, R> send(method: RequestMethod<P, R>, params: P, onRefused: (JsonRpcException) -> Unit = {}, onAnswer: (R) -> Unit = {}) {
        client?.send(method, params, onRefused, onAnswer)
    }
}

/** Provided at a screen's root: settings panes read what they show from it and save through it. */
internal val LocalServer = compositionLocalOf { ServerAccess(BothyState(connected = false), null) }
