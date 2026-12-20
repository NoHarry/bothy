package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.bothy.client.protocol.ApprovalItem
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.USER_TURN_LABEL
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.ApprovalEvidence
import cc.noharry.bothy.client.state.approvalArgumentsEqual
import cc.noharry.bothy.client.state.canonicalApprovalStatus
import cc.noharry.bothy.client.state.correlatePrecedingToolCall
import cc.noharry.bothy.client.state.findApprovalAnchorIndex
import cc.noharry.bothy.client.state.formatLosslessJson
import cc.noharry.bothy.client.state.hasValidApprovalArguments
import cc.noharry.bothy.client.state.resolveApprovalContext
import cc.noharry.bothy.client.state.tryParseLosslessJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ApprovalContextTest {
    @Test
    fun losslessJsonPreservesArbitraryPrecisionDecimalEqualityAndFormatting() {
        assertFalse(
            approvalArgumentsEqual(
                """{"id":10000000000000000000001}""",
                """{"id":10000000000000000000002}""",
            ),
        )
        assertTrue(
            approvalArgumentsEqual(
                """{"b": 1e2, "a": -0.0}""",
                """{"a": 0, "b": 100.00}""",
            ),
        )
        assertEquals(
            tryParseLosslessJson("1e" + "9".repeat(25)),
            tryParseLosslessJson("10e" + "9".repeat(24) + "8"),
        )
        assertNotEquals(
            tryParseLosslessJson("""{"k":1,"k":2}"""),
            tryParseLosslessJson("""{"k":2,"k":1}"""),
        )
        val pretty = formatLosslessJson("""{"amount":9007199254740993}""")
        assertTrue("9007199254740993" in pretty)
        assertNull(tryParseLosslessJson("{invalid"))
        assertFalse(hasValidApprovalArguments(null))
        assertFalse(hasValidApprovalArguments(""))
        assertFalse(hasValidApprovalArguments("null"))
        assertTrue(hasValidApprovalArguments("{}"))
    }

    @Test
    fun terminalEvidenceDominatesMonotonically() {
        val evidence = ApprovalEvidence(pendingId = "ap-1")
            .markTerminal(threadId = "s1", status = ConfirmationStatus.DENIED)
            .markTerminal(threadId = "s1", status = ConfirmationStatus.APPROVED)
        assertTrue(evidence.terminal)
        assertEquals(ConfirmationStatus.DENIED, evidence.terminalStatus)
        assertEquals(ConfirmationStatus.DENIED, canonicalApprovalStatus(ConfirmationStatus.PENDING, evidence))
    }

    @Test
    fun correlatePrecedingToolCallRespectsTurnBoundaryAndMarksMultipleActiveAmbiguous() {
        val items = listOf(
            UserMessageItem(id = 1L, label = USER_TURN_LABEL, preview = "go", fullText = "go", turnId = "t1"),
            ToolCallItem(id = 2L, toolCallId = "c1", toolName = "pay", argumentsJson = """{"amt":10}""", status = ToolCallStatus.RUNNING, turnId = "t1"),
            ApprovalItem(id = 3L, pendingId = "ap-1", turnId = "t1"),
        )
        val single = correlatePrecedingToolCall(items, approvalIndex = 2)
        assertEquals("c1", single.matched?.toolCallId)
        assertFalse(single.ambiguous)
        assertTrue(single.turnBoundaryReached)

        val multiActive = listOf(
            items[0],
            items[1],
            ToolCallItem(id = 4L, toolCallId = "c2", toolName = "send", argumentsJson = "{}", status = ToolCallStatus.RUNNING, turnId = "t1"),
            items[2],
        )
        val ambiguous = correlatePrecedingToolCall(multiActive, approvalIndex = 3)
        assertTrue(ambiguous.ambiguous)
        assertNull(ambiguous.matched)
    }

    @Test
    fun resolveApprovalContextPrioritizesLiveAnchor() {
        val historicalApproval = ApprovalItem(id = 10L, pendingId = "ap-1", turnId = "t1")
        val liveTool = sampleTransferTool(status = ToolCallStatus.RUNNING)
        val liveApproval = ApprovalItem(id = 21L, pendingId = "ap-1", turnId = "t2")
        val items = listOf(historicalApproval, liveTool, liveApproval)
        assertEquals(2, findApprovalAnchorIndex(items, "ap-1", historicalItemIds = setOf(10L)))

        val resolved = resolveApprovalContext(
            pendingId = "ap-1",
            threadId = "s1",
            itemId = 21L,
            domain = "finance",
            mode = ConfirmationMode.ASK_EVERY_TIME,
            alwaysAsk = true,
            fromReverseRpc = false,
            threadItems = items,
            historicalItemIds = setOf(10L),
        )
        assertTrue(resolved.hasEssentialContext)
        assertEquals("transfer", resolved.toolName)
        assertEquals("call-live", resolved.toolCallId)
    }

    @Test
    fun resolveApprovalContextRevokesContradictedTerminalTool() {
        val doneTool = sampleTransferTool(status = ToolCallStatus.DONE)
        val liveApproval = ApprovalItem(id = 21L, pendingId = "ap-1", turnId = "t2")
        val prior = ApprovalEvidence(pendingId = "ap-1").withObservedTool(
            toolItemId = 20L,
            toolCallId = "call-live",
            toolName = "transfer",
            argumentsJson = """{"to":"alice"}""",
            fromLive = true,
        )
        val contradicted = resolveApprovalContext(
            pendingId = "ap-1",
            threadId = "s1",
            itemId = 21L,
            domain = "finance",
            mode = ConfirmationMode.ASK_EVERY_TIME,
            alwaysAsk = true,
            fromReverseRpc = true,
            reverseToolName = "transfer",
            reverseArgumentsJson = """{"to":"alice"}""",
            threadItems = listOf(doneTool, liveApproval),
            priorEvidence = prior,
        )
        assertFalse(contradicted.hasEssentialContext)
    }

    private fun sampleTransferTool(status: ToolCallStatus): ToolCallItem = ToolCallItem(
        id = 20L,
        toolCallId = "call-live",
        toolName = "transfer",
        argumentsJson = """{"to":"alice"}""",
        status = status,
        turnId = "t2",
    )
}
