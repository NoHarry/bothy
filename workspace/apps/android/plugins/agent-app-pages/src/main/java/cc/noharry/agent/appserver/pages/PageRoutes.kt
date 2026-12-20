package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.PageReadParams
import cc.noharry.agent.appserver.protocol.PageReadResult
import cc.noharry.agent.appserver.protocol.PageRequests
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Canonical extension routes for drawn pages (`pages/read` and `app/inFront`). */
@ExperimentalAppServerApi
fun pageExtensionRoutes(
    app: Context,
    log: PageLog? = null,
    appInFront: AtomicBoolean = AtomicBoolean(true),
    ownerId: String = PagesPlugin.PLUGIN_ID,
): List<ExtensionRoute> = listOf(
    ExtensionRoute(PageRequests.READ.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(PageReadParams.serializer(), requireNotNull(raw))
        val html = withContext(Dispatchers.IO) { readDrawnPage(app, params.reference) ?: log?.readDurable(params.reference) }
        ProtocolJson.encodeToJsonElement(PageReadResult.serializer(), PageReadResult(html))
    },
    ExtensionRoute(FeatureRequests.APP_IN_FRONT.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), requireNotNull(raw))
        appInFront.set(params.on)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
)
