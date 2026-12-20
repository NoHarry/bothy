package cc.noharry.bothy.ui

import androidx.compose.ui.graphics.Color
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.protocol.UserMessageItem
import cc.noharry.bothy.client.state.ApprovalSessionKey
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.buildBothyColorScheme
import cc.noharry.bothy.ui.design.buildBothyTypography
import cc.noharry.bothy.ui.desktop.approvalModeShortLabel
import cc.noharry.bothy.ui.desktop.computeDesktopControlVisibility
import cc.noharry.bothy.ui.desktop.sandboxModeShortLabel
import cc.noharry.bothy.ui.desktop.sandboxStartupPolicyNotice
import cc.noharry.bothy.ui.desktop.workspaceDisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BothyAppShellTest {
    @Test
    fun resolveActiveOverlayPrioritizesApprovalsOverElicitations() {
        val approvalReq = ApprovalRequestParams(
            sessionId = "s1",
            turnId = "t1",
            approvalId = "ap-1",
            callId = "c1",
            tool = "run_shell",
            argumentsJson = """{"command":"pwd"}""",
            domain = "shell",
            reason = "Check dir",
        )
        val interaction = InteractionRequest(interactionId = "int-1", sessionId = "s1", message = "Provide token")
        val key = ApprovalSessionKey("s1", "ap-1")
        val state = BothyState(
            connectionPhase = ConnectionPhase.CONNECTED,
            focusedSessionId = "s1",
            scopedReverseApprovals = mapOf(key to approvalReq),
            pendingInteractions = listOf(interaction),
        )

        val first = assertIs<BothyActiveOverlay.Approval>(resolveActiveOverlay(state))
        assertEquals("ap-1", first.pending.pendingId)

        val afterDismissApproval = state.copy(scopedDismissedApprovals = setOf(key))
        val second = assertIs<BothyActiveOverlay.Elicitation>(resolveActiveOverlay(afterDismissApproval))
        assertEquals("int-1", second.request.interactionId)

        val afterDismissBoth = afterDismissApproval.copy(dismissedInteractionIds = setOf("int-1"))
        assertEquals(BothyActiveOverlay.None, resolveActiveOverlay(afterDismissBoth))
    }

    @Test
    fun computeDesktopControlVisibilityRespectsServerCapabilities() {
        val disconnected = computeDesktopControlVisibility(BothyState())
        assertFalse(disconnected.hasAnyControl)

        val mobileState = BothyState(
            connectionPhase = ConnectionPhase.CONNECTED,
            config = ConfigSnapshotDto(revision = 1L, shellEnabled = false, fileEditEnabled = false),
        )
        val mobileVis = computeDesktopControlVisibility(mobileState)
        assertTrue(mobileVis.showReasoningEffort)
        assertTrue(mobileVis.showApprovalMode)
        assertFalse(mobileVis.showSandboxMode)
        assertFalse(mobileVis.showUndoTurn)
        assertNull(mobileVis.workspacePath)

        val desktopState = BothyState(
            connectionPhase = ConnectionPhase.CONNECTED,
            focusedSessionId = "s1",
            workspacePath = "/Users/dev/bothy-api",
            config = ConfigSnapshotDto(revision = 2L, shellEnabled = true, fileEditEnabled = true, sandboxMode = SandboxMode.STRICT),
            items = listOf(UserMessageItem(id = 1L, label = "You", preview = "Hello", fullText = "Hello")),
            isRunning = false,
        )
        val desktopVis = computeDesktopControlVisibility(desktopState)
        assertTrue(desktopVis.showSandboxMode)
        assertEquals(SandboxMode.STRICT, desktopVis.enforcedSandboxMode)
        assertTrue(desktopVis.showUndoTurn)
        assertTrue(desktopVis.canUndoTurn)
        assertEquals("/Users/dev/bothy-api", desktopVis.workspacePath)
        assertFalse(computeDesktopControlVisibility(desktopState.copy(isRunning = true)).canUndoTurn)
        assertTrue(sandboxStartupPolicyNotice(SandboxMode.STRICT, AppStrings.EN).contains("restart"))
        assertTrue(sandboxStartupPolicyNotice(SandboxMode.STRICT, AppStrings.ZH).contains("重启"))
    }

    @Test
    fun workspaceDisplayNameAndModeLabelsFormatCleanly() {
        assertEquals("bothy-api", workspaceDisplayName("/Users/dev/bothy-api/"))
        assertEquals("repo", workspaceDisplayName("C:\\work\\repo\\"))
        assertEquals("", workspaceDisplayName("   "))
        assertEquals("Ask", approvalModeShortLabel(ApprovalMode.ASK, AppStrings.EN))
        assertEquals("每次询问", approvalModeShortLabel(ApprovalMode.ASK, AppStrings.ZH))
        assertEquals("Auto", sandboxModeShortLabel(SandboxMode.AUTO, AppStrings.EN))
        assertEquals("严格沙箱", sandboxModeShortLabel(SandboxMode.STRICT, AppStrings.ZH))
    }

    @Test
    fun bothyTypographyLeavesColorUnspecifiedSoMaterialContentColorApplies() {
        val typography = buildBothyTypography()
        val styles = listOf(
            typography.headlineMedium,
            typography.titleLarge,
            typography.titleMedium,
            typography.bodyLarge,
            typography.bodyMedium,
            typography.bodySmall,
            typography.labelLarge,
            typography.labelMedium,
            typography.labelSmall,
        )
        styles.forEach { style ->
            assertEquals(Color.Unspecified, style.color)
        }
        val lightScheme = buildBothyColorScheme(BothyColors.Light)
        assertEquals(Color.White, lightScheme.onPrimary)
        assertEquals(BothyColors.Light.text, lightScheme.onBackground)
        assertEquals(BothyColors.Light.text, lightScheme.onSurface)
    }

    @Test
    fun shouldTriggerTransportReconnectOnlyAfterInitialConfigChanges() {
        val initial = TransportReconnectKey(TransportKind.EMBEDDED, "127.0.0.1", 8787)
        assertFalse(shouldTriggerTransportReconnect(previous = null, current = initial))
        assertFalse(shouldTriggerTransportReconnect(previous = initial, current = initial))
        assertTrue(shouldTriggerTransportReconnect(initial, initial.copy(kind = TransportKind.TCP)))
        assertTrue(shouldTriggerTransportReconnect(initial, initial.copy(host = "192.168.1.5")))
        assertTrue(shouldTriggerTransportReconnect(initial, initial.copy(port = 9000)))
    }
}
