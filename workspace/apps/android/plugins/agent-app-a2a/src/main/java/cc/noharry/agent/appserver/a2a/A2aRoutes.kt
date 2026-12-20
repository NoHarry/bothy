package cc.noharry.agent.appserver.a2a

import android.content.Context
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.TextResult
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

internal fun buildA2aRoutes(context: Context, pluginId: String, localServer: Boolean): List<ExtensionRoute> {
    val app = context.applicationContext ?: context
    return buildList {
        addAll(buildA2aProfileRoutes(app, pluginId))
        addAll(buildA2aClientRoutes(app, pluginId))
        if (localServer) {
            add(route(SettingsRequests.A2A_SERVER_TOKEN.name, pluginId) { _ ->
                val token = withContext(Dispatchers.IO) { A2aServerManager.serverToken(app) }
                ProtocolJson.encodeToJsonElement(TextResult.serializer(), TextResult(token))
            })
        }
    }
}

private fun buildA2aProfileRoutes(app: Context, pluginId: String): List<ExtensionRoute> = listOf(
    route(A2aPlugin.A2A_READ_METHOD, pluginId) { _ ->
        val result = A2aReadResult(
            a2aClients = A2aProfiles.state.value,
            a2aClient = A2aClientConsole.state.copy(inboundFocus = InboundFocus.external.value),
            delegations = A2aDelegations.views.value,
        )
        ProtocolJson.encodeToJsonElement(A2aReadResult.serializer(), result)
    },
    route(SettingsRequests.A2A_PROFILE_SET_ENABLED.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(SettingsRequests.A2A_PROFILE_SET_ENABLED.params, raw ?: JsonObject(emptyMap()))
        A2aProfiles.setEnabled(app, p.id, p.enabled)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(SettingsRequests.A2A_PROFILE_SAVE.name, pluginId) { raw ->
        val d = ProtocolJson.decodeFromJsonElement(SettingsRequests.A2A_PROFILE_SAVE.params, raw ?: JsonObject(emptyMap()))
        val err = A2aProfiles.save(app, d.label, d.moduleId, d.endpoint, d.allowLoopback, d.description, d.token)
        ProtocolJson.encodeToJsonElement(SaveResult.serializer(), SaveResult(err?.let(::text)))
    },
    route(SettingsRequests.A2A_PROFILE_DELETE.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(SettingsRequests.A2A_PROFILE_DELETE.params, raw ?: JsonObject(emptyMap()))
        A2aProfiles.delete(app, p.id)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
)

private fun buildA2aClientRoutes(app: Context, pluginId: String): List<ExtensionRoute> = listOf(
    route(FeatureRequests.A2A_CLIENT_SET_ENABLED.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(FeatureRequests.A2A_CLIENT_SET_ENABLED.params, raw ?: JsonObject(emptyMap()))
        A2aClientConsole.setEnabled(app, p.on)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(FeatureRequests.A2A_CLIENT_SET_SPEAK_EXTERNAL.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(FeatureRequests.A2A_CLIENT_SET_SPEAK_EXTERNAL.params, raw ?: JsonObject(emptyMap()))
        A2aClientConsole.setSpeakExternal(app, p.on)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(FeatureRequests.A2A_CLIENT_SEND.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(FeatureRequests.A2A_CLIENT_SEND.params, raw ?: JsonObject(emptyMap()))
        A2aClientConsole.send(app, p.text, p.source)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(FeatureRequests.A2A_CLIENT_STEER.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(FeatureRequests.A2A_CLIENT_STEER.params, raw ?: JsonObject(emptyMap()))
        A2aClientConsole.steer(app, p.text, p.source)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(FeatureRequests.A2A_CLIENT_ANSWER.name, pluginId) { raw ->
        val p = ProtocolJson.decodeFromJsonElement(FeatureRequests.A2A_CLIENT_ANSWER.params, raw ?: JsonObject(emptyMap()))
        A2aClientConsole.answer(app, p.questionId, p.text, p.source)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(FeatureRequests.A2A_CLIENT_CANCEL.name, pluginId) { _ ->
        A2aClientConsole.cancel(app)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    route(FeatureRequests.A2A_CLIENT_NEW_CONVERSATION.name, pluginId) { _ ->
        A2aClientConsole.newConversation(app)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
)

private fun route(
    method: String,
    ownerId: String,
    block: suspend (kotlinx.serialization.json.JsonElement?) -> kotlinx.serialization.json.JsonElement,
): ExtensionRoute = ExtensionRoute(method = method, ownerId = ownerId, requiresInteractive = false, handler = ExtensionRpcHandler { raw, _ -> block(raw) })
