@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)
package cc.noharry.agent.appserver.memory

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.spi.ToolCallContext
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MemoryToolFactOrderingTest {
    @Test fun aSuccessfulMemoryResultCannotOvertakeItsDurableChangedFact() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        lateinit var ctx: PluginContext
        val host = PluginHost(app, listOf(object : AppServerPlugin {
            override val id = "memory"
            override fun apply(context: PluginContext) { ctx = context; MemoryPlugin().apply(context) }
        }), object : PluginSwitches {
            private var enabled = true
            override fun isOn(id: String) = enabled
            override fun set(id: String, on: Boolean) { enabled = on }
        })
        host.startAll()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var committed = false
        val facts = object : PluginFacts by ctx.facts {
            override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long {
                assertEquals("origin", threadId)
                assertEquals("changed", kind)
                assertFalse(body.containsKey("content"))
                entered.complete(Unit)
                release.await()
                return ctx.facts.append(threadId, kind, body, key).also { committed = true }
            }
        }
        try {
            val provider = UserMemoryToolProvider(app, facts)
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                provider.callTool("user_memory", """{"action":"remember","category":"other","content":"Fixture preference"}""", ToolCallContext("origin", "attempt", "turn"))
            }
            withTimeout(5000) { entered.await() }
            assertFalse("The result must wait for its fact append", result.isCompleted)
            release.complete(Unit)
            assertTrue(withTimeout(5000) { result.await() }.success)
            assertTrue(committed)
        } finally { release.complete(Unit); host.setEnabled("memory", false); AppServerTesting.reset() }
    }
}
