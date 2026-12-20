package cc.noharry.agent.appserver.plans

import android.content.Context
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

internal fun buildPlanRoutes(context: Context, pluginId: String): List<ExtensionRoute> {
    val app = context.applicationContext ?: context
    return listOf(
        ExtensionRoute(
            method = PlansPlugin.PLANS_READ_METHOD,
            ownerId = pluginId,
            requiresInteractive = false,
            handler = ExtensionRpcHandler { _, _ ->
                val plans = withContext(Dispatchers.IO) { PlanRunner.loadPlans() }
                val res = PlansReadResult(plans = plans, history = PlanRunner.history.value, feeds = PlanWatcher.states.value)
                ProtocolJson.encodeToJsonElement(PlansReadResult.serializer(), res)
            },
        ),
        ExtensionRoute(
            method = FeatureRequests.PLAN_SET_ENABLED.name,
            ownerId = pluginId,
            requiresInteractive = false,
            handler = ExtensionRpcHandler { raw, _ ->
                val params = ProtocolJson.decodeFromJsonElement(FeatureRequests.PLAN_SET_ENABLED.params, raw ?: JsonObject(emptyMap()))
                withContext(Dispatchers.IO) { PlanRunner.setEnabled(app, params.id, params.enabled) }
                ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
            },
        ),
        ExtensionRoute(
            method = FeatureRequests.PLAN_DELETE.name,
            ownerId = pluginId,
            requiresInteractive = false,
            handler = ExtensionRpcHandler { raw, _ ->
                val params = ProtocolJson.decodeFromJsonElement(FeatureRequests.PLAN_DELETE.params, raw ?: JsonObject(emptyMap()))
                withContext(Dispatchers.IO) { PlanRunner.delete(app, params.id) }
                ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
            },
        ),
        ExtensionRoute(
            method = FeatureRequests.PLAN_CREATE.name,
            ownerId = pluginId,
            requiresInteractive = false,
            handler = ExtensionRpcHandler { raw, _ ->
                val draft = ProtocolJson.decodeFromJsonElement(FeatureRequests.PLAN_CREATE.params, raw ?: JsonObject(emptyMap()))
                val refused = withContext(Dispatchers.IO) { PlanRunner.create(app, draft).exceptionOrNull() }
                val res = SaveResult(refused?.let { Finding(FindingCode.PLANS_PROBLEM_NOT_SAVED.name) })
                ProtocolJson.encodeToJsonElement(SaveResult.serializer(), res)
            },
        ),
    )
}
