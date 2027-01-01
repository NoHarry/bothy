package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.SwarmMemberDto
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.io.StringReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.jline.utils.NonBlockingReaderImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TuiPolishAndStreamingTest {
    @Test
    fun cacheHitRatePercentUsesInclusiveInputTokensDenominator() {
        val reported = UsageDto(inputTokens = 44_059, outputTokens = 3_461, cacheReadTokens = 31_232)
        assertEquals(70.8867, reported.cacheHitRatePercent(), 0.01)

        assertEquals(100.0, UsageDto(inputTokens = 1_000, cacheReadTokens = 1_000).cacheHitRatePercent(), 0.001)
        assertEquals(0.0, UsageDto(inputTokens = 7_445, cacheReadTokens = 0).cacheHitRatePercent(), 0.001)
        assertEquals(60.0, UsageDto(inputTokens = 0, cacheReadTokens = 600, cacheWriteTokens = 400).cacheHitRatePercent(), 0.001)
        assertEquals(50.0, UsageDto(inputTokens = 0, cacheReadTokens = Int.MAX_VALUE, cacheWriteTokens = Int.MAX_VALUE).cacheHitRatePercent(), 0.01)
    }

    @Test
    fun unifiedRailAndLayoutMatrixHoldAcrossSizesPopupsAndShortTerminals() {
        val swarmState = sampleSwarmState(secretBody = "Mapped 4 core modules secret-XYZ")
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(setOf("secret-XYZ")), "in-process", swarmState)
        applySampleSnapshot(model)
        model.appendUserMessage("你看下这个项目的结构")
        model.onTraceEvent(TuiTraceEvent.AssistantMessage("a1", "第一段总结\n\n```text\nA -> B\n```\n", isFinal = true))
        model.finishTurnUi(sampleTurnSummary())

        for ((w, h) in listOf(48 to 14, 80 to 20, 116 to 14, 116 to 24, 160 to 24)) {
            val frame = model.renderFrame(w, h)
            assertEquals("Exact row count for ${w}x${h}", h, frame.rows.size)
            frame.rows.forEach { row -> assertEquals("Exact col width for ${w}x${h}", w, TuiTheme.visibleWidth(row)) }
            val plain = frame.rows.map(TuiTheme::stripAnsi)
            assertFalse("Board preview in top dock must redact secrets", "secret-XYZ" in plain.joinToString("\n"))
            if (w >= 80) assertRailEdgesAligned(plain, w)
        }

        // Verify slash popup at 160 cols never mismatches box border width vs selected row width.
        model.insertInput("/")
        val popupFrame = model.renderFrame(160, 24)
        assertEquals(24, popupFrame.rows.size)
        popupFrame.rows.forEach { row -> assertEquals(160, TuiTheme.visibleWidth(row)) }
        val popupPlain = popupFrame.rows.map(TuiTheme::stripAnsi)
        val topBorder = popupPlain.first { "Commands" in it && "╭" in it }
        val selectedRow = popupPlain.first { "❯ /connect" in it }
        assertEquals("Popup border and body right edge must match at 160 cols", rightEdgeCol(topBorder), rightEdgeCol(selectedRow))
    }

    @Test
    fun redactorHandlesOverlappingSecretsZeroHoldbackAndReasoningCompleted() {
        val secrets = setOf("demo", "demo-VALUE", "sk-proj-" + "A".repeat(80))
        val redactor = TuiRedactor(secrets)
        val emitted = mutableListOf<String>()
        val stream = redactor.Stream { ev -> if (ev is TuiTraceEvent.TextDelta) emitted += ev.text }

        stream.onEvent(TuiTraceEvent.TextDelta("i1", "你好"))
        assertEquals(listOf("你好"), emitted)

        // Overlapping secrets split across chunks must match full clean() with zero suffix leak.
        val out = StringBuilder()
        val s2 = redactor.Stream { ev -> if (ev is TuiTraceEvent.TextDelta) out.append(ev.text) }
        s2.onEvent(TuiTraceEvent.TextDelta("i2", "before demo"))
        s2.onEvent(TuiTraceEvent.TextDelta("i2", "-VALUE after"))
        s2.finish("i2")
        assertEquals("before [redacted] after", out.toString())

        val cleanedReasoning = redactor.cleanEvent(TuiTraceEvent.ReasoningCompleted("r1", "token demo-VALUE")) as TuiTraceEvent.ReasoningCompleted
        assertEquals("token [redacted]", cleanedReasoning.finalText)
    }

    @Test
    fun streamPacerSmoothsBurstsHonorsAgeCapAndPreservesOrder() {
        val clock = AtomicLong(0L)
        val pacer = TuiStreamPacer(clockNanos = { clock.get() })
        val out = StringBuilder()

        pacer.enqueue(TuiTraceEvent.TextDelta("a1", "Hi"), clock.get())
        assertTrue(pacer.drainFrame(clock.get()) { out.append(it.text) })
        assertEquals("Hi", out.toString())

        val burst = "这是一段用于测试中转站攒包后平滑流式输出的中文长句子。"
        pacer.enqueue(TuiTraceEvent.TextDelta("a1", burst), clock.get())
        var ticks = 0
        while (pacer.hasPending()) {
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(20L))
            pacer.drainFrame(clock.get()) { out.append(it.text) }
            ticks++
        }
        assertTrue("Burst should spread smoothly across ticks ($ticks)", ticks in 3..12)
        assertEquals("Hi$burst", out.toString())

        // Age cap (>= 220ms) forces immediate convergence so queued text never lags indefinitely.
        val aged = "y".repeat(200)
        val agedOut = StringBuilder()
        pacer.enqueue(TuiTraceEvent.TextDelta("a2", aged), 0L)
        pacer.drainFrame(TimeUnit.MILLISECONDS.toNanos(250L)) { agedOut.append(it.text) }
        assertEquals(aged, agedOut.toString())
        assertFalse(pacer.hasPending())
    }

    @Test
    fun incrementalCachePrunesTransientCardsRecomputesToolGroupsAndMatchesTrailingNewline() {
        val theme = TuiTheme(ansi = true)
        val sample = "先看架构：\n- 第一点 `core`\n\n```kotlin\nfun demo() = 42\n```\n"
        val renderer = FullScreenTranscriptRenderer(theme, TuiRedactor())
        val block = TranscriptEntry.AssistantBlock("a1")
        for (i in sample.indices step 3) {
            block.text.append(sample.substring(i, (i + 3).coerceAtMost(sample.length)))
            renderer.renderEntries(listOf(block), contentWidth = 80, showDetails = false)
        }
        val streamed = renderer.renderEntries(listOf(block), contentWidth = 80, showDetails = false)
        block.completed = true
        val finalized = renderer.renderEntries(listOf(block), contentWidth = 80, showDetails = false)
        assertEquals("Streaming trailing newline must match completed render", finalized, streamed)

        // Repeated transient Board Posts cards during child inspection must not leak cache entries.
        val swarmState = sampleSwarmState(secretBody = "Mapped modules")
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(), "in-process", swarmState)
        model.beginInspectAgent(model.dockAgents().first())
        repeat(50) { model.renderFrame(100, 24) }
        assertTrue("Transcript cache must stay bounded across repeated frames: ${model.transcriptCacheSizeForTests()}", model.transcriptCacheSizeForTests() <= 4)

        // Expanded thinking must wrap with 'thinking: ' prefix accounted for so CJK chars are never lost.
        val longChinese = "测".repeat(60)
        val thinkBlock = TranscriptEntry.AssistantBlock("th1", completed = true, reasoningCompleted = true).apply { reasoning.append(longChinese) }
        val expandedThink = renderer.renderEntries(listOf(thinkBlock), contentWidth = 80, showDetails = true).joinToString("") { TuiTheme.stripAnsi(it) }
        assertEquals("Expanded thinking must preserve all 60 CJK chars", 60, expandedThink.count { it == '测' })

        // Tool grouping signature must refresh when a middle block is removed on retry.
        val t1 = TranscriptEntry.ToolBlock("t1", "read_file", "a.kt", status = "COMPLETED")
        val mid = TranscriptEntry.AssistantBlock("m1", completed = true).apply { text.append("retry me") }
        val t2 = TranscriptEntry.ToolBlock("t2", "read_file", "b.kt", status = "COMPLETED")
        renderer.renderEntries(listOf(t1, mid, t2), contentWidth = 80)
        val regrouped = renderer.renderEntries(listOf(t1, t2), contentWidth = 80).map(TuiTheme::stripAnsi)
        assertTrue("First tool must switch to ├─ after middle block removed: $regrouped", regrouped[0].startsWith("├─ "))
        assertTrue("Second tool must switch to └─ after middle block removed: $regrouped", regrouped[1].startsWith("└─ "))
    }

    @Test
    fun speedMeterAndSwarmStateDistinguishDraftingToolWaitAndSilentStalls() {
        val now = AtomicLong(1_000L)
        val meter = TuiSpeedMeter(clockMs = { now.get() })
        meter.startTurn(1_000L)
        meter.onUsageSnapshot(UsageDto(inputTokens = 100, outputTokens = 40), 2_000L)
        assertEquals(40.0, meter.lastExactTokPerSec!!, 0.1)

        // New turn: tool pause hides stale previous-turn speed; tool completion resets idle timer.
        now.set(10_000L); meter.startTurn(10_000L)
        now.set(30_000L); assertNull(meter.liveRate().first); assertEquals(20_000L, meter.idleMillis())
        meter.onToolStarted(30_000L); assertNull(meter.liveRate().first)
        now.set(140_000L); meter.onToolCompleted(140_000L)
        now.set(140_001L); assertEquals(1L, meter.idleMillis())

        val swarmState = sampleSwarmState(secretBody = "Mapped 4 core modules")
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(), "in-process", swarmState)
        model.startTurnUi()
        model.onTraceEvent(TuiTraceEvent.ToolCallDrafting("t.toolprep.swarm_add#4", "swarm_add#4", 1024))
        assertTrue("Drafting label must stay honest: ${model.spinnerLabel}", model.spinnerLabel.startsWith("Drafting swarm_add #4"))

        // Parallel tools: finishing tool #1 must not clear active swarm_wait tracking.
        model.onTraceEvent(TuiTraceEvent.ToolStarted("w1", "swarm_wait", "{}"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("t2", "read_file", """{"path":"a.kt"}"""))
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("t2", "read_file", "{}", "ok", "COMPLETED"))
        assertTrue(model.hasRunningTool("swarm_wait"))
        val plain = model.renderFrame(116, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Swarm activity must use accurate running/parked wording:\n$plain", "Swarm 1 running · 1 parked · #5" in plain)
        assertTrue("Top dock must show Ctrl+B shortcut:\n$plain", "Ctrl+B board" in plain)
        assertEquals(TuiKeyEvent.CtrlB, TuiKeyReader.readNext(NonBlockingReaderImpl("ctrl-b", StringReader("\u0002")), 50L))
    }

    @Test
    fun boundedBatchNeverDropsEvent65AcrossLimitBoundaries() {
        for (total in listOf(63, 64, 65, 129)) {
            val queue = ArrayDeque((1..total).toList())
            val seen = mutableListOf<Int>()
            while (queue.isNotEmpty()) {
                val first = queue.removeFirst()
                assertTrue(runBoundedBatch(first, FullScreenTuiApp.MAX_BATCH_EVENTS, { queue.removeFirstOrNull() }) { item ->
                    seen += item
                    if (item == 65) BatchStep.STOP_BATCH else BatchStep.CONTINUE
                })
            }
            assertEquals("Total $total events must all be processed without dropping #65", (1..total).toList(), seen)
        }
    }

    @Test
    fun approvalModalStaysVisibleOnShortScreenAndCannotBePreemptedByAsyncModal() {
        val swarmState = sampleSwarmState(secretBody = "Working")
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(), "in-process", swarmState)
        applySampleSnapshot(model)
        val req = ApprovalRequestParams(
            sessionId = "s-1", turnId = "t-1", approvalId = "apr-1", callId = "call-1",
            tool = "exec_command", argumentsJson = """{"command":"rm -rf /tmp/demo"}""",
            domain = "shell", reason = "Delete temp dir", alwaysAsk = false,
        )
        var decided: ApprovalDecision? = null
        model.openApproval(FullScreenModal.Approval(req, allowSessionRemember = true, selectedIndex = 2) { decided = it })

        // Async /models picker or clear must not clobber active approval.
        val asyncPicker = FullScreenModal.Picker("Select Model", items = emptyList(), onConfirm = {})
        model.modal = asyncPicker
        assertTrue(model.modal is FullScreenModal.Approval)
        model.modal = null
        assertTrue(model.modal is FullScreenModal.Approval)

        val frame = model.renderFrame(116, 15)
        assertEquals(15, frame.rows.size)
        assertTrue("Short-screen approval must render options visibly", model.lastApprovalOptionsVisible)
        val plain = frame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Command args must be visible on 116x15:\n$plain", "$ rm -rf /tmp/demo" in plain)
        assertTrue("Allow once option must be visible:\n$plain", "Allow once" in plain)
        assertTrue("Deny option must be visible:\n$plain", "Deny" in plain)

        model.clearApproval()
        assertNull(decided)
        assertNull(model.activeApproval)
    }

    @Test
    fun terminalGuardsSpeedDedupSurrogatesAndSwarmLivenessSemanticsHold() {
        val secret = "tok-SECRET-999"
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(setOf(secret)), "in-process", sampleSwarmState(secretBody = "ok"))
        model.startTurnUi()

        // Single-counted speed across arrival + paced reveal.
        val payload = "a".repeat(36)
        val delta = TuiTraceEvent.TextDelta("p1", payload, attemptId = "att1")
        assertTrue(model.isTextDeltaAccepted(delta))
        model.recordArrivalDelta(payload.length)
        model.onPacedTraceEvent(delta)
        assertEquals(36, model.speedMeter.roundDeltaCharsForTests())

        // Invalidated attempt rejects late resurrection deltas; same-length final update invalidates cache.
        model.onTraceEvent(TuiTraceEvent.OutputInvalidated("t1", "att1", listOf("p1"), "retry"))
        model.onTraceEvent(TuiTraceEvent.TextDelta("p1", "ghost", attemptId = "att1"))
        assertFalse("ghost" in model.renderFrame(100, 20).rows.joinToString("\n") { TuiTheme.stripAnsi(it) })
        model.onTraceEvent(TuiTraceEvent.AssistantMessage("p2", "abc", isFinal = true))
        assertTrue("abc" in model.renderFrame(100, 20).rows.joinToString("\n") { TuiTheme.stripAnsi(it) })
        model.onTraceEvent(TuiTraceEvent.AssistantMessage("p2", "xyz", isFinal = true))
        val updated = model.renderFrame(100, 20).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Same-length update must invalidate transcript cache", "xyz" in updated && "abc" !in updated)

        // Late ToolStarted after ToolCompleted must not revert completed tool back to RUNNING.
        model.onTraceEvent(TuiTraceEvent.ToolCompleted("tc1", "read_file", "{}", "ok", "COMPLETED"))
        model.onTraceEvent(TuiTraceEvent.ToolStarted("tc1", "read_file", "{}"))
        assertFalse(model.hasRunningTool("read_file"))

        // Inspected subagent reconciles canonical AssistantMessage and rejects late deltas.
        val agent = model.dockAgents().first()
        model.beginInspectAgent(agent)
        model.applyInspectedTraceEvent(agent.sessionId, TuiTraceEvent.TextDelta("sub1", "ab"))
        model.applyInspectedTraceEvent(agent.sessionId, TuiTraceEvent.AssistantMessage("sub1", "abc", isFinal = true))
        model.applyInspectedTraceEvent(agent.sessionId, TuiTraceEvent.TextDelta("sub1", "!"))
        val childBlock = model.inspectedEntries.filterIsInstance<TranscriptEntry.AssistantBlock>().single()
        assertEquals("abc", childBlock.text.toString())
    }

    @Test
    fun surrogatePairsTruncateAfterRedactAndSwarmLivenessCountsHold() {
        val secret = "tok-SECRET-999"
        val emojiOut = mutableListOf<String>()
        val emptyStream = TuiRedactor().Stream { ev -> if (ev is TuiTraceEvent.TextDelta) emojiOut += ev.text }
        emptyStream.onEvent(TuiTraceEvent.TextDelta("e1", "\uD83D"))
        emptyStream.onEvent(TuiTraceEvent.TextDelta("e1", "\uDE00"))
        assertEquals(listOf("\uD83D\uDE00"), emojiOut)

        val agent = TuiDockAgent("m1", "s-m1", "@arch-analyst", "explorer", running = true, failed = false, stateLabel = "running", isSwarm = true)
        val longBoardMsg = BoardMessageDto(9L, "m1", "name-$secret", body = "x".repeat(135) + secret, createdAtEpochMillis = 2000L)
        val boardCard = buildInspectedBoardCard(agent, listOf(longBoardMsg), TuiRedactor(setOf(secret)))!!
        assertFalse(secret in boardCard.lines.joinToString("\n"))
        assertTrue(TuiSwarmCommandParser.parseSwarm("open the workspace") is ParsedSwarmCommand.LaunchTask)
        assertTrue(TuiSwarmCommandParser.parseSwarm("open") is ParsedSwarmCommand.ToggleOrShow)

        val st = TuiSwarmState()
        val snapStatus = SwarmStatusResult(
            sessionId = "s-2", treeId = "tr-2", boardHeadSeq = 3L, stalled = false,
            members = listOf(SwarmMemberDto("m1", "a", "explorer", "sm1", state = SwarmMemberStateDto.CLOSED, generation = 1L)),
            tasks = emptyList(),
        )
        st.applyStatus(snapStatus)
        val firstTs = st.snapshot().lastEventAtMillis
        Thread.sleep(15)
        st.applyStatus(snapStatus)
        assertEquals("Identical status snapshot must not bump lastEventAtMillis", firstTs, st.snapshot().lastEventAtMillis)
        val dock = TuiTopDockRenderer(TuiTheme(ansi = false))
        val dockRender = dock.render(dock.collectAgents(st.snapshot(), emptyList()), emptyList(), null, false, true, 100, 24, 96, 2, 0)
            .rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("CLOSED member should count as done, not parked:\n$dockRender", "1 done" in dockRender && "parked" !in dockRender)
    }

    @Test
    fun bottomWorkingDockAutoCompactsDuringStreamingFoldsToolRunsAndGuardsReasoning() {
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(), "in-process", sampleSwarmState(secretBody = "Found 4 modules"))
        applySampleSnapshot(model)
        model.appendUserMessage("/swarm 分析架构")
        model.startTurnUi()
        model.onTraceEvent(TuiTraceEvent.ReasoningDelta("r1", "plan"))
        model.onTraceEvent(TuiTraceEvent.ReasoningCompleted("r1", "COMPLETE"))
        model.onTraceEvent(TuiTraceEvent.ReasoningDelta("r1", "LATE"))
        for (i in 1..3) {
            model.onTraceEvent(TuiTraceEvent.ToolStarted("s$i", "swarm_add", """{"name":"w$i"}"""))
            model.onTraceEvent(TuiTraceEvent.ToolCompleted("s$i", "swarm_add", """{"name":"w$i"}""", """{"ok":true}""", "COMPLETED"))
        }
        val workingPlain = model.renderFrame(116, 24).rows.map(TuiTheme::stripAnsi)
        val agentsRow = workingPlain.indexOfFirst { "── Agents (" in it }
        val foldedRow = workingPlain.indexOfFirst { "▸ Ran 3 actions (3 Spawn)" in it }
        assertTrue("Folded tool summary must appear above bottom dock ($foldedRow vs $agentsRow)", foldedRow in 2 until agentsRow)
        assertFalse("Late reasoning delta must not resurrect or append", "LATE" in workingPlain.joinToString("\n"))

        // Streaming prose auto-compacts bottom dock to 1 row, leaving >= 15 rows of viewport on 116x24.
        val longProse = (1..16).joinToString("\n") { "第 $it 行流式正文输出，用于验证底部工作区自动收缩释放大阅读空间。" }
        model.onTraceEvent(TuiTraceEvent.TextDelta("a1", longProse))
        val streamPlain = model.renderFrame(116, 24).rows.map(TuiTheme::stripAnsi)
        val visibleProseLines = streamPlain.count { "流式正文输出" in it }
        assertTrue("Streaming on 116x24 must show >= 14 lines of prose (got $visibleProseLines)", visibleProseLines >= 14)
        assertEquals(TuiKeyEvent.CtrlT, TuiKeyReader.readNext(NonBlockingReaderImpl("ctrl-t", StringReader("\u0014")), 50L))
    }

    @Test
    fun hiddenReasoningSpeedIdleParkedDockAndFooterWaitingOmissionWorkCleanly() {
        // Hidden encrypted reasoning (2600 out tokens over 34.2s, final text burst in last 0.5s) must not spike to 4600 tok/s.
        val now = AtomicLong(1_000L)
        val meter = TuiSpeedMeter(clockMs = { now.get() })
        meter.startTurn(1_000L)
        now.set(34_640L); meter.onGenerationDelta(180, 34_640L)
        now.set(35_200L); meter.onUsageSnapshot(UsageDto(inputTokens = 9_100, outputTokens = 2_600), 35_200L)
        val rate = meter.lastExactTokPerSec!!
        assertTrue("Hidden reasoning speed must reflect whole 34.2s round (~76 tok/s), got $rate", rate in 70.0..85.0)

        // During initial Thinking wait, Footer 1 must not duplicate "waiting Ns" below Activity bar.
        val parkedSwarm = TuiSwarmState().apply {
            applyStatus(
                SwarmStatusResult(
                    sessionId = "s-1", treeId = "tr-1", boardHeadSeq = 6L, stalled = false,
                    members = listOf(
                        SwarmMemberDto("m1", "arch", "explorer", "s-m1", state = SwarmMemberStateDto.PARKED, generation = 1L),
                        SwarmMemberDto("m2", "docs", "explorer", "s-m2", state = SwarmMemberStateDto.PARKED, generation = 1L),
                    ),
                    tasks = emptyList(),
                ),
            )
        }
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(), "in-process", parkedSwarm)
        applySampleSnapshot(model)
        model.startTurnUi()
        val runningFooter = model.renderFrame(116, 24).rows.takeLast(2).joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertFalse("Footer must not show redundant waiting/connecting label:\n$runningFooter", "waiting " in runningFooter || "connecting" in runningFooter)

        // Once turn finishes and all members are parked, idle bottom dock auto-hides and Footer 2 hints Ctrl+B swarm count.
        model.finishTurnUi(sampleTurnSummary())
        val idlePlain = model.renderFrame(116, 24).rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertFalse("Idle parked-only dock must hide after turn completes:\n$idlePlain", "── Agents (" in idlePlain)
        assertTrue("Footer 2 must keep subtle Ctrl+B swarm hint:\n$idlePlain", "ctrl+b swarm (2)" in idlePlain)
    }

    private fun applySampleSnapshot(model: FullScreenTuiModel) {
        val init = InitializeResult(
            protocolVersion = 3,
            serverName = "bothy-desktop-server",
            serverVersion = "1.0.1",
            workspaceRoot = "C:\\E\\project\\AdapterNew",
            approvalMode = ApprovalMode.APPROVE_ALL,
        )
        val cfg = ConfigSnapshotDto(
            revision = 1L, providerId = "openai", model = "gpt-6.3-astra",
            baseUrl = "https://api.noharry.cc/v1", wire = "responses",
            approvalMode = ApprovalMode.APPROVE_ALL, hasApiKey = true, reasoningEffort = "medium",
        )
        val ws = WorkspaceStatusResult("C:\\E\\project\\AdapterNew", "default", "/tmp/store", "1.0.2")
        model.applySnapshot(TuiHostSnapshot(init, cfg, ws), sessionId = "s-1", policy = ApprovalMode.APPROVE_ALL)
        model.contextWindowTokens = 400_000L
    }

    private fun sampleTurnSummary() = TuiTurnSummary(
        "s-1", "t-1", TurnStatus.COMPLETED, "done",
        usage = UsageDto(inputTokens = 44_059, outputTokens = 3_461, cacheReadTokens = 31_232),
        durationMs = 129_200L, toolCallCount = 10, sessionTitle = "你看下这个项目的结构",
    )

    private fun sampleSwarmState(secretBody: String): TuiSwarmState = TuiSwarmState().apply {
        applyStatus(
            SwarmStatusResult(
                sessionId = "s-1", treeId = "tr-1", boardHeadSeq = 4L, stalled = false,
                members = listOf(
                    SwarmMemberDto("m1", "arch-analyst", "explorer", "s-m1", state = SwarmMemberStateDto.RUNNING, generation = 1L),
                    SwarmMemberDto("m2", "api-analyst", "explorer", "s-m2", state = SwarmMemberStateDto.PARKED, generation = 1L),
                ),
                tasks = emptyList(),
            ),
        )
        applyBoardUpdated(
            BoardUpdatedNotification(
                sessionId = "s-1", treeId = "tr-1", headSeq = 5L,
                message = BoardMessageDto(seq = 5L, fromMemberId = "m1", fromName = "arch-analyst", body = secretBody, createdAtEpochMillis = 1000L),
            ),
        )
    }

    private fun assertRailEdgesAligned(plain: List<String>, width: Int) {
        val composerTop = plain[plain.size - 5]
        val expectedLeft = leadingCols(composerTop)
        val expectedRight = rightEdgeCol(composerTop)
        val dockHeader = plain.firstOrNull { "── Agents (" in it }
        val checks = buildList {
            add("header" to plain[0]); add("rule" to plain[1])
            add("footer2" to plain[plain.size - 1])
            if (width >= 100) add("footer1" to plain[plain.size - 2])
            if (dockHeader != null) add("dockHeader" to dockHeader)
        }
        for ((name, row) in checks) {
            assertEquals("$name left (w=$width)", expectedLeft, leadingCols(row))
            assertEquals("$name right (w=$width)", expectedRight, rightEdgeCol(row))
        }
        assertEquals("footer1 left (w=$width)", expectedLeft, leadingCols(plain[plain.size - 2]))
    }

    private fun leadingCols(line: String): Int = TuiTheme.displayWidth(line.takeWhile { it == ' ' })

    private fun rightEdgeCol(line: String): Int = TuiTheme.displayWidth(line.trimEnd())
}
