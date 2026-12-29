@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.spi.ToolCallContext
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BothyWorkspacePluginTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val ctx = ToolCallContext(sessionId = "s-bws", runId = "r-bws", requestId = "q-bws")

    @Test
    fun basicWorkspaceToolsWorkAndHonorToggles() = runBlocking {
        val initial = loadBothyBasicTools(context)
        assertEquals(listOf("list_dir", "read_file", "grep", "write_file", "edit_file"), initial.map { it.name })
        assertTrue(initial.all { it.enabled })

        val provider = VirtualWorkspaceToolProvider(
            adapterProvider = { buildBothyWorkspaceAdapter(context) },
            enabledToolsProvider = { enabledBothyBasicToolNames(context) },
        )

        val writeRes = provider.callTool("write_file", """{"path":"/workspace/sample.txt","content":"line1\nhello android\n"}""", ctx)
        assertTrue(writeRes.success)

        val readRes = provider.callTool("read_file", """{"path":"/workspace/sample.txt"}""", ctx)
        assertTrue(readRes.success)
        assertTrue(Json.parseToJsonElement(readRes.resultJson).jsonObject["content"]!!.jsonPrimitive.content.contains("2: hello android"))

        val grepRes = provider.callTool("grep", """{"pattern":"android","path":"/workspace"}""", ctx)
        assertTrue(grepRes.success)
        val grepObj = Json.parseToJsonElement(grepRes.resultJson).jsonObject
        assertTrue(grepObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, grepObj["matches"]!!.jsonArray.size)

        setBothyBasicTool(context, "write_file", false)
        assertFalse(loadBothyBasicTools(context).first { it.name == "write_file" }.enabled)
        assertFalse(provider.callTool("write_file", """{"path":"/workspace/sample.txt","content":"blocked"}""", ctx).success)
        setBothyBasicTool(context, "write_file", true)
    }
}
