package cc.noharry.agent.appserver.plans

import android.content.Context
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.server.RouteModule
import cc.noharry.agent.appserver.server.isStorageFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The plans page's requests: every mutation answers after its host-log fact is durable, off the main thread.
 */
fun planRoutes(context: Context): RouteModule {
    val app = context.applicationContext
    return RouteModule {
        on(FeatureRequests.PLAN_SET_ENABLED) { params -> withContext(Dispatchers.IO) { PlanRunner.setEnabled(app, params.id, params.enabled); Empty } }
        on(FeatureRequests.PLAN_DELETE) { params -> withContext(Dispatchers.IO) { PlanRunner.delete(app, params.id); Empty } }
        on(FeatureRequests.PLAN_CREATE) { draft ->
            val refused = withContext(Dispatchers.IO) { PlanRunner.create(app, draft).exceptionOrNull() }
            // A plan the full storage refused says so: answered STORAGE_FAILED, which the app words, not "not saved" (N5).
            if (refused != null && isStorageFailure(refused)) throw refused
            SaveResult(refused?.let { Finding(FindingCode.PLANS_PROBLEM_NOT_SAVED.name) })
        }
    }
}
