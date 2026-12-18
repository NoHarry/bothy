package cc.noharry.bothy.app.frontend

import android.content.Context
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcException
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import cc.noharry.bothy.protocol.BothyState

/**
 * The connection for what talks to the server without a screen of its own: receivers a head unit or adb sends to,
 * the onboarding. Opened on first use and kept for the process, as the server is.
 */
internal object AppClient {
    private const val CLIENT_NAME = "app"

    @Volatile private var front: FrontEndClient? = null

    fun state(context: Context): BothyState = connection(context).state

    fun <P, R> send(
        context: Context,
        method: RequestMethod<P, R>,
        params: P,
        onRefused: (JsonRpcException) -> Unit = {},
        onAnswer: (R) -> Unit = {},
    ) = connection(context).send(method, params, onRefused, onAnswer)

    fun createSession(context: Context) = connection(context).createSession()

    fun startTurn(context: Context, text: String) = connection(context).startTurn(text)

    private fun connection(context: Context): FrontEndClient = front ?: synchronized(this) {
        front ?: FrontEndClient(context.applicationContext, CLIENT_NAME).also {
            it.start {}
            front = it
        }
    }
}
