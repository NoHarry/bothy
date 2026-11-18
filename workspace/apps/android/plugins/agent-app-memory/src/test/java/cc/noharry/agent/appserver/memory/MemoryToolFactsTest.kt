@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.memory

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.runtime.RunFacts
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MemoryToolFactsTest {
    @Test fun successfulToolChangesAreDurableBeforeTheirResultWhilePageEditsStayInThePersonalBook() = runBlocking {
        val app: Application = ApplicationProvider.getApplicationContext()
        val host = PluginHost(app, listOf(MemoryPlugin()), object : PluginSwitches {
            private var enabled = true
            override fun isOn(id: String) = enabled
            override fun set(id: String, on: Boolean) { enabled = on }
        })
        host.startAll()
        val provider = host.additions.runTools.single()(RunFacts(app, "", false, false, emptySet(), threadId = "origin")).single()
        val call = ToolCallContext("origin", "attempt", "turn")
        try {
            val result = provider.callTool("user_memory", """{"action":"remember","category":"other","content":"Fixture preference"}""", call)
            assertTrue(result.success)
            val id = Json.parseToJsonElement(result.resultJson).jsonObject.getValue("id").jsonPrimitive.content
            assertTrue(provider.callTool("user_memory", """{"action":"update","id":"$id","content":"Updated fixture"}""", call).success)
            assertTrue(provider.callTool("user_memory", """{"action":"forget","id":"$id"}""", call).success)
            assertFalse(provider.callTool("user_memory", """{"action":"forget","id":"missing"}""", call).success)
            UserMemoryStore.write(app) { it.remember(MemoryCategory.OTHER, "Page fixture", MemorySource.TYPED) }
            val runtime = withContext(Dispatchers.IO) {
                AgentRuntimeBuilder.create().storage(File(app.noBackupFilesDir, "app-server")).buildStore()
            }
            try {
                val events = runtime.diagnostics.querySessionEvents(SessionEventQuery("origin"))
                    .filter { (it.payload as? SessionEventPayload.Fact)?.ns == "memory" }
                assertEquals(3, events.size)
                assertEquals(listOf("remember", "update", "forget"), events.map { ((it.payload as SessionEventPayload.Fact).body as SessionJson.Object).values["op"] }.map { (it as SessionJson.Text).value })
                assertTrue(events.all { (it.payload as SessionEventPayload.Fact).kind == "changed" })
                assertTrue(events.all { "content" !in ((it.payload as SessionEventPayload.Fact).body as SessionJson.Object).values })
                assertTrue(runtime.diagnostics.logStatus("origin").durableSeq >= events.last().seq)
                assertEquals("Page fixture", UserMemoryStore.inUse(app).single().content)
                assertTrue(File(app.filesDir, "user-memory/memories.json").isFile)
            } finally { runtime.closeAndJoin() }
        } finally { host.setEnabled("memory", false); AppServerTesting.reset() }
    }
}
