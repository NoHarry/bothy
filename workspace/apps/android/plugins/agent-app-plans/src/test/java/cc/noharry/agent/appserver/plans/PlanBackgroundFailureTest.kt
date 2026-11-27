@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.spi.LogProjection
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PlanBackgroundFailureTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var ctx: PluginContext
    private val host = PluginHost(app, listOf(object : AppServerPlugin {
        override val id = "plans"
        override fun apply(context: PluginContext) { ctx = context }
    }))

    @After fun close() { PlanRunner.stop(app); host.setEnabled("plans", false); AppServerTesting.reset() }

    @Test fun aProjectionRefreshDuringStoreCloseDoesNotCrashTheProcess() = runBlocking {
        host.startAll()
        val reject = AtomicBoolean()
        var notify: (() -> Unit)? = null
        val facts = object : PluginFacts by ctx.facts {
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val base = ctx.facts.projection(projection)
                return object : FactView<S> by base {
                    override suspend fun host(): S {
                        if (reject.compareAndSet(true, false)) throw java.io.IOException("fixture store closing")
                        return base.host()
                    }
                    // The plans follow the host stream alone.
                    override fun followHost(listener: (S) -> Unit): AutoCloseable {
                        notify = { listener(projection.initial()) }
                        return AutoCloseable {}
                    }
                }
            }
        }
        PlanRunner.start(object : PluginContext by ctx { override val facts = facts })
        PlanRunner.loadPlans()
        ShadowLog.clear()
        withTimeout(5000) { while (ShadowLog.getLogsForTag(PLAN_LOG_TAG).none { it.msg.startsWith("refresh failed:") }) {
            reject.set(true)
            requireNotNull(notify).invoke()
            delay(10)
        } }
        requireNotNull(notify).invoke()
        assertTrue(PlanRunner.loadPlans().isEmpty())
    }

    @Test fun aPlanTheStorageRefusesIsAnsweredAsAStorageFailureNotAsNotSaved() = runBlocking {
        host.startAll()
        // The device's own failure underneath, as a full disk gives it (the SDK knows storage by type, not by text).
        val full = IllegalStateException("STORAGE_FAILED: the log could not be written or read. The log could not be committed.",
            java.io.IOException("write failed: ENOSPC (No space left on device)"))
        val facts = object : PluginFacts by ctx.facts {
            override suspend fun append(threadId: String?, kind: String, body: kotlinx.serialization.json.JsonObject, key: String?): Long = throw full
        }
        PlanRunner.start(object : PluginContext by ctx { override val facts = facts })
        val routes = HashMap<String, suspend (Any?) -> Any?>()
        val table = object : RouteTable {
            @Suppress("UNCHECKED_CAST")
            override fun <P, R> on(method: cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod<P, R>, block: suspend (P) -> R) {
                routes[method.name] = { params -> block(params as P) }
            }
        }
        with(planRoutes(app)) { table.install() }
        val draft = cc.noharry.agent.appserver.protocol.PlanDraft(
            "tea", "tea time", trigger = cc.noharry.agent.appserver.protocol.PlanTrigger.Once(System.currentTimeMillis() + 3_600_000),
        )
        val answer = runCatching { routes.getValue(cc.noharry.agent.appserver.protocol.FeatureRequests.PLAN_CREATE.name).invoke(draft) }
        assertTrue("answered as a storage failure, not ${answer.getOrNull()}", answer.exceptionOrNull()?.let(::isStorageFailure) == true)
    }

    @Test fun aRefreshTheStorageRefusesIsReportedForTheScreenNotOnlyLogged() = runBlocking {
        host.startAll()
        val reported = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Throwable>>()
        val full = java.io.IOException("write failed: ENOSPC (No space left on device)")
        val startupCheck = CompletableDeferred<Job>()
        val reject = AtomicBoolean()
        var notify: (() -> Unit)? = null
        val facts = object : PluginFacts by ctx.facts {
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val base = ctx.facts.projection(projection)
                return object : FactView<S> by base {
                    override suspend fun host(): S {
                        startupCheck.complete(currentCoroutineContext().job)
                        if (reject.compareAndSet(true, false)) throw full
                        return base.host()
                    }
                    // The plans follow the host stream alone.
                    override fun followHost(listener: (S) -> Unit): AutoCloseable {
                        notify = { listener(projection.initial()) }
                        return AutoCloseable {}
                    }
                }
            }
        }
        PlanRunner.start(object : PluginContext by ctx {
            override val facts = facts
            override fun reportFailure(where: String, error: Throwable) { reported += where to error }
        })
        // The fake subscription emits only when notified, so the first read belongs to the startup check.
        withTimeout(5000) { startupCheck.await().join() }
        PlanRunner.loadPlans()
        withTimeout(5000) { while (reported.isEmpty()) {
            reject.set(true)
            requireNotNull(notify).invoke()
            delay(10)
        } }
        assertEquals("plans refresh" to full, reported.first())
    }
}
