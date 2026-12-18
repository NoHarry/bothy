package cc.noharry.bothy.server.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.device.appserver.DEVICE_MEDIA_TOOL_SERVER
import cc.noharry.bothy.protocol.BothyFindingCode
import cc.noharry.bothy.server.mcp.DEBUG_MCP_PROVIDER_TOOLS_JSON
import cc.noharry.bothy.server.mcp.setMcpServerEnabled
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "zh")
class ToolCatalogCheckTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun eachSourceIsCountedAndGroupedTheWayThePromptListsIt() = runBlocking {
        setMcpServerEnabled(context, DEBUG_MCP_PROVIDER_TOOLS_JSON, true)
        setMcpServerEnabled(context, DEVICE_MEDIA_TOOL_SERVER, false)

        val result = checkToolCatalog(context)

        val parts = result.finding!!.more
        val toolsJson = parts[0].more.single { it.args == listOf("Tools JSON") }.more.single()
        assertEquals(BothyFindingCode.TOOLS_COUNT.name, toolsJson.code)
        assertEquals(5, toolsJson.count)
        val groups = parts[1]
        assertEquals(BothyFindingCode.TOOLS_GROUPS.name, groups.code)
        assertEquals(1, groups.count)
        assertEquals(listOf("tools_json", "5"), groups.more.single().more.single().args)
    }
}
