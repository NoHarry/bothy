@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.app.trajectory

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.runtime.android.AndroidAgentRuntime
import cc.noharry.agent.spi.SessionEventQuery
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Public log API acceptance in the host app. Gateway cold-read/clear races live in the SDK's instrumented suite. */
@RunWith(AndroidJUnit4::class)
class TrajectoryColdReadDeviceTest {
    @Test fun canonicalLogReopensAndKeepsThreadsIsolated() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.noBackupFilesDir, "trajectory-public-${UUID.randomUUID()}")
        val model = object : ModelClient {
            override fun complete(request: ModelRequest) = flowOf(
                ModelEvent.ToolCall("finish", "finish", """{"response":"done","outcome":"success"}"""), ModelEvent.Completed,
            )
        }
        try {
            val writer = AndroidAgentRuntime.builder(context).storage(root).model(model).buildAsync()
            val before = try {
                writer.startThread(ThreadOptions(threadId = "first")).run("hello", TurnOptions(turnId = "turn-first"))
                writer.startThread(ThreadOptions(threadId = "second")).run("hello", TurnOptions(turnId = "turn-second"))
                writer.diagnostics.replaySessionEvents("first", "turn-first")
            } finally { writer.closeAndJoin() }
            val reader = AndroidAgentRuntime.builder(context).storage(root).model(model).buildAsync()
            try {
                assertEquals(before, reader.diagnostics.replaySessionEvents("first", "turn-first"))
                assertTrue(before.all { it.schemaVersion == 3 && it.threadId == "first" })
                assertTrue(before.any { it.type == SessionEventType.RUN_FINISHED })
                assertTrue(reader.diagnostics.querySessionEvents(SessionEventQuery("first", turnId = "turn-second")).isEmpty())
                assertTrue(reader.diagnostics.logStatus("first").durable)
                reader.deleteThread("first")
                assertTrue(reader.diagnostics.replaySessionEvents("first", "turn-first").isEmpty())
                assertTrue(reader.diagnostics.replaySessionEvents("second", "turn-second").isNotEmpty())
            } finally { reader.closeAndJoin() }
        } finally { root.deleteRecursively() }
    }
}
