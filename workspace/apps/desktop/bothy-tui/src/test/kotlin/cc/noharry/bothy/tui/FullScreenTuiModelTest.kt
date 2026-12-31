package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ItemDeltaNotification
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionItemDto
import cc.noharry.agent.appserver.protocol.SessionPageDto
import cc.noharry.agent.appserver.protocol.SessionReadResult
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSubscribeResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SteerOutcome
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.TurnSteerResult
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.DesktopProcessItemDto
import cc.noharry.bothy.desktop.protocol.DesktopProcessKillResult
import cc.noharry.bothy.desktop.protocol.DesktopProcessesListResult
import cc.noharry.bothy.desktop.protocol.DesktopSessionCompactResult
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.io.StringReader
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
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
        val ws = WorkspaceStatusResult("/tmp/demo", "default", "/tmp/store", "1.0.0")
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
        assertTrue("Popup should include /effort and /endpoint:\n$plain", "/effort" in plain && "/endpoint" in plain)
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
        assertEquals(TuiKeyEvent.MouseLeftPress(1, 1), TuiKeyReader.readNext(reader, 50L))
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

    @Test
    fun ctrlOTogglesThinkingAndToolDetailsAndCentersWideEditorialColumn() {
        val reader = NonBlockingReaderImpl("ctrl-o", StringReader("\u000F"))
        assertEquals(TuiKeyEvent.CtrlO, TuiKeyReader.readNext(reader, 50L))

        val model = newModel(ready = true)
        model.appendUserMessage("Inspect build script")
        model.onTraceEvent(TuiTraceEvent.ReasoningDelta("a1", "Step 1 check gradle\nStep 2 check kotlin\nStep 3 summarize"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("t1", "read_file", """{"path":"build.gradle.kts"}"""))
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("t1", "read_file", """{"path":"build.gradle.kts"}""", "plugins { kotlin(\"jvm\") }", "COMPLETED"))
        model.onTraceEvent(TuiTraceEvent.AssistantMessage("a1", "Everything looks clean.", isFinal = true))

        // Compact by default: thinking collapses to 1 line, tool shows semantic 'Read', raw output hidden.
        val compactFrame = model.renderFrame(140, 24)
        assertEquals(24, compactFrame.rows.size)
        compactFrame.rows.forEach { row -> assertEquals(140, TuiTheme.visibleWidth(row)) }
        val compactPlain = compactFrame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Collapsed thinking summary expected:\n$compactPlain", "Thought (3 lines)" in compactPlain)
        assertTrue("Semantic Read verb expected:\n$compactPlain", "Read build.gradle.kts" in compactPlain)
        assertFalse("Verbose tool output should stay hidden in compact mode:\n$compactPlain", "plugins { kotlin" in compactPlain)

        // Expanded via Ctrl+O: reveals full thinking & tool output.
        assertTrue(model.toggleDetails())
        val expandedFrame = model.renderFrame(140, 24)
        expandedFrame.rows.forEach { row -> assertEquals(140, TuiTheme.visibleWidth(row)) }
        val expandedPlain = expandedFrame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Expanded thinking lines expected:\n$expandedPlain", "Step 1 check gradle" in expandedPlain)
        assertTrue("Expanded tool output expected:\n$expandedPlain", "plugins { kotlin" in expandedPlain)
    }

    @Test
    fun customRelayUnderOpenAiKeyDisplaysHostAndOmitsSandboxClutter() {
        val model = newModel(ready = true)
        model.applyConfig(
            ConfigSnapshotDto(
                revision = 4L,
                providerId = "openai",
                model = "deepseek-v4.1-flash:1214",
                baseUrl = "https://api.noharry.cc/v1",
                wire = "responses",
                approvalMode = ApprovalMode.APPROVE_ALL,
                sandboxMode = SandboxMode.OFF,
                hasApiKey = true,
                reasoningEffort = "high",
            ),
            updatePolicy = true,
        )
        assertEquals("api.noharry.cc", model.displayProvider)
        assertEquals("openai", TuiConfigCommands.displayProviderLabel("openai", "https://api.openai.com/v1"))
        assertEquals("noharry", TuiConfigCommands.deriveConnectProviderId("openai", "https://api.noharry.cc/v1"))
        assertEquals("openai", TuiConfigCommands.deriveConnectProviderId("openai", "https://api.openai.com/v1"))

        val plain = model.renderFrame(110, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Header/hero must show clean model name:\n$plain", "deepseek-v4.1-flash:1214" in plain)
        assertTrue("Header/hero must show custom endpoint host:\n$plain", "api.noharry.cc" in plain)
        assertFalse("Misleading openai/ prefix must not appear for custom relay:\n$plain", "openai/" in plain)
        assertFalse("Main TUI footer must not show sandbox clutter:\n$plain", "sandbox:" in plain)
        assertTrue("Footer must still show approval policy:\n$plain", "approval:approve_all" in plain)

        model.insertInput("/models")
        assertEquals("/models", model.slashMatches().firstOrNull()?.first)
    }

    @Test
    fun mouseDragSelectionDecodesHighlightsWideCharsAndExtractsCleanText() {
        val seq = "\u001B[<0;5;3M\u001B[<32;14;3M\u001B[<0;14;4m\u001B[M\u0020\u0025\u0023\u001B[M\u0040\u002A\u0023\u001B[M\u0023\u002A\u0023"
        val reader = NonBlockingReaderImpl("mouse-drag", StringReader(seq))
        assertEquals(TuiKeyEvent.MouseLeftPress(5, 3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseLeftDrag(14, 3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseLeftRelease(14, 4), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseLeftPress(5, 3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseLeftDrag(10, 3), TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.MouseLeftRelease(10, 3), TuiKeyReader.readNext(reader, 50L))

        val model = newModel(ready = true)
        model.appendUserMessage("你好 Bothy 选区测试")
        model.onTraceEvent(TuiTraceEvent.AssistantMessage("a1", "第一行内容 Alpha\n第二行内容 Beta", isFinal = true))
        val base = model.renderFrame(84, 20)
        val firstContentIdx = base.rows.indexOfFirst { "第一行内容 Alpha" in TuiTheme.stripAnsi(it) }
        assertTrue("Expected assistant line in rendered frame", firstContentIdx >= 0)
        val row1 = firstContentIdx + 1
        val plainRow1 = TuiTheme.stripAnsi(base.rows[firstContentIdx])
        val startCol = TuiTheme.displayWidth(plainRow1.substringBefore("第一行")) + 1

        // Reverse drag from row1+1 back up to row1 highlights cleanly without breaking column width.
        model.beginSelection(col = startCol + 15, row = row1 + 1)
        model.updateSelection(col = startCol, row = row1)
        val highlighted = model.renderFrame(84, 20)
        highlighted.rows.forEach { row -> assertEquals(84, TuiTheme.visibleWidth(row)) }
        assertTrue("Selection highlight escape must appear", "\u001B[48;2;42;84;68;" in highlighted.rows[firstContentIdx])

        val copied = model.finishSelection(col = startCol, row = row1)
        assertEquals("第一行内容 Alpha\n第二行内容 Beta", copied)
        assertEquals("✓ Copied 2 lines", TuiSelection.formatCopyToast(copied!!))
        assertTrue(TuiClipboard.buildOsc52Sequence(copied)!!.startsWith("\u001B]52;c;"))

        // Plain click without dragging clears selection and returns null.
        model.beginSelection(col = 5, row = 5)
        assertEquals(null, model.finishSelection(col = 5, row = 5))
        assertEquals(null, model.selection)
    }

    @Test
    fun wordWrapPreservesWordsAndAnsiStylesAndSpeedMeterExcludesToolWait() {
        val wrapped = TuiWordWrap.wrapPlain("Contains shin horizontally across workspace batch cleanly", 22)
        assertFalse("Must not chop English words mid-word: $wrapped", wrapped.any { it.endsWith("horizontal") || it.endsWith("w") || it.endsWith("bat") })
        assertTrue("Each line must fit max width: $wrapped", wrapped.all { TuiTheme.displayWidth(it) <= 22 })

        val theme = TuiTheme(ansi = true)
        val styled = theme.bold("Important heading") + " with " + theme.code("inline_symbol_name") + " and trailing prose"
        val styledWrapped = TuiWordWrap.wrapStyled(styled, 26)
        assertTrue("Wrapped styled lines must keep ANSI styling", styledWrapped.size >= 2 && styledWrapped.all { TuiTheme.visibleWidth(it) <= 26 })
        assertTrue("ANSI escape codes should be preserved after wrap", "\u001B[" in styledWrapped.first())

        var now = 1_000L
        val meter = TuiSpeedMeter { now }
        meter.startTurn(now)
        now += 2_000L // 2s TTFT wait
        meter.onGenerationDelta(400, now)
        now += 1_000L // 1s active generation -> 500 tokens
        meter.onUsageSnapshot(UsageDto(inputTokens = 1_000, outputTokens = 500), now)
        assertEquals(500.0, meter.liveRate(now).first!!, 1.0)
        // 20 seconds of tool execution must NOT decay tok/s downward
        meter.onToolStarted(now)
        now += 20_000L
        assertEquals(500.0, meter.liveRate(now).first!!, 1.0)
        meter.onToolCompleted(now)
        now += 500L
        meter.onGenerationDelta(180, now)
        now += 500L
        meter.onUsageSnapshot(UsageDto(inputTokens = 1_500, outputTokens = 200), now)
        val finalRate = meter.finishTurn(UsageDto(inputTokens = 1_500, outputTokens = 700), 24_000L)!!
        assertEquals(700.0 / 1.5, finalRate, 5.0)
    }

    @Test
    fun grokBuildLayoutHasSingleSpinnerPinnedScrollCollapsedThinkingAndSubagentViews() {
        val model = newModel(ready = true)
        model.appendUserMessage("Build SVG scene with subagents")
        model.startTurnUi()
        model.onTraceEvent(TuiTraceEvent.ReasoningDelta("t1:r0.reason", "Step 1 compute kinematics\nStep 2 verify angles\nStep 3 write file"))

        // While actively thinking: ONLY ONE Thinking indicator (in the activity bar), zero duplicate transcript Thinking line.
        val thinkingPlain = model.renderFrame(100, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertEquals("Must show ONLY ONE Thinking line while reasoning:\n$thinkingPlain", 1, thinkingPlain.split("Thinking").size - 1)
        assertTrue("Activity bar should show live thinking line count:\n$thinkingPlain", "3 lines" in thinkingPlain)

        model.onTraceEvent(TuiTraceEvent.SubagentEvent("child-99887766", "spawned", label = "explore-svg"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("call-1", "list_dir", """{"path":"."}"""))
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("call-1", "list_dir", """{"path":"."}""", """{"ok":true}""", "COMPLETED"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("call-2", "exec_command", """{"command":"node calc.js"}"""))

        val frame = model.renderFrame(100, 24)
        assertEquals(24, frame.rows.size)
        frame.rows.forEach { row -> assertEquals(100, TuiTheme.visibleWidth(row)) }
        val plain = frame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Pinned agent strip should list active subagent:\n$plain", "Agents" in plain && "explore-svg" in plain)
        assertTrue("Inline subagent row should appear:\n$plain", "Subagent explore-svg" in plain)
        assertTrue("Thinking must collapse to 1 line when tool starts:\n$plain", "Thought (3 lines" in plain)
        assertFalse("Raw thinking text must stay hidden in compact mode:\n$plain", "compute kinematics" in plain)
        assertTrue("Composer must remain visible while turn is running:\n$plain", "Type follow-up to queue" in plain)
        val spinnerHits = frame.rows.count { row -> FullScreenModalRenderer.SPINNER_FRAMES.any { it in TuiTheme.stripAnsi(row) } }
        assertEquals("Exactly ONE spinner should render during a running turn:\n$plain", 1, spinnerHits)

        // Switching to Agents & Swarm panel shows the Subagents section.
        model.toggleSwarmPanel()
        val agentsPlain = model.renderFrame(100, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Agents dashboard must show Subagents:\n$agentsPlain", "Agents & Swarm" in agentsPlain && "explore-svg" in agentsPlain)
    }

    @Test
    fun heroWelcomeRendersCompactEightBitMascotWithExactWidth() {
        val mascot = TuiMascot.renderLines(ansi = true)
        assertEquals(6, mascot.size)
        assertEquals(16, TuiMascot.WIDTH_COLS)
        mascot.forEach { row -> assertEquals(TuiMascot.WIDTH_COLS, TuiTheme.visibleWidth(row)) }
        assertTrue("Mascot B must use truecolor half-block pixels", mascot.any { "\u001B[38;2;236;120;66m" in it && "▀" in it })

        val model = newModel(ready = true)
        val narrowFrame = model.renderFrame(72, 22)
        assertEquals(22, narrowFrame.rows.size)
        narrowFrame.rows.forEach { row -> assertEquals(72, TuiTheme.visibleWidth(row)) }
        val plain = narrowFrame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Hero must render compact Bothy mascot + /swarm <task>:\n$plain", "/swarm <task>" in plain)
    }

    @Test
    fun shortTranscriptAnchorsAtTopOfViewportLikeGrokBuildAndSwarmPromptUsesRealTools() {
        val model = newModel(ready = true)
        model.appendUserMessage("Hello from top")
        val frame = model.renderFrame(84, 24)
        val topViewportRow = TuiTheme.stripAnsi(frame.rows[2])
        assertTrue("Short transcript must anchor at top of viewport (row 2), not float at bottom:\n$topViewportRow", "Hello from top" in topViewportRow)

        val prompt = buildSwarmTaskPrompt("创建一个HTML动画，不要测试")
        assertTrue("Swarm prompt must reference post_message, read_board, swarm_wait, swarm_close", "post_message" in prompt && "read_board" in prompt && "swarm_wait" in prompt && "swarm_close" in prompt)
        assertFalse("Swarm prompt must not mention nonexistent swarm_post", "swarm_post" in prompt)
        assertFalse("Swarm prompt must not use weak 'where appropriate' escape hatch", "where appropriate" in prompt)
        assertEquals("创建一个HTML动画", deriveTuiSessionTitle("/swarm   创建一个HTML动画"))
    }

    @Test
    fun pinnedTopDockShowsClickableAgentsAndTodoChecklistAndHidesRawSwarmJson() {
        val model = newModel(ready = true)
        val todoArgs = """{"todos":[{"id":"1","content":"拆解场景图层","status":"completed"},{"id":"2","content":"编写SVG动画","status":"in_progress"},{"id":"3","content":"汇总精修","status":"pending"}]}"""
        model.appendUserMessage("/swarm 绘制鹈鹕骑车")
        model.startTurnUi()
        model.onTraceEvent(TuiTraceEvent.ToolStarted("c1", "swarm_add", """{"name":"scene-artist","preset":"worker","brief":"绘制背景与自行车图层"}"""))
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("c1", "swarm_add", """{"name":"scene-artist","preset":"worker","brief":"绘制背景与自行车图层"}""", """{"ok":true}""", "COMPLETED"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("c2", "update_todo", todoArgs))
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("c2", "update_todo", todoArgs, """{"ok":true}""", "COMPLETED"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("c3", "swarm_wait", """{"since_seq":0,"timeout_seconds":180}"""))
        model.swarmState.applyRosterChanged(
            cc.noharry.agent.appserver.protocol.SwarmRosterChangedNotification(
                "abcd1234-5678", "abcd1234-5678", 1L,
                cc.noharry.agent.appserver.protocol.SwarmMemberDto("m:scene", "scene-artist", "WORKER", "abcd1234-5678:sub-1", state = cc.noharry.agent.appserver.protocol.SwarmMemberStateDto.RUNNING, generation = 1L),
                "running",
            ),
        )
        val frame = model.renderFrame(104, 28)
        frame.rows.forEach { row -> assertEquals(104, TuiTheme.visibleWidth(row)) }
        val plain = frame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Pinned dock must show Agents & @scene-artist:\n$plain", "Agents (1)" in plain && "@scene-artist" in plain)
        assertTrue("Pinned dock must show Tasks (1/3) checklist:\n$plain", "Tasks (1/3)" in plain && "编写SVG动画" in plain)
        assertTrue("Semantic tool labels must replace raw JSON:\n$plain", "Spawn" in plain && "Wait" in plain && "since #0" in plain)
        assertFalse("Raw JSON braces must not leak in swarm tool rows:\n$plain", "{\"brief\":" in plain || "{\"since_seq\":" in plain)
        assertEquals(1, frame.rows.count { row -> FullScreenModalRenderer.SPINNER_FRAMES.any { it in TuiTheme.stripAnsi(row) } })

        val todoZone = model.hitZones.first { it.action == TuiClickAction.ToggleTodoCollapse }
        assertEquals(TuiClickAction.ToggleTodoCollapse, model.hitZoneAt(todoZone.row, todoZone.startCol))
        assertTrue("Ctrl+T expand" in plain)
        model.todoCollapsed = false
        val expandedPlain = model.renderFrame(104, 28).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Expanded bottom tasks drawer must show checklist & collapse hint:\n$expandedPlain", "Ctrl+T collapse" in expandedPlain && "拆解场景图层" in expandedPlain)

        val agentZone = model.hitZones.first { it.action is TuiClickAction.InspectAgent }
        val agent = (model.hitZoneAt(agentZone.row, agentZone.startCol) as TuiClickAction.InspectAgent).agent
        model.beginInspectAgent(agent)
        model.applyInspectedSession(agent.sessionId, listOf(SessionItemDto("i1", "t1", "user_message", text = "绘制背景"), SessionItemDto("i2", "t1", "agent_message", text = "已完成自行车 SVG！")))
        val inspectPlain = model.renderFrame(104, 28).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Inspecting child agent must render its messages:\n$inspectPlain", "已完成自行车 SVG！" in inspectPlain && "Viewing @scene-artist" in inspectPlain)
    }

    @Test
    fun toolCallDraftingClosesThinkingAndShowsLiveByteProgress() {
        val model = newModel(ready = true)
        model.appendUserMessage("write big html")
        model.startTurnUi()
        model.onTraceEvent(TuiTraceEvent.ReasoningDelta("a1.reason", "line1\nline2"))
        assertTrue(model.spinnerLabel.startsWith("Thinking"))

        model.onTraceEvent(TuiTraceEvent.ToolCallDrafting("a1.toolprep.write_file", "write_file", 2048))
        model.onTraceEvent(TuiTraceEvent.ToolCallDrafting("a1.toolprep.write_file", "write_file", 2048))
        val plain = model.renderFrame(100, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Activity bar must switch from Thinking to Writing write_file with KB progress:\n$plain", "Writing write_file" in plain && "4.0 KB" in plain)
        assertTrue("Previous thinking must collapse to Thought once tool drafting starts:\n$plain", "Thought (2 lines" in plain)
        assertFalse("Must no longer show stuck Thinking... while drafting write_file:\n$plain", "Thinking…" in plain)
    }

    @Test
    fun keyReaderDecodesMultilineNewlineShortcutsAndVerbatimBracketedPaste() {
        val seq = "\r\n\u001B\r\u001B\n\u001B[13;2u\u001B[27;2;13~\u001B[200~fun a() {\n    return 1\n}\u001B[201~"
        val reader = NonBlockingReaderImpl("multiline-keys", StringReader(seq))
        assertEquals(TuiKeyEvent.Enter, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.NewLine, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.NewLine, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.NewLine, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.NewLine, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.NewLine, TuiKeyReader.readNext(reader, 50L))
        assertEquals(TuiKeyEvent.Paste("fun a() {\n    return 1\n}"), TuiKeyReader.readNext(reader, 50L))
    }

    @Test
    fun multilineComposerPreservesNewlinesAutoSizesAndNavigatesBeforeHistory() {
        val model = newModel(ready = true)
        model.recordHistory("older command")
        model.insertInput("fun main() {\n    println(1)\n}")
        assertEquals("fun main() {\n    println(1)\n}", model.inputText)

        val frame3 = model.renderFrame(84, 24)
        assertEquals(24, frame3.rows.size)
        frame3.rows.forEach { row -> assertEquals(84, TuiTheme.visibleWidth(row)) }
        val plain3 = frame3.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Pasted multiline code must stay verbatim in composer:\n$plain3", "fun main() {" in plain3 && "println(1)" in plain3)
        val rowAtEnd = frame3.cursorRow

        model.moveCursorUpOrHistory()
        val frameMid = model.renderFrame(84, 24)
        assertEquals("Up from line 3 must move cursor up one row", rowAtEnd - 1, frameMid.cursorRow)
        assertEquals("Up within multiline text must not overwrite with history", "fun main() {\n    println(1)\n}", model.inputText)

        model.moveCursorUpOrHistory()
        model.moveCursorUpOrHistory()
        assertEquals("Up from top line falls back to command history", "older command", model.inputText)

        model.clearInput()
        model.insertInput((1..10).joinToString("\n") { "line-$it" })
        val frameCap = model.renderFrame(84, 24)
        assertEquals(24, frameCap.rows.size)
        val plainCap = frameCap.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Overflowing multiline composer must cap at 6 rows with line indicator:\n$plainCap", "10 lines (5-10)" in plainCap)
    }

    @Test
    fun atFileFuzzyPickerScansIgnoresBuildDirsAndCompletesCleanly() {
        val root = Files.createTempDirectory("bothy-file-picker")
        try {
            Files.createDirectories(root.resolve(".git"))
            Files.createDirectories(root.resolve("build/classes"))
            Files.createDirectories(root.resolve("node_modules/pkg"))
            Files.createDirectories(root.resolve("src/main"))
            Files.writeString(root.resolve(".git/HEAD"), "ref: refs/heads/main")
            Files.writeString(root.resolve("build/classes/Out.class"), "bin")
            Files.writeString(root.resolve("node_modules/pkg/index.js"), "js")
            Files.writeString(root.resolve("README.md"), "# Demo")
            Files.writeString(root.resolve("src/main/FullScreenTuiModel.kt"), "class FullScreenTuiModel")
            Files.writeString(root.resolve("src/main/TuiFilePicker.kt"), "class TuiFilePicker")

            val model = newModel(ready = true)
            model.workspaceDir = root.toString()
            model.insertInput("email@example.com")
            assertFalse("Email without leading whitespace must not open @file popup", model.isFilePopupOpen)

            model.clearInput()
            model.insertInput("inspect @")
            assertTrue("Typing '@' after space must open @file popup", model.isFilePopupOpen)
            val all = model.fileMatches()
            assertTrue("Must include workspace files: $all", "README.md" in all && "src/main/FullScreenTuiModel.kt" in all)
            assertFalse("Must ignore .git/build/node_modules: $all", all.any { it.startsWith(".git/") || it.startsWith("build/") || it.startsWith("node_modules/") })

            model.insertInput("fstm")
            assertEquals("src/main/FullScreenTuiModel.kt", model.fileMatches().firstOrNull())
            val plain = model.renderFrame(84, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
            assertTrue("Popup must render above composer:\n$plain", "Files (@fstm)" in plain && "FullScreenTuiModel.kt" in plain)

            assertTrue(model.acceptFileSelection())
            assertEquals("inspect @src/main/FullScreenTuiModel.kt ", model.inputText)
            assertFalse(model.isFilePopupOpen)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun followUpQueuePreservesFifoOrderAndRendersCountInActivityBar() {
        val model = newModel(ready = true)
        model.startTurnUi()
        model.enqueueFollowUp("first follow-up")
        model.enqueueFollowUp("second follow-up")
        model.enqueueFollowUp("third follow-up")

        val plain = model.renderFrame(100, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Activity bar must show FIFO count and next item:\n$plain", "queued (3): first follow-up" in plain)
        assertEquals("first follow-up", model.dequeueFollowUp())
        assertEquals("second follow-up", model.dequeueFollowUp())
        assertEquals("third follow-up", model.dequeueFollowUp())
        assertEquals(null, model.dequeueFollowUp())
    }

    @Test
    fun contextUsesLatestModelRoundNotTurnSumAndPlanBadgeAndTodoRollbackWork() {
        val model = FullScreenTuiModel(TuiTheme(ansi = true), TuiRedactor())
        val init = InitializeResult(protocolVersion = 3, serverName = "bothy-desktop-server", serverVersion = "0.1.0", workspaceRoot = "/tmp/demo", approvalMode = ApprovalMode.ASK)
        val cfg = ConfigSnapshotDto(revision = 1L, providerId = "deepseek", model = "deepseek-chat", baseUrl = "https://api.deepseek.com/v1", wire = "chat_completions", approvalMode = ApprovalMode.ASK, hasApiKey = true)
        val ws = WorkspaceStatusResult("/tmp/demo", "default", "/tmp/store", "1.0.0", contextWindowTokens = 128_000L, planMode = true)
        model.applySnapshot(TuiHostSnapshot(init, cfg, ws), sessionId = "s-ctx", policy = ApprovalMode.ASK)
        assertEquals(128_000L, model.contextWindowTokens)
        assertTrue(model.planMode)

        model.startTurnUi()
        model.onTraceEvent(TuiTraceEvent.UsageSnapshot(UsageDto(inputTokens = 8_000, outputTokens = 400)))
        model.onTraceEvent(TuiTraceEvent.UsageSnapshot(UsageDto(inputTokens = 12_000, outputTokens = 400)))
        model.finishTurnUi(
            TuiTurnSummary("s-ctx", "u1", TurnStatus.COMPLETED, "done", usage = UsageDto(inputTokens = 20_000, outputTokens = 800), durationMs = 2_000L),
        )
        assertEquals("ctx must reflect latest round (12400), not multi-round sum (20800)", 12_400, model.contextUsedTokens)

        val todoArgs = """{"todos":[{"id":"1","content":"Draft plan","status":"in_progress"}]}"""
        model.onTraceEvent(TuiTraceEvent.ToolStarted("td-1", "update_todo", todoArgs))
        assertTrue("update_todo must NOT commit before completion", model.activeTodos().isEmpty())
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("td-1", "update_todo", todoArgs, """{"ok":false}""", "FAILED"))
        assertTrue("Failed update_todo must not pollute todoTracker", model.activeTodos().isEmpty())
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("td-2", "update_todo", todoArgs, """{"ok":true}""", "COMPLETED"))
        assertEquals(listOf("Draft plan"), model.activeTodos().map { it.content })

        val frame = model.renderFrame(110, 24)
        frame.rows.forEach { row -> assertEquals(110, TuiTheme.visibleWidth(row)) }
        val header = TuiTheme.stripAnsi(frame.rows.first())
        val footer = frame.rows.takeLast(2).joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Header must show PLAN badge:\n$header", "[PLAN]" in header)
        assertTrue("Footer must show PLAN badge and accurate latest-round ctx:\n$footer", "PLAN" in footer && "ctx 12.4k/128k" in footer && "left 115k (90%)" in footer)
    }

    @Test
    fun steerForkTasksAndLiveChildAgentSubscriptionUseCanonicalRpcs() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 128)
        val seenRequests = CopyOnWriteArrayList<Pair<String, String>>()
        val serverPeer = JsonRpcPeer(
            channel = serverCh, scope = scope,
            onRequest = { req -> seenRequests += (req.method to req.params.toString()); mockRpcResult(req.method) },
            onNotification = { /* no-op */ },
        ).also { it.start() }
        val session = TuiClientSession(AppClient(clientCh, scope))
        val model = newModel(ready = true)
        val inspector = TuiChildInspector(session, model, scope) { block -> block() }
        try {
            session.initialize(); session.createAndFocusSession()
            assertEquals(SteerOutcome.ACCEPTED, session.steerTurn("focus on tests").outcome)
            assertEquals("proc-1", session.listDesktopProcesses().processes.single().processId)
            assertTrue(session.killDesktopProcess("proc-1").ok)
            assertTrue(session.compactSession("focus on diff").compacted)
            val (forked, _) = session.forkAndFocusSession("branch-1")
            assertEquals("s-fork", forked.sessionId)
            assertTrue(model.buildTasksCardLines(listOf(DesktopProcessItemDto("proc-1", "s-1", "npm run dev", status = "RUNNING", elapsedMs = 2_500L))).any { "proc-1" in TuiTheme.stripAnsi(it) })

            seenRequests.clear()
            val child = TuiDockAgent("m1", "s-child", "@worker", "worker", running = true, failed = false, stateLabel = "running", isSwarm = true)
            inspector.open(child)
            withTimeout(2_000L) {
                while (seenRequests.none { (m, p) -> m == ClientRequests.SESSION_SUBSCRIBE.name && "s-child" in p && "\"focus\":false" in p } || model.inspectedEntries.isEmpty()) delay(15L)
            }
            serverPeer.notify(ServerNotifications.ITEM_DELTA, ItemDeltaNotification("s-child", "t1", "a1.msg", "live delta chunk"))
            withTimeout(2_000L) { while (model.inspectedEntries.none { it is TranscriptEntry.AssistantBlock && "live delta chunk" in it.text.toString() }) delay(15L) }
            inspector.close()
            withTimeout(2_000L) { while (seenRequests.none { (m, p) -> m == ClientRequests.SESSION_UNSUBSCRIBE.name && "s-child" in p }) delay(15L) }
            assertEquals(true, FullScreenExtraFlows.parsePlanModeArg("on", false))
            assertEquals(false, FullScreenExtraFlows.parsePlanModeArg("", true))
        } finally {
            serverPeer.close(); session.client.close(); scope.cancel()
        }
    }

    private fun mockRpcResult(method: String) = when (method) {
        ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(serverName = "mock"))
        ClientRequests.CONFIG_GET.name -> ProtocolJson.encodeToJsonElement(ConfigSnapshotDto.serializer(), ConfigSnapshotDto(1L, "mock", "m", "http://127.0.0.1/mock", "mock"))
        DesktopExtensionMethods.WORKSPACE_STATUS.name -> ProtocolJson.encodeToJsonElement(WorkspaceStatusResult.serializer(), WorkspaceStatusResult("/repo", "default", "/store", "1.0.0", contextWindowTokens = 128_000L, planMode = false))
        ClientRequests.SESSION_CREATE.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("s-1", title = "root", status = SessionStatus.IDLE))
        ClientRequests.SESSION_FORK.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("s-fork", title = "branch-1", status = SessionStatus.IDLE))
        ClientRequests.SESSION_OPEN.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("s-fork", title = "branch-1", status = SessionStatus.IDLE))
        ClientRequests.SESSION_READ.name -> ProtocolJson.encodeToJsonElement(SessionReadResult.serializer(), SessionReadResult(summary = SessionSummaryDto("s-child", status = SessionStatus.IDLE, headSeq = 1L), cursorSeq = 1L, items = listOf(SessionItemDto("i1", "t1", "user_message", text = "hi"))))
        ClientRequests.SESSION_SUBSCRIBE.name -> ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult("s-child", 1L))
        ClientRequests.TURN_STEER.name -> ProtocolJson.encodeToJsonElement(TurnSteerResult.serializer(), TurnSteerResult("s-1", "t1", SteerOutcome.ACCEPTED, 2L))
        DesktopExtensionMethods.PROCESSES_LIST.name -> ProtocolJson.encodeToJsonElement(DesktopProcessesListResult.serializer(), DesktopProcessesListResult(listOf(DesktopProcessItemDto("proc-1", "s-1", "npm run dev", status = "RUNNING", elapsedMs = 2_500L))))
        DesktopExtensionMethods.PROCESS_KILL.name -> ProtocolJson.encodeToJsonElement(DesktopProcessKillResult.serializer(), DesktopProcessKillResult(true, "proc-1", status = "EXITED", terminationVerified = true, message = "Stopped"))
        DesktopExtensionMethods.SESSION_COMPACT.name -> ProtocolJson.encodeToJsonElement(DesktopSessionCompactResult.serializer(), DesktopSessionCompactResult(true, "s-1", compacted = true, message = "Compacted"))
        else -> JsonNull
    }
}
