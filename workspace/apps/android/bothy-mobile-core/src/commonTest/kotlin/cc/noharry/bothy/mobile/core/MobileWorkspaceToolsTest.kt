package cc.noharry.bothy.mobile.core

import cc.noharry.agent.kit.workspace.VirtualWorkspaceToolProvider
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.session.TurnId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class MobileWorkspaceToolsTest {
    private val ctx = ToolCallContext(sessionId = "s-mws", runId = "r-mws", requestId = "q-mws", origin = null, turnId = TurnId("t-1"))

    @Test
    fun mobileFrontierExposesAlignedWorkspaceBasicToolsAndEnforcesPlanMode() = runTest {
        var planMode = false
        val plugin = MobileFrontierPlugin(planModeSupplier = { planMode })
        val wrapped = MobilePlanModeToolProvider(plugin.workspaceProvider) { planMode }

        val names = wrapped.listTools().map { it.name }.toSet()
        assertEquals(VirtualWorkspaceToolProvider.ALL_TOOL_NAMES, names)

        val wrote = wrapped.callTool("write_file", """{"path":"/workspace/note.txt","content":"alpha\nbeta needle\n"}""", ctx)
        assertTrue(wrote.success)

        val grepped = wrapped.callTool("grep", """{"pattern":"needle","path":"/workspace"}""", ctx)
        assertTrue(grepped.success)
        assertEquals(1, Json.parseToJsonElement(grepped.resultJson).jsonObject["matches"]!!.jsonArray.size)

        val edited = wrapped.callTool("edit_file", """{"path":"/workspace/note.txt","old_string":"needle","new_string":"found"}""", ctx)
        assertTrue(edited.success)

        planMode = true
        val readInPlan = wrapped.callTool("read_file", """{"path":"/workspace/note.txt"}""", ctx)
        assertTrue(readInPlan.success)
        assertTrue(Json.parseToJsonElement(readInPlan.resultJson).jsonObject["content"]!!.jsonPrimitive.content.contains("beta found"))

        val grepInPlan = wrapped.callTool("grep", """{"pattern":"found","path":"/workspace"}""", ctx)
        assertTrue(grepInPlan.success)

        val blockedWrite = wrapped.callTool("write_file", """{"path":"/workspace/note.txt","content":"nope"}""", ctx)
        assertFalse(blockedWrite.success)
        assertEquals(MobilePlanMode.ERROR_CODE, Json.parseToJsonElement(blockedWrite.resultJson).jsonObject["code"]!!.jsonPrimitive.content)

        val blockedEdit = wrapped.callTool("edit_file", """{"path":"/workspace/note.txt","old_string":"found","new_string":"x"}""", ctx)
        assertFalse(blockedEdit.success)
        assertEquals(MobilePlanMode.ERROR_CODE, Json.parseToJsonElement(blockedEdit.resultJson).jsonObject["code"]!!.jsonPrimitive.content)
    }
}
