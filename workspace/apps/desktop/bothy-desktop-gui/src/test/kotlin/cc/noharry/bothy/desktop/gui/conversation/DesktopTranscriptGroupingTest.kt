package cc.noharry.bothy.desktop.gui.conversation

import cc.noharry.bothy.client.protocol.MessageItem
import cc.noharry.bothy.client.protocol.RuntimePhaseItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.protocol.TranscriptRole
import cc.noharry.bothy.client.protocol.UserMessageItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopTranscriptGroupingTest {
    @Test
    fun `groups consecutive thinking and tool calls and filters runtime plumbing`() {
        val items = listOf(
            UserMessageItem(id = 1L, label = "user", preview = "Check files", fullText = "Check files"),
            MessageItem(id = 2L, role = TranscriptRole.THINKING, content = "Let me check", isFinal = true),
            ToolCallItem(id = 3L, toolName = "read_file", argumentsJson = """{"path":"A.kt"}""", status = ToolCallStatus.DONE, startedAt = 100L, finishedAt = 250L),
            RuntimePhaseItem(id = 4L, title = "Phase", body = "internal"),
            MessageItem(id = 5L, role = TranscriptRole.RUNTIME, content = "internal runtime", isFinal = true),
            ToolCallItem(id = 6L, toolName = "exec_command", argumentsJson = """{"command":"./gradlew test"}""", status = ToolCallStatus.DONE, startedAt = 260L, finishedAt = 1260L),
            MessageItem(id = 7L, role = TranscriptRole.ASSISTANT, content = "All green!", isFinal = true),
        )
        val grouped = groupDesktopTranscriptEntries(items)
        assertEquals(3, grouped.size)
        assertTrue(grouped[0] is DesktopTranscriptEntry.Single)
        val cluster = grouped[1] as DesktopTranscriptEntry.ActivityCluster
        assertEquals(3, cluster.steps.size)
        assertTrue(grouped[2] is DesktopTranscriptEntry.Single)

        val zhSummary = summarizeActivityCluster(cluster.steps, isZh = true)
        assertTrue(zhSummary.label.contains("查阅 1 项"))
        assertTrue(zhSummary.label.contains("运行 1 条命令"))
        assertFalse(zhSummary.isRunning)
        assertFalse(zhSummary.hasFailed)
        assertEquals("1.2s", zhSummary.durationLabel)
    }

    @Test
    fun `detects bottom running cluster and highlights failed steps`() {
        val running = listOf(
            UserMessageItem(id = 1L, label = "user", preview = "Run", fullText = "Run"),
            ToolCallItem(id = 2L, toolName = "read_file", argumentsJson = """{"path":"Main.kt"}""", status = ToolCallStatus.FAILED),
            ToolCallItem(id = 3L, toolName = "exec_command", argumentsJson = """{"command":"ls"}""", status = ToolCallStatus.RUNNING),
        )
        assertTrue(hasBottomRunningCluster(running))
        val cluster = groupDesktopTranscriptEntries(running).last() as DesktopTranscriptEntry.ActivityCluster
        val liveSummary = summarizeActivityCluster(cluster.steps, isZh = true, turnStillRunning = true)
        assertTrue(liveSummary.isRunning)
        assertTrue(liveSummary.hasFailed)
        assertTrue(liveSummary.label.contains("第 2 步"))

        val settledSummary = summarizeActivityCluster(cluster.steps, isZh = true, turnStillRunning = false)
        assertFalse(settledSummary.isRunning)
        assertFalse(settledSummary.label.startsWith("正在"))
        assertTrue(settledSummary.label.contains("查阅 1 项"))
        assertTrue(settledSummary.label.contains("运行 1 条命令"))
    }
}
