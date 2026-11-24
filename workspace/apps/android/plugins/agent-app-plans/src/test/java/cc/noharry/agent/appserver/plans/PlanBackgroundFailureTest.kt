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
                    override fun follow(listener: (String?, S) -> Unit): AutoCloseable {
                        notify = { listener(null, projection.initial()) }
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

    @Test fun aRefreshTheStorageRefusesIsReportedForTheScreenNotOnlyLogged() = runBlocking {
        host.startAll()
        val reported = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Throwable>>()
        val full = java.io.IOException("write failed: ENOSPC (No space left on device)")
        val reject = AtomicBoolean()
        var notify: (() -> Unit)? = null
        val facts = object : PluginFacts by ctx.facts {
            override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> {
                val base = ctx.facts.projection(projection)
                return object : FactView<S> by base {
                    override suspend fun host(): S = if (reject.compareAndSet(true, false)) throw full else base.host()
                    override fun follow(listener: (String?, S) -> Unit): AutoCloseable {
                        notify = { listener(null, projection.initial()) }
                        return AutoCloseable {}
                    }
                }
            }
        }
        PlanRunner.start(object : PluginContext by ctx {
            override val facts = facts
            override fun reportFailure(where: String, error: Throwable) { reported += where to error }
        })
        PlanRunner.loadPlans()
        withTimeout(5000) { while (reported.isEmpty()) {
            reject.set(true)
            requireNotNull(notify).invoke()
            delay(10)
        } }
        assertEquals("plans refresh" to full, reported.first())
    }
}
