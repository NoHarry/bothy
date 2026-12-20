package cc.noharry.bothy.client

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcNotification
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.state.ApprovalSessionKey
import cc.noharry.bothy.client.state.BothyState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class StateReducerTest {
    @Test
    fun itemStreamingAndBackgroundSessionIsolation() {
        var state = initialFocusedState()
        assertEquals("s1", state.focusedSessionId)
        assertEquals(1, state.items.size)

        state = state.applyNotification(itemStartedNote("s1", "a-2", "Hel", status = "IN_PROGRESS"))
        state = state.applyNotification(itemDeltaNote("s1", "a-2", "lo!"))
        assertEquals("Hello!", (state.items[1] as MessageItem).content)
        assertEquals(RunActivity.WORKING, state.activity)

        state = state.applyNotification(itemStartedNote("s-background", "bg-1", "background"))
        assertEquals(2, state.items.size)

        state = state.applyNotification(
            JsonRpcNotification(
                method = "item/invalidated",
                params = buildJsonObject {
                    put("sessionId", "s1")
                    put("itemIds", buildJsonArray { add(JsonPrimitive("a-2")) })
                },
            ),
        )
        assertEquals(1, state.items.size)
    }

    @Test
    fun tracksApprovalsQuestionsAndConfigChanges() {
        var state = BothyState.fromInitialize(
            ProtocolJson.decodeFromJsonElement(InitializeResult.serializer(), sampleInitializeResult()),
            sessions = listOf(
                ProtocolJson.decodeFromJsonElement(SessionSummaryDto.serializer(), sampleSessionSummary("s1")),
            ),
        )
        val approval = ApprovalRequestParams(
            sessionId = "s1",
            turnId = "turn-1",
            approvalId = "ap-1",
            callId = "call-1",
            tool = "createOrder",
            argumentsJson = """{"sku":"coffee"}""",
            domain = "commerce",
            reason = "Needs confirmation",
        )
        state = state.copy(reverseApprovals = mapOf(approval.approvalId to approval))
        assertEquals(1, state.pendingApprovals.size)
        assertEquals("ap-1", state.nextApprovalModal?.pendingId)

        state = applyApprovalResolvedAndQuestion(state)
        assertTrue(state.pendingApprovals.isEmpty())
        assertTrue(state.isApprovalTerminal("ap-1"))
        assertEquals(1, state.questionCards.size)
        assertEquals("Which size?", state.questionCards.single().question.title)

        state = state.applyNotification(
            JsonRpcNotification(
                method = "config/changed",
                params = buildJsonObject {
                    put("snapshot", sampleConfigSnapshot(approvalMode = "APPROVE_ALL", reasoningEffort = "xhigh"))
                },
            ),
        )
        assertEquals(ConfirmationMode.ALLOW_ALL_SESSION, state.confirmationMode)
        assertEquals("xhigh", state.reasoningEffort)
    }

    @Test
    fun tracksTurnLifecycleAndUsage() {
        var state = initialFocusedState()
        state = state.applyNotification(
            JsonRpcNotification("turn/started", buildJsonObject { put("sessionId", "s1"); put("turnId", "t-1") }),
        )
        assertTrue(state.isRunning)
        assertEquals(RunActivity.THINKING, state.activity)

        state = state.applyNotification(
            JsonRpcNotification(
                method = "usage/updated",
                params = buildJsonObject {
                    put("sessionId", "s1")
                    put("usage", buildJsonObject { put("inputTokens", 120); put("outputTokens", 30); put("cacheReadTokens", 60) })
                },
            ),
        )
        assertEquals(150, state.tokenUsage.totalTokens)
        assertEquals(1L, state.usageRevision)

        state = state.applyNotification(
            JsonRpcNotification(
                method = "turn/failed",
                params = buildJsonObject { put("sessionId", "s1"); put("turnId", "t-1"); put("errorMessage", "Network timeout") },
            ),
        )
        assertFalse(state.isRunning)
        assertEquals(RunActivity.IDLE, state.activity)
        val last = state.items.last() as MessageItem
        assertEquals(TranscriptRole.ERROR, last.role)
        assertEquals("Network timeout", last.content)
    }

    @Test
    fun tracksInteractionRequestedAndResolved() {
        var state = initialFocusedState()
        state = state.applyNotification(
            JsonRpcNotification(
                method = "interaction/requested",
                params = buildJsonObject {
                    put(
                        "request",
                        buildJsonObject {
                            put("interactionId", "int-1")
                            put("sessionId", "s1")
                            put("mode", "form")
                            put("message", "Enter API token")
                        },
                    )
                },
            ),
        )
        assertEquals("int-1", state.nextInteractionModal?.interactionId)
        state = state.applyNotification(
            JsonRpcNotification(
                method = "interaction/resolved",
                params = buildJsonObject { put("interactionId", "int-1"); put("sessionId", "s1"); put("decision", "accept") },
            ),
        )
        assertEquals(null, state.nextInteractionModal)
    }

    @Test
    fun pendingApprovalsRoutesThroughResolveApprovalContextOnContradictionAndTerminalTool() {
        val base = initialFocusedState()
        val req = ApprovalRequestParams(
            sessionId = "s1",
            turnId = "turn-1",
            approvalId = "ap-check",
            callId = "call-1",
            tool = "run_shell",
            argumentsJson = """{"cmd":"ls"}""",
            domain = "shell",
            reason = "Shell command requires approval",
        )
        val withApproval = base.copy(scopedReverseApprovals = mapOf(ApprovalSessionKey("s1", "ap-check") to req))

        val contradicting = withApproval.copy(items = listOf(toolRow("""{"cmd":"rm -rf /"}""", ToolCallStatus.RUNNING)))
        assertFalse(contradicting.pendingApprovals.single().hasEssentialContext)

        val terminalTool = withApproval.copy(items = listOf(toolRow("""{"cmd":"ls"}""", ToolCallStatus.DONE)))
        assertFalse(terminalTool.pendingApprovals.single().hasEssentialContext)

        val matchingTool = withApproval.copy(items = listOf(toolRow("""{"cmd":"ls"}""", ToolCallStatus.RUNNING)))
        assertTrue(matchingTool.pendingApprovals.single().hasEssentialContext)
    }

    private fun toolRow(argsJson: String, status: ToolCallStatus) = ToolCallItem(
        id = 10L,
        toolCallId = "call-1",
        toolName = "run_shell",
        argumentsJson = argsJson,
        status = status,
    )

    private fun itemStartedNote(sessionId: String, itemId: String, text: String, status: String = "COMPLETED") =
        JsonRpcNotification(
            method = "item/started",
            params = buildJsonObject {
                put("sessionId", sessionId)
                put("item", sampleSessionItem(itemId = itemId, kind = "AGENT_MESSAGE", status = status, text = text))
            },
        )

    private fun itemDeltaNote(sessionId: String, itemId: String, text: String) = JsonRpcNotification(
        method = "item/delta",
        params = buildJsonObject { put("sessionId", sessionId); put("turnId", "turn-1"); put("itemId", itemId); put("text", text) },
    )

    private fun applyApprovalResolvedAndQuestion(state: BothyState): BothyState {
        val afterResolved = state.applyNotification(
            JsonRpcNotification(
                method = "approval/resolved",
                params = buildJsonObject {
                    put("sessionId", "s1")
                    put("turnId", "turn-1")
                    put("approvalId", "ap-1")
                    put("decision", "DENY")
                    put("decidedBy", "client")
                },
            ),
        )
        return afterResolved.applyNotification(
            JsonRpcNotification(
                method = "question/asked",
                params = buildJsonObject {
                    put("sessionId", "s1")
                    put("turnId", "turn-1")
                    put("questionId", "q-1")
                    put("text", "Which size?")
                    put("choices", buildJsonArray { add(JsonPrimitive("Small")); add(JsonPrimitive("Large")) })
                },
            ),
        )
    }

    private fun initialFocusedState(): BothyState {
        val read = ProtocolJson.decodeFromJsonElement(
            SessionReadResult.serializer(),
            sampleSessionRead(
                summary = sampleSessionSummary(sessionId = "s1"),
                items = listOf(sampleSessionItem(itemId = "u-1", kind = "USER_MESSAGE", text = "Hi")),
            ),
        )
        return BothyState.fromInitialize(
            ProtocolJson.decodeFromJsonElement(InitializeResult.serializer(), sampleInitializeResult()),
            sessions = listOf(read.summary),
            focusedRead = read,
        )
    }
}
