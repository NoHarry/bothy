package cc.noharry.bothy.ui.interactions

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.InteractionFieldKind
import cc.noharry.agent.appserver.protocol.InteractionFieldSpec
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.ApprovalEvidence
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.PendingApproval
import cc.noharry.bothy.ui.threads.displayThreadTitle
import cc.noharry.bothy.ui.threads.groupThreadsByDate
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesignShellLogicTest {
    @Test
    fun groupThreadsByDateBucketsRelativeToTodayStart() {
        val dayMs = 86_400_000L
        val todayStart = 10_000L * dayMs
        val sessions = listOf(
            SessionSummaryDto(sessionId = "s1", title = "Today", updatedAtEpochMillis = todayStart + 1000L),
            SessionSummaryDto(sessionId = "s2", title = "Yesterday", updatedAtEpochMillis = todayStart - 1000L),
            SessionSummaryDto(sessionId = "s3", title = "Week", updatedAtEpochMillis = todayStart - 3L * dayMs),
            SessionSummaryDto(sessionId = "s4", title = "Old", updatedAtEpochMillis = todayStart - 10L * dayMs),
        )
        val groups = groupThreadsByDate(sessions, AppStrings.EN, todayStartMillis = todayStart)
        assertEquals(listOf("today", "yesterday", "last7", "older"), groups.map { it.key })
        assertEquals(listOf("s1"), groups[0].threads.map { it.sessionId })
        assertEquals(listOf("s4"), groups[3].threads.map { it.sessionId })
    }

    @Test
    fun displayThreadTitleAppliesFallbackRules() {
        assertEquals(AppStrings.EN.untitledThread, displayThreadTitle("", AppStrings.EN))
        assertEquals(AppStrings.EN.untitledThread, displayThreadTitle("New session", AppStrings.EN))
        assertEquals(AppStrings.EN.untitledThread, displayThreadTitle("Debug session", AppStrings.EN))
        assertEquals("Trip plan", displayThreadTitle("  Trip plan  ", AppStrings.EN))
    }

    @Test
    fun buildApprovalSummaryExtractsFieldsAndPreservesLosslessJson() {
        val args = """{"command":"ls -la","path":"/tmp/demo","precision":123456789012345678901234567890}"""
        val approval = PendingApproval(
            pendingId = "ap-1",
            threadId = "t-1",
            itemId = 1L,
            mode = ConfirmationMode.ASK_EVERY_TIME,
            domain = "shell",
            toolName = "run_shell",
            argumentsJson = args,
        )
        val state = BothyState(
            approvalEvidence = mapOf("ap-1" to ApprovalEvidence(pendingId = "ap-1", observedRiskLevel = "HIGH")),
            reverseApprovals = mapOf(
                "ap-1" to ApprovalRequestParams(
                    sessionId = "t-1",
                    turnId = "turn-1",
                    approvalId = "ap-1",
                    callId = "c-1",
                    tool = "run_shell",
                    argumentsJson = args,
                    domain = "shell",
                    reason = "List directory",
                ),
            ),
        )
        val summary = buildApprovalSummary(state, approval)
        assertEquals("run_shell", summary.toolName)
        assertEquals("shell", summary.domain)
        assertEquals("HIGH", summary.riskLevel)
        assertEquals("List directory", summary.description)
        assertEquals("ls -la", summary.command)
        assertEquals("/tmp/demo", summary.path)
        val formatted = assertNotNull(summary.formattedArgs)
        assertTrue(formatted.contains("123456789012345678901234567890"))
    }

    @Test
    fun elicitationFormStateValidatesAndSerializesAllFieldKinds() {
        val fields = listOf(
            InteractionFieldSpec(name = "name", kind = InteractionFieldKind.STRING, required = true, minLength = 2),
            InteractionFieldSpec(name = "count", kind = InteractionFieldKind.INTEGER, required = true, minimum = 1.0, maximum = 10.0),
            InteractionFieldSpec(name = "ratio", kind = InteractionFieldKind.NUMBER, minimum = 0.0, maximum = 1.0),
            InteractionFieldSpec(name = "agree", kind = InteractionFieldKind.BOOLEAN, defaultValue = JsonPrimitive(true)),
            InteractionFieldSpec(name = "env", kind = InteractionFieldKind.ENUM, options = listOf("dev", "prod"), defaultValue = JsonPrimitive("prod")),
        )
        val form = ElicitationFormState(fields)
        assertFalse(form.validateAll(fields, AppStrings.EN))
        assertEquals(AppStrings.EN.fieldRequiredError, form.errors["name"])

        form.textValues["name"] = "ok"
        form.textValues["count"] = "5"
        form.textValues["ratio"] = "NaN"
        assertFalse(form.validateAll(fields, AppStrings.EN))
        assertEquals(AppStrings.EN.fieldInvalidNumberError, form.errors["ratio"])

        form.textValues["ratio"] = "0.5"
        assertTrue(form.validateAll(fields, AppStrings.EN))
        assertNull(form.errors["ratio"])
        val payload = form.buildPayload(fields)
        assertEquals(JsonPrimitive("ok"), payload["name"])
        assertEquals(JsonPrimitive(5L), payload["count"])
        assertEquals(JsonPrimitive(0.5), payload["ratio"])
        assertEquals(JsonPrimitive(true), payload["agree"])
        assertEquals(JsonPrimitive("prod"), payload["env"])
    }
}
