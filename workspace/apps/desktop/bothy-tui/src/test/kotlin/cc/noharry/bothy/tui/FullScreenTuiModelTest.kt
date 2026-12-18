package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.io.StringReader
import org.jline.utils.NonBlockingReaderImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullScreenTuiModelTest {
    private fun newModel(ready: Boolean = true, secrets: Set<String> = emptySet()): FullScreenTuiModel {
        val m = FullScreenTuiModel(TuiTheme(ansi = true), TuiRedactor(secrets))
        val init = InitializeResult(
            protocolVersion = 3,
            serverName = "bothy-desktop-server",
            serverVersion = "0.1.0",
            workspaceRoot = "/tmp/demo",
            approvalMode = ApprovalMode.ASK,
        )
        val cfg = ConfigSnapshotDto(
            revision = 1L,
            providerId = "deepseek",
            model = "deepseek-chat",
            baseUrl = "https://api.deepseek.com/v1",
            wire = "chat_completions",
            approvalMode = ApprovalMode.ASK,
            hasApiKey = ready,
        )
        val ws = WorkspaceStatusResult("/tmp/demo", "default", "/tmp/store", "1.0.0-SNAPSHOT")
        m.applySnapshot(TuiHostSnapshot(init, cfg, ws), sessionId = "abcd1234-5678", policy = ApprovalMode.ASK)
        return m
    }

    @Test
    fun pressingSlashOpensPopupImmediatelyAndFiltersLive() {
        val model = newModel(ready = false)
        assertFalse(model.isSlashPopupOpen)

        model.insertInput("/")
        assertTrue("Typing '/' must immediately open slash popup", model.isSlashPopupOpen)
        assertEquals(FullScreenTuiModel.SLASH_COMMANDS.size, model.slashMatches().size)

        val frameWithPopup = model.renderFrame(84, 24)
        assertEquals(24, frameWithPopup.rows.size)
        frameWithPopup.rows.forEach { row ->
            assertEquals("Every row must fit exact screen width", 84, TuiTheme.visibleWidth(row))
        }
        val plain = frameWithPopup.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Commands popup must render on screen:\n$plain", "Commands" in plain && "/connect" in plain)
        assertTrue("Popup should include /reasoning and /endpoint:\n$plain", "/reasoning" in plain && "/endpoint" in plain)
        val allCmds = model.slashMatches().map { it.first }
        assertTrue("Slash menu must include /undo and /checkpoints: $allCmds", "/undo" in allCmds && "/checkpoints" in allCmds)
        assertFalse("Footer must show summary ('new chat'), not raw session ID:\n$plain", "abcd1234" in plain)
        assertTrue("Footer should show 'new chat' before first message:\n$plain", "new chat" in plain)

        model.insertInput("co")
        val filtered = model.slashMatches().map { it.first }
        assertTrue("/connect" in filtered)
        assertTrue("/config" in filtered)
        assertFalse("/models" in filtered)
    }

    @Test
    fun viewportSupportsScrollingScrollbarAndDeduplicatesErrors() {
        val model = newModel(ready = true, secrets = setOf("sk-secret-999"))
        model.onTraceEvent(TuiTraceEvent.Notice("workspace_changed", "default"))
        for (i in 1..25) {
            model.appendUserMessage("question $i")
            model.onTraceEvent(TuiTraceEvent.AssistantMessage("a$i", "answer line $i with sk-secret-999", isFinal = true))
        }
        model.onTraceEvent(TuiTraceEvent.TurnFailed("u1", "MODEL_LOOP_FAILED", "Boom once", false))
        model.finishTurnUi(
            TuiTurnSummary(
                sessionId = "s1",
                turnId = "u1",
                status = TurnStatus.FAILED,
                finalResponse = "",
                usage = UsageDto(),
                durationMs = 500L,
                toolCallCount = 0,
                errorCode = "MODEL_LOOP_FAILED",
                errorMessage = "Boom once",
            ),
        )

        val bottomPlain = model.renderFrame(80, 20).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertFalse("Internal workspace_changed notice must be hidden", "workspace_changed" in bottomPlain)
        assertFalse("Secret must never appear in frame", "sk-secret-999" in bottomPlain)
        assertEquals("Turn failure message must not be duplicated", 1, bottomPlain.split("Boom once").size - 1)
        assertTrue("Scrollbar should appear when transcript exceeds viewport", "┃" in bottomPlain)

        model.scrollUp(15)
        assertTrue(model.scrollOffset > 0)
        val scrolledPlain = model.renderFrame(80, 20).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Scrolled viewport should show newer lines indicator:\n$scrolledPlain", "newer lines" in scrolledPlain)

        model.scrollToBottom()
        assertEquals(0, model.scrollOffset)
    }

    @Test
    fun footerShowsEffortSpeedContextRemainingAndSessionSummary() {
        val model = newModel(ready = true)
        model.activeWire = "chat_completions"
        model.reasoningEffort = "high"
        model.contextWindowTokens = 128_000L
        model.appendUserMessage("帮我重构一下网络请求层")
        model.finishTurnUi(
            TuiTurnSummary(
                sessionId = "abcd1234-5678",
                turnId = "u1",
                status = TurnStatus.COMPLETED,
                finalResponse = "好的",
                usage = UsageDto(inputTokens = 12_000, outputTokens = 800),
                durationMs = 2_000L,
                toolCallCount = 0,
                sessionTitle = "帮我重构一下网络请求层",
            ),
        )
        val frame = model.renderFrame(110, 24)
        assertEquals(24, frame.rows.size)
        frame.rows.forEach { row -> assertEquals(110, TuiTheme.visibleWidth(row)) }
        val footerPlain = frame.rows.takeLast(2).joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Footer must show reasoning effort:\n$footerPlain", "effort high" in footerPlain)
        assertTrue("Footer must show tok/s speed:\n$footerPlain", "400.0 tok/s" in footerPlain)
        assertTrue("Footer must show context length and remaining:\n$footerPlain", "ctx 12.8k/128k" in footerPlain && "left 115k (90%)" in footerPlain)
        assertTrue("Footer must show session summary:\n$footerPlain", "帮我重构一下网络请求层" in footerPlain)
        assertFalse("Footer must never show raw session ID:\n$footerPlain", "abcd1234" in footerPlain)
    }

    @Test
    fun sessionPagePartialAndResyncItemsRenderCleanly() {
        val model = newModel(ready = true)
        val page = SessionPageDto(
            items = listOf(SessionSummaryDto("abcd1234-5678", title = "Active chat", status = SessionStatus.IDLE)),
            nextCursor = "cursor-2",
            partial = true,
        )
        val lines = model.buildSessionsCardLines(page).joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Partial session page must indicate partial list:\n$lines", "partial" in lines && "Active chat" in lines)

        model.applyResyncItems(
            listOf(SessionItemDto("m-resync", "t-1", "agent_message", "COMPLETED", text = "Recovered after overflow.")),
            reason = "durable_queue_overflow",
        )
        val plain = model.renderFrame(90, 20).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Resynced item must render in transcript:\n$plain", "Recovered after overflow." in plain)
        assertTrue("Resync notice must appear:\n$plain", "durable_queue_overflow" in plain)
    }

    @Test
    fun keyReaderDecodesMouseWheelBracketedPasteAndArrows() {
        val seq = "\u001B[<64;10;5M\u001B[<65;10;5M\u001B[M\u0060!!\u001B[Ma!!\u001B[M !!\u001B[200~sk-pasted-key\u001B[201~\u001B[A\u001B[5~"
        val reader = NonBlockingReaderImpl("test", StringReader(seq))
        assertEquals(TuiKeyEvent.MouseWheelUp(3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseWheelDown(3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseWheelUp(3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseWheelDown(3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.Ignored, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.Paste("sk-pasted-key"), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.Up, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.PageUp, TuiKeyReader.readNext(reader, 50L))
    }

    @Test
    fun multilineToolCommandNeverLeaksNewlinesIntoFrameRows() {
        val model = newModel(ready = true)
        val args = """{"command":"node -e \"const s=fs.readFileSync('pelican-bike.html');\nconsole.log(s.length)\""}"""
        model.onTraceEvent(TuiTraceEvent.ToolStarted("t-1", "exec_command", args))
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("t-1", "exec_command", args, """{"ok":true}""", "COMPLETED"))
        val frame = model.renderFrame(96, 22)
        assertEquals(22, frame.rows.size)
        frame.rows.forEachIndexed { idx, row ->
            assertFalse("Row $idx must not contain raw LF", '\n' in row)
            assertFalse("Row $idx must not contain raw CR", '\r' in row)
            assertEquals("Row $idx must match exact screen width", 96, TuiTheme.visibleWidth(row))
        }
        val composerTop = TuiTheme.stripAnsi(frame.rows[frame.rows.size - 5])
        assertTrue("Composer top border must stay intact: '$composerTop'", composerTop.trim().startsWith("╭") && composerTop.trim().endsWith("╮"))
    }

    @Test
    fun applyConfigSyncsReasoningEffortLive() {
        val model = newModel(ready = true)
        val base = ConfigSnapshotDto(
            revision = 2L, providerId = "deepseek", model = "deepseek-chat",
            baseUrl = "https://api.deepseek.com/v1", wire = "chat_completions",
            approvalMode = ApprovalMode.APPROVE_ALL, hasApiKey = true, reasoningEffort = "high",
        )
        model.applyConfig(base, updatePolicy = true)
        assertEquals("high", model.reasoningEffort)
        assertEquals(ApprovalMode.APPROVE_ALL, model.approvalMode)
        val highPlain = model.renderFrame(100, 22).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Header/footer should show effort high:\n$highPlain", "effort high" in highPlain)

        model.applyConfig(base.copy(revision = 3L, reasoningEffort = null), updatePolicy = false)
        assertEquals(null, model.reasoningEffort)
        val autoPlain = model.renderFrame(100, 22).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Header/footer should reset to effort auto:\n$autoPlain", "effort auto" in autoPlain)
    }
}
