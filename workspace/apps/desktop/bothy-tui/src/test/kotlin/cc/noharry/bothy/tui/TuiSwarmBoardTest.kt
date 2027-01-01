package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.AssignmentDto
import cc.noharry.agent.appserver.protocol.AssignmentListResult
import cc.noharry.agent.appserver.protocol.AssignmentModeDto
import cc.noharry.agent.appserver.protocol.AssignmentResultDto
import cc.noharry.agent.appserver.protocol.AssignmentResultStatusDto
import cc.noharry.agent.appserver.protocol.AssignmentStateDto
import cc.noharry.agent.appserver.protocol.AssignmentUpdatedNotification
import cc.noharry.agent.appserver.protocol.BoardMessageDto
import cc.noharry.agent.appserver.protocol.BoardTaskDto
import cc.noharry.agent.appserver.protocol.BoardUpdatedNotification
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionStatus
import cc.noharry.agent.appserver.protocol.SessionSubscribeResult
import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.SwarmCloseResult
import cc.noharry.agent.appserver.protocol.SwarmLaunchMemberSpecDto
import cc.noharry.agent.appserver.protocol.SwarmLaunchParams
import cc.noharry.agent.appserver.protocol.SwarmLaunchResult
import cc.noharry.agent.appserver.protocol.SwarmMemberDto
import cc.noharry.agent.appserver.protocol.SwarmMemberStateDto
import cc.noharry.agent.appserver.protocol.SwarmPostResult
import cc.noharry.agent.appserver.protocol.SwarmRosterChangedNotification
import cc.noharry.agent.appserver.protocol.SwarmStatusResult
import cc.noharry.agent.appserver.protocol.TurnCompletedNotification
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStartResult
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.DesktopTransports
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import cc.noharry.bothy.desktop.protocol.WorktreeDiffResult
import cc.noharry.bothy.desktop.protocol.WorktreeDiscardResult
import cc.noharry.bothy.desktop.protocol.WorktreeIntegrateResult
import cc.noharry.bothy.desktop.protocol.WorktreeListResult
import cc.noharry.bothy.desktop.protocol.WorktreeSummaryDto
import cc.noharry.bothy.desktop.server.DesktopLauncher
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TuiSwarmBoardTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    private fun sampleMember(state: SwarmMemberStateDto = SwarmMemberStateDto.RUNNING): SwarmMemberDto =
        SwarmMemberDto("m-w1", "worker-1", "WORKER", "s-1:sub-1", workspaceId = "wt-1", state = state, generation = 1L)

    private fun sampleWorktree(): WorktreeSummaryDto = WorktreeSummaryDto(
        workspaceId = "wt-1", swarmId = "s-1", memberId = "m-w1", role = "WORKER",
        baseSha = "abc1234567890", branch = "bothy-swarm/s-1/m-w1", checkoutPath = "/tmp/wt-1",
        state = "ACTIVE", dirty = true, changedFiles = listOf("src/App.kt"),
    )

    private fun buildMockPeer(serverCh: cc.noharry.agent.appserver.protocol.transport.MessageChannel, scope: CoroutineScope): JsonRpcPeer =
        JsonRpcPeer(
            channel = serverCh, scope = scope,
            onRequest = { req -> encodeMockResponse(req.method) },
            onNotification = { /* no-op */ },
        ).also { it.start() }

    private fun encodeMockResponse(method: String) = when (method) {
        ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(InitializeResult.serializer(), InitializeResult(serverName = "mock"))
        ClientRequests.CONFIG_GET.name -> ProtocolJson.encodeToJsonElement(ConfigSnapshotDto.serializer(), ConfigSnapshotDto(1L, "mock", "m", "http://127.0.0.1/mock", "mock"))
        DesktopExtensionMethods.WORKSPACE_STATUS.name -> ProtocolJson.encodeToJsonElement(WorkspaceStatusResult.serializer(), WorkspaceStatusResult("/repo", "default", "/store", "1.0.0"))
        ClientRequests.SESSION_CREATE.name -> ProtocolJson.encodeToJsonElement(SessionSummaryDto.serializer(), SessionSummaryDto("s-1", title = "root", status = SessionStatus.IDLE))
        ClientRequests.SESSION_SUBSCRIBE.name -> ProtocolJson.encodeToJsonElement(SessionSubscribeResult.serializer(), SessionSubscribeResult("s-1", 0L))
        ClientRequests.SWARM_STATUS.name -> ProtocolJson.encodeToJsonElement(SwarmStatusResult.serializer(), SwarmStatusResult("s-1", "s-1", 2L, listOf(sampleMember(SwarmMemberStateDto.PARKED))))
        ClientRequests.SWARM_BOARD.name -> ProtocolJson.encodeToJsonElement(SwarmBoardResult.serializer(), SwarmBoardResult("s-1", "s-1", 2L))
        ClientRequests.SWARM_POST.name -> ProtocolJson.encodeToJsonElement(SwarmPostResult.serializer(), SwarmPostResult("s-1", "s-1", 3L, listOf("m-w1")))
        ClientRequests.SWARM_CLOSE.name -> ProtocolJson.encodeToJsonElement(SwarmCloseResult.serializer(), SwarmCloseResult("s-1", listOf("m-w1")))
        ClientRequests.SWARM_LAUNCH.name -> ProtocolJson.encodeToJsonElement(SwarmLaunchResult.serializer(), SwarmLaunchResult("s-1", "s-1", "turn-swarm-1", 1L, listOf("m-w1")))
        ClientRequests.ASSIGNMENT_LIST.name -> ProtocolJson.encodeToJsonElement(AssignmentListResult.serializer(), AssignmentListResult("s-1", "s-1", emptyList()))
        DesktopExtensionMethods.WORKTREE_LIST.name -> ProtocolJson.encodeToJsonElement(WorktreeListResult.serializer(), WorktreeListResult(listOf(sampleWorktree())))
        DesktopExtensionMethods.WORKTREE_DIFF.name -> ProtocolJson.encodeToJsonElement(WorktreeDiffResult.serializer(), WorktreeDiffResult(true, "wt-1", "bothy-swarm/s-1/m-w1", "abc1234", listOf("src/App.kt"), "+val ok = true\n"))
        DesktopExtensionMethods.WORKTREE_INTEGRATE.name -> ProtocolJson.encodeToJsonElement(WorktreeIntegrateResult.serializer(), WorktreeIntegrateResult(true, "wt-1", mergedSha = "def987654321", message = "Merged cleanly"))
        DesktopExtensionMethods.WORKTREE_DISCARD.name -> ProtocolJson.encodeToJsonElement(WorktreeDiscardResult.serializer(), WorktreeDiscardResult(true, "wt-1", discarded = true, message = "Discarded"))
        else -> JsonNull
    }

    @Test
    fun channelALiveNotificationsAndAllSwarmAndWorktreeRpcsUpdateState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 128)
        val serverPeer = buildMockPeer(serverCh, scope)
        val session = TuiClientSession(AppClient(clientCh, scope))
        val updates = AtomicInteger(0)
        try {
            session.initialize(); session.createAndFocusSession()
            session.startSwarmWatcher(scope) { updates.incrementAndGet() }

            serverPeer.notify(ServerNotifications.SWARM_ROSTER_CHANGED, SwarmRosterChangedNotification("s-1", "s-1", 1L, sampleMember(SwarmMemberStateDto.RUNNING), "running"))
            serverPeer.notify(
                ServerNotifications.BOARD_UPDATED,
                BoardUpdatedNotification(
                    sessionId = "s-1", treeId = "s-1", headSeq = 2L,
                    message = BoardMessageDto(2L, "m-w1", "worker-1", mentions = listOf("coordinator"), body = "ready for review"),
                    task = BoardTaskDto("t-1", "Implement board UI", "IN_PROGRESS", "worker-1"),
                ),
            )
            serverPeer.notify(ServerNotifications.BOARD_UPDATED, BoardUpdatedNotification("other-tree", "other-tree", 99L, message = BoardMessageDto(99L, "x", "x", body = "ignored")))
            withTimeout(3_000L) { while (updates.get() < 2) delay(15L) }

            val live = session.swarmState.snapshot()
            assertEquals(2L, live.headSeq)
            assertEquals(1, live.members.size)
            assertEquals(SwarmMemberStateDto.RUNNING, live.members.single().state)
            assertEquals(listOf("t-1"), live.tasks.map { it.taskId })
            assertEquals(listOf("ready for review"), live.messages.map { it.body })

            assertEquals(1, session.swarmStatus().members.size)
            assertEquals(2L, session.swarmBoard(sinceSeq = 0L).headSeq)
            assertEquals(3L, session.swarmPost("@worker-1 go").seq)
            assertEquals(listOf("m-w1"), session.swarmClose("m-w1").closedMemberIds)
            assertEquals(1, session.listWorktrees().worktrees.size)
            assertEquals("bothy-swarm/s-1/m-w1", session.swarmState.snapshot().branchFor(sampleMember()))
            assertTrue(session.diffWorktree("wt-1").diff.contains("+val ok = true"))
            assertTrue(session.integrateWorktree("wt-1", confirm = true).ok)
            assertTrue(session.discardWorktree("wt-1", confirm = true).discarded)
        } finally {
            session.stopSwarmWatcher(); session.client.close(); serverPeer.close(); scope.cancel()
        }
    }

    @Test
    fun slashCommandParsersHandleSwarmAndWorktreeVariantsDeterministically() {
        assertEquals(ParsedSwarmCommand.ToggleOrShow, TuiSwarmCommandParser.parseSwarm(""))
        assertEquals(ParsedSwarmCommand.ToggleOrShow, TuiSwarmCommandParser.parseSwarm("status"))
        assertEquals(ParsedSwarmCommand.Post("@worker-1 check tests"), TuiSwarmCommandParser.parseSwarm("post @worker-1 check tests"))
        assertEquals(ParsedSwarmCommand.Post("private ping", directedTo = "worker-1"), TuiSwarmCommandParser.parseSwarm("post --to worker-1 private ping"))
        assertEquals(ParsedSwarmCommand.Close("worker-1", "done"), TuiSwarmCommandParser.parseSwarm("close worker-1 done"))
        assertEquals(ParsedSwarmCommand.Close(null, null), TuiSwarmCommandParser.parseSwarm("close all"))
        assertTrue(TuiSwarmCommandParser.parseSwarm("post ").let { it is ParsedSwarmCommand.UsageError })
        assertEquals(ParsedSwarmCommand.LaunchTask("帮我并行重构模块"), TuiSwarmCommandParser.parseSwarm("帮我并行重构模块"))
        assertTrue(TuiSwarmCommandParser.parseSwarm("help").let { it is ParsedSwarmCommand.UsageError })

        assertEquals(ParsedWorktreeCommand.ListAll, TuiSwarmCommandParser.parseWorktree("/worktrees", ""))
        assertEquals(ParsedWorktreeCommand.Diff("wt-1"), TuiSwarmCommandParser.parseWorktree("/worktree", "diff wt-1"))
        assertEquals(ParsedWorktreeCommand.Merge("wt-1", confirm = false), TuiSwarmCommandParser.parseWorktree("/worktree", "merge wt-1"))
        assertEquals(ParsedWorktreeCommand.Merge("wt-1", confirm = true), TuiSwarmCommandParser.parseWorktree("/worktree", "merge wt-1 --confirm"))
        assertEquals(ParsedWorktreeCommand.Discard("wt-1", confirm = true), TuiSwarmCommandParser.parseWorktree("/worktree", "discard wt-1 --confirm"))
        assertTrue(TuiSwarmCommandParser.parseWorktree("/worktree", "unknown").let { it is ParsedWorktreeCommand.UsageError })
    }

    @Test
    fun fullScreenSwarmPanelRendersRosterTasksMessagesBranchesAndRedactsSecrets() {
        val state = TuiSwarmState()
        state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 1L, sampleMember(SwarmMemberStateDto.RUNNING)))
        state.applyBoardUpdated(
            BoardUpdatedNotification(
                sessionId = "s-1", treeId = "s-1", headSeq = 2L,
                message = BoardMessageDto(2L, "coordinator", "coordinator", mentions = listOf("worker-1"), body = "check key sk-swarm-999"),
                task = BoardTaskDto("t-42", "Audit storage", "IN_PROGRESS", "worker-1", "In progress"),
            ),
        )
        state.updateWorktreeBranches(mapOf("wt-1" to "bothy-swarm/s-1/m-w1"))

        val model = FullScreenTuiModel(TuiTheme(ansi = true), TuiRedactor(setOf("sk-swarm-999")), swarmState = state)
        val slashCmds = model.apply { insertInput("/") }.slashMatches().map { it.first }
        assertTrue("/swarm" in slashCmds && "/worktrees" in slashCmds && "/worktree" in slashCmds)
        model.clearInput()

        assertTrue(model.toggleSwarmPanel())
        val frame = model.renderFrame(96, 24)
        assertEquals(24, frame.rows.size)
        frame.rows.forEach { row -> assertEquals(96, TuiTheme.visibleWidth(row)) }
        val plain = frame.rows.joinToString("\n") { TuiTheme.stripAnsi(it) }
        assertTrue("Swarm Board" in plain && "@worker-1" in plain && "[WORKER]" in plain && "[RUNNING]" in plain)
        assertTrue("bothy-swarm/s-1/m-w1" in plain)
        assertTrue("[IN_PROGRESS]" in plain && "t-42" in plain && "Audit storage" in plain)
        assertTrue("#2 @coordinator -> @worker-1:" in plain)
        assertFalse("Secret must be redacted in Swarm panel", "sk-swarm-999" in plain)
        assertTrue("[redacted]" in plain)

        val confirmHint = formatIntegrateOutcome("wt-1", WorktreeIntegrateResult(false, "wt-1", requiresConfirmation = true, message = "Dirty worktree"))
        assertTrue("/worktree merge wt-1 --confirm" in confirmHint)
        val discardHint = formatDiscardOutcome("wt-1", WorktreeDiscardResult(false, "wt-1", requiresConfirmation = true, message = "Uncommitted changes"))
        assertTrue("/worktree discard wt-1 --confirm" in discardHint)
    }

    private class RecordingConsole : TuiConsole {
        val output = StringBuilder()
        override val ansiEnabled: Boolean = false
        override val isInteractiveTty: Boolean = false
        override fun printRaw(text: String) { output.append(text) }
        override fun printlnRaw(text: String) { output.append(text).append('\n') }
        override fun printlnStyled(text: String) { output.append(text).append('\n') }
        override fun writeMachineOutput(text: String) { output.append(text).append('\n') }
        override fun readInputLine(prompt: String): ConsoleReadResult = ConsoleReadResult.Eof
        override fun setInterruptHandler(handler: () -> Unit) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    @Test
    fun interactiveLineModeSwarmAndWorktreeCommandsOutputStructuredCards() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 64)
        val serverPeer = buildMockPeer(serverCh, scope)
        val session = TuiClientSession(AppClient(clientCh, scope))
        val console = RecordingConsole()
        val theme = TuiTheme(ansi = false)
        val cmds = InteractiveSwarmCommands(session, console, theme, FullScreenSwarmPanel(theme, session.redactor))
        try {
            session.initialize(); session.createAndFocusSession()
            cmds.handleSwarm("")
            cmds.handleSwarm("post @worker-1 ping")
            cmds.handleSwarm("close worker-1")
            cmds.handleWorktree("/worktrees", "")
            cmds.handleWorktree("/worktree", "diff wt-1")
            cmds.handleWorktree("/worktree", "merge wt-1 --confirm")
            cmds.handleWorktree("/worktree", "discard wt-1 --confirm")
            val out = console.output.toString()
            assertTrue("@worker-1" in out && "Posted to swarm board (#3)" in out && "Closed 1 swarm member(s)" in out)
            assertTrue("wt-1" in out && "bothy-swarm/s-1/m-w1" in out && "+val ok = true" in out)
            assertTrue("Merged cleanly" in out && "Discarded" in out)
        } finally {
            session.client.close(); serverPeer.close(); scope.cancel()
        }
    }

    @Test
    fun monotonicStateIgnoresStaleSnapshotsAndOutOfOrderNotifications() {
        val state = TuiSwarmState()
        val closedGen2 = sampleMember(SwarmMemberStateDto.CLOSED).copy(generation = 2L)
        val livePeer = SwarmMemberDto("m-w2", "worker-2", "EXPLORER", "s-1:sub-2", state = SwarmMemberStateDto.RUNNING, generation = 1L)
        val doneTask = BoardTaskDto("t-1", "Verify", "DONE", "worker-1", "Passed", updatedAtEpochMillis = 2_000L)

        assertTrue(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 10L, closedGen2, "closed")))
        assertTrue(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 11L, livePeer, "running")))
        assertTrue(state.applyBoardUpdated(BoardUpdatedNotification("s-1", "s-1", 12L, task = doneTask)))

        // Stale swarm/status from boardHeadSeq=4 (gen-1 PARKED, missing m-w2, older OPEN task) must NOT overwrite!
        val staleGen1 = sampleMember(SwarmMemberStateDto.PARKED).copy(generation = 1L)
        val staleTask = BoardTaskDto("t-1", "Verify", "OPEN", null, null, updatedAtEpochMillis = 1_000L)
        state.applyStatus(SwarmStatusResult("s-1", "s-1", boardHeadSeq = 4L, members = listOf(staleGen1), tasks = listOf(staleTask), stalled = true))

        // Stale roster/board notifications must also be rejected monotonically, while legitimate wake (newer seq) applies.
        assertFalse(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 5L, staleGen1, "parked")))
        assertFalse(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 15L, closedGen2.copy(state = SwarmMemberStateDto.RUNNING, generation = 3L), "running")))
        assertTrue(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 12L, livePeer.copy(state = SwarmMemberStateDto.PARKED, generation = 1L), "parked")))
        assertTrue(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 16L, livePeer.copy(state = SwarmMemberStateDto.RUNNING, generation = 1L), "running")))
        assertFalse(state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 12L, livePeer.copy(state = SwarmMemberStateDto.PARKED, generation = 1L), "parked")))
        state.applyBoardUpdated(BoardUpdatedNotification("s-1", "s-1", 6L, task = staleTask.copy(status = "IN_PROGRESS", updatedAtEpochMillis = 1_500L)))

        val snap = state.snapshot()
        assertEquals(16L, snap.headSeq)
        assertFalse(snap.stalled)
        assertEquals(2, snap.members.size)
        val m1 = snap.members.first { it.memberId == "m-w1" }
        val m2 = snap.members.first { it.memberId == "m-w2" }
        assertEquals(2L, m1.generation)
        assertEquals(SwarmMemberStateDto.CLOSED, m1.state)
        assertEquals(SwarmMemberStateDto.RUNNING, m2.state)
        assertEquals("DONE", snap.tasks.single().status)
        assertEquals(2_000L, snap.tasks.single().updatedAtEpochMillis)
    }

    @Test
    fun endToEndUnixSocketSwarmStatusAndWorktreeListAgainstDesktopLauncher() = runBlocking {
        val ws = temp.newFolder("uds-swarm-ws").toPath()
        val store = temp.newFolder("uds-swarm-store").toPath()
        val sock = Files.createTempDirectory(Path.of("/tmp"), "bothy-swarm-").resolve("rpc.sock")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = store, protocol = "mock", model = "mock-swarm", approvalPolicy = "approve_all")
        try {
            DesktopLauncher.open(overrides).use { server ->
                server.listenUnixSocket(sock).use {
                    val channel = DesktopTransports.connectUnixSocket(sock)
                    val session = TuiClientSession(AppClient(channel, scope))
                    try {
                        session.initialize(interactive = true, maxApprovalMode = ApprovalMode.APPROVE_ALL)
                        val created = session.createAndFocusSession(title = null)
                        val sum = session.runSwarmLaunch(task = "绘制鹈鹕骑车动画", titleHint = "/swarm 绘制鹈鹕骑车动画")
                        assertEquals("绘制鹈鹕骑车动画", sum.sessionTitle)
                        assertEquals("绘制鹈鹕骑车动画", session.listSessions().items.first { it.sessionId == created.sessionId }.title)
                        val status = session.swarmStatus()
                        assertEquals(created.sessionId, status.sessionId)
                        assertTrue(status.members.isEmpty())
                        val posted = session.swarmPost("hello swarm board")
                        assertTrue(posted.seq >= 1L)
                        val board = session.swarmBoard(sinceSeq = 0L)
                        assertTrue(board.messages.any { it.body == "hello swarm board" })
                        val assignments = session.listAssignments()
                        assertEquals(created.sessionId, assignments.sessionId)
                        val worktrees = session.listWorktrees()
                        assertTrue(worktrees.worktrees.isEmpty())
                    } finally {
                        session.client.close()
                    }
                }
            }
        } finally {
            scope.cancel()
            Files.deleteIfExists(sock)
            Files.deleteIfExists(sock.parent)
        }
    }

    @Test
    fun honestAssignmentStatesDirectWorkerShortcutAndRefreshErrorsSurfaceCleanly() = runBlocking {
        val state = TuiSwarmState()
        val mReported = SwarmMemberDto("m-r", "arch", "EXPLORER", "s-1:sub-r", state = SwarmMemberStateDto.PARKED, generation = 1L)
        val mMissing = SwarmMemberDto("m-m", "silent", "EXPLORER", "s-1:sub-m", state = SwarmMemberStateDto.PARKED, generation = 1L)
        val mClosed = SwarmMemberDto("m-c", "old", "WORKER", "s-1:sub-c", state = SwarmMemberStateDto.CLOSED, generation = 2L)
        state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 1L, mReported, "parked"))
        state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 2L, mMissing, "parked"))
        state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 3L, mClosed, "closed"))
        val resReported = AssignmentResultDto("asg:s-1:sub-r", "g0", "s-1:sub-r", "t1", AssignmentResultStatusDto.SUCCEEDED, summary = "Mapped 4 modules")
        val resMissing = AssignmentResultDto("asg:s-1:sub-m", "g0", "s-1:sub-m", "t2", AssignmentResultStatusDto.MISSING_RESULT, missingResultReason = "Parked without report")
        assertTrue(state.applyAssignmentUpdated(AssignmentUpdatedNotification("s-1", "s-1", AssignmentDto("asg:s-1:sub-r", "s-1", "s-1", "s-1:sub-r", AssignmentModeDto.PERSISTENT, "arch", "arch", "EXPLORER", state = AssignmentStateDto.SETTLED, latestResult = resReported), resReported)))
        assertTrue(state.applyAssignmentUpdated(AssignmentUpdatedNotification("s-1", "s-1", AssignmentDto("asg:s-1:sub-m", "s-1", "s-1", "s-1:sub-m", AssignmentModeDto.PERSISTENT, "silent", "silent", "EXPLORER", state = AssignmentStateDto.SETTLED, latestResult = resMissing), resMissing)))
        val oneShotRes = AssignmentResultDto("asg:s-1:sub-os", "a1", "s-1:sub-os", "t3", AssignmentResultStatusDto.MISSING_RESULT, missingResultReason = "Empty response")
        assertTrue(state.applyAssignmentUpdated(AssignmentUpdatedNotification("s-1", "s-1", AssignmentDto("asg:s-1:sub-os", "s-1", "s-1", "s-1:sub-os", AssignmentModeDto.ONE_SHOT, "audit", "Audit Auth", "EXPLORER", label = "Audit Auth", state = AssignmentStateDto.SETTLED, latestResult = oneShotRes), oneShotRes)))

        val snap = state.snapshot()
        assertEquals(1, snap.reportedCount)
        assertEquals(1, snap.missingResultCount)
        assertEquals(HonestAssignmentTone.REPORTED, snap.honestStatusFor(mReported).tone)
        assertEquals(HonestAssignmentTone.MISSING_RESULT, snap.honestStatusFor(mMissing).tone)
        assertEquals(HonestAssignmentTone.CANCELLED, snap.honestStatusFor(mClosed).tone)

        val panel = FullScreenSwarmPanel(TuiTheme(ansi = false), TuiRedactor())
        val rendered = panel.renderLines(snap, 100).joinToString("\n")
        assertTrue("Panel must display [REPORTED]:\n$rendered", "[REPORTED]" in rendered)
        assertTrue("Panel must display [MISSING RESULT] and reason:\n$rendered", "[MISSING RESULT]" in rendered && "Parked without report" in rendered)
        assertTrue("Panel must display [CANCELLED]:\n$rendered", "[CANCELLED]" in rendered)
        assertTrue("Panel must display one-shot assignment from assignment/updated:\n$rendered", "Audit Auth" in rendered)

        // Direct @worker <msg> shortcut matches active handle, targets member privately, ignores closed members & @file paths.
        assertEquals(ParsedSwarmCommand.Post("@arch check auth.kt", directedTo = "m-r"), TuiSwarmCommandParser.parseDirectWorkerPost("@arch check auth.kt", snap.members))
        assertEquals(null, TuiSwarmCommandParser.parseDirectWorkerPost("@old ping", snap.members))
        assertEquals(null, TuiSwarmCommandParser.parseDirectWorkerPost("@src/Main.kt explain", snap.members))
        assertEquals(null, TuiSwarmCommandParser.parseDirectWorkerPost("@arch", snap.members))
    }

    @Test
    fun cancelledAssignmentOverridesLaggingActiveRosterAndStaleAttempt() {
        for (state in listOf(SwarmMemberStateDto.RUNNING, SwarmMemberStateDto.READY, SwarmMemberStateDto.PARKING)) {
            val member = sampleMember(state)
            val assign = AssignmentDto(
                "a", "s-1", "s-1", member.sessionId, AssignmentModeDto.PERSISTENT, "alpha", "Alpha", "WORKER",
                state = AssignmentStateDto.CANCELLED, activeAttemptId = "old", cancelReason = "discarded",
            )
            val snapshot = TuiSwarmSnapshot(members = listOf(member), assignments = listOf(assign))
            assertEquals(0, snapshot.runningCount)
            assertEquals(HonestAssignmentTone.CANCELLED, snapshot.honestStatusFor(member).tone)
            assertEquals(HonestAssignmentTone.CANCELLED, snapshot.honestStatusForAssignment(assign).tone)
        }
    }

    @Test(timeout = 10000)
    fun legacySwarmLaunchUsesTurnStartAndOriginalWaitTool() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 128)
        val calls = mutableListOf<String>()
        lateinit var params: TurnStartParams
        lateinit var peer: JsonRpcPeer
        peer = JsonRpcPeer(serverCh, scope, onRequest = { req ->
            calls += req.method
            if (req.method == ClientRequests.TURN_START.name) {
                params = ProtocolJson.decodeFromJsonElement(TurnStartParams.serializer(), requireNotNull(req.params))
                peer.notify(ServerNotifications.TURN_COMPLETED, TurnCompletedNotification("s-1", "legacy", 1, TurnStatus.COMPLETED, "done"))
                ProtocolJson.encodeToJsonElement(TurnStartResult.serializer(), TurnStartResult("s-1", "legacy"))
            } else encodeMockResponse(req.method)
        }, onNotification = {}).also { it.start() }
        val session = TuiClientSession(AppClient(clientCh, scope))
        try {
            session.initialize()
            session.createAndFocusSession()
            var started = ""
            val result = session.runSwarmLaunch(
                "Audit auth", approvalMode = ApprovalMode.ASK, interactive = false, maxRounds = 4,
                maxToolCallsPerTurn = 3, deadlineMillis = 2000L, onStarted = { started = it },
            )
            assertTrue(result.succeeded)
            assertEquals("legacy", started)
            assertTrue(ClientRequests.SWARM_LAUNCH.name !in calls)
            assertEquals(1, calls.count { it == ClientRequests.TURN_START.name })
            assertTrue("swarm_wait" in params.inputText && "Audit auth" in params.inputText)
            assertFalse("wait_for_updates" in params.inputText || "await_results" in params.inputText)
            assertEquals(ApprovalMode.ASK, params.approvalMode)
            assertEquals(false, params.interactive)
            assertEquals(4, params.maxRounds)
            assertEquals(3, params.maxToolCallsPerTurn)
            assertEquals(2_000L, params.deadlineMillis)
        } finally {
            session.client.close(); peer.close(); scope.cancel()
        }
    }

    @Test(timeout = 10000)
    fun negotiatedLaunchUsesModernToolsAndKeepsExplicitMemberTaskClean() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = InProcessChannels.pair(capacity = 128)
        val launches = mutableListOf<SwarmLaunchParams>()
        lateinit var peer: JsonRpcPeer
        peer = JsonRpcPeer(serverCh, scope, onRequest = { req ->
            when (req.method) {
                ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(
                    InitializeResult.serializer(), InitializeResult(serverName = "mock", features = setOf("swarm.launch.v1")),
                )
                ClientRequests.SWARM_LAUNCH.name -> {
                    launches += ProtocolJson.decodeFromJsonElement(SwarmLaunchParams.serializer(), requireNotNull(req.params))
                    val turn = "launch-${launches.size}"
                    peer.notify(ServerNotifications.TURN_COMPLETED, TurnCompletedNotification("s-1", turn, launches.size.toLong(), TurnStatus.COMPLETED, "done"))
                    ProtocolJson.encodeToJsonElement(SwarmLaunchResult.serializer(), SwarmLaunchResult("s-1", "s-1", turn))
                }
                else -> encodeMockResponse(req.method)
            }
        }, onNotification = {}).also { it.start() }
        val session = TuiClientSession(AppClient(clientCh, scope))
        try {
            session.initialize()
            session.createAndFocusSession()
            assertTrue(session.runSwarmLaunch("Audit auth").succeeded)
            val prompt = launches.single().task
            assertTrue("wait_for_updates" in prompt && "await_results" in prompt && "Audit auth" in prompt)
            assertFalse("swarm_wait" in prompt)
            val members = listOf(SwarmLaunchMemberSpecDto("alpha", brief = "Inspect auth.kt"))
            assertTrue(session.runSwarmLaunch("  Audit auth  ", members).succeeded)
            assertEquals(2, launches.size)
            assertEquals("Audit auth", launches.last().task)
            assertEquals(members, launches.last().members)
        } finally {
            session.client.close(); peer.close(); scope.cancel()
        }
    }

    @Test
    fun activePrecedenceClosedReportedWarningLineSummaryAndSyncHydration() {
        val state = TuiSwarmState()
        val mRunningAfterSuccess = SwarmMemberDto("m-run", "builder", "WORKER", "s-1:sub-run", state = SwarmMemberStateDto.RUNNING, generation = 2L)
        val mClosedAfterReport = SwarmMemberDto("m-done", "analyst", "EXPLORER", "s-1:sub-done", state = SwarmMemberStateDto.CLOSED, generation = 1L)
        state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 1L, mRunningAfterSuccess, "running"))
        state.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 2L, mClosedAfterReport, "closed"))
        val priorSuccess = AssignmentResultDto("asg:run", "g1", "s-1:sub-run", "t1", AssignmentResultStatusDto.SUCCEEDED, summary = "Old round ok")
        val finalReport = AssignmentResultDto("asg:done", "g1", "s-1:sub-done", "t2", AssignmentResultStatusDto.SUCCEEDED, summary = "Final findings")
        val runningAssign = AssignmentDto("asg:run", "s-1", "s-1", "s-1:sub-run", AssignmentModeDto.PERSISTENT, "builder", "builder", "WORKER", state = AssignmentStateDto.RUNNING, activeAttemptId = "g2", latestResult = priorSuccess)
        val closedReportedAssign = AssignmentDto("asg:done", "s-1", "s-1", "s-1:sub-done", AssignmentModeDto.PERSISTENT, "analyst", "analyst", "EXPLORER", state = AssignmentStateDto.CANCELLED, latestResult = finalReport)
        val oneShotRunning = AssignmentDto("asg:os", "s-1", "s-1", "s-1:sub-os", AssignmentModeDto.ONE_SHOT, "audit", "Audit Auth", "EXPLORER", label = "Audit Auth", state = AssignmentStateDto.RUNNING, activeAttemptId = "a2", latestResult = AssignmentResultDto("asg:os", "a1", "s-1:sub-os", "t3", AssignmentResultStatusDto.MISSING_RESULT, missingResultReason = "stale"))
        val oneShotSettled = oneShotRunning.copy(state = AssignmentStateDto.SETTLED, activeAttemptId = null, latestResult = AssignmentResultDto("asg:os", "a2", "s-1:sub-os", "t4", AssignmentResultStatusDto.SUCCEEDED, summary = "Auth clean"))
        state.applyAssignmentList(AssignmentListResult("s-1", "s-1", listOf(runningAssign, closedReportedAssign, oneShotRunning)))

        val snap = state.snapshot()
        assertEquals(HonestAssignmentTone.RUNNING, snap.honestStatusFor(mRunningAfterSuccess).tone)
        assertEquals(HonestAssignmentTone.CANCELLED, snap.honestStatusFor(mClosedAfterReport).tone)
        assertEquals(HonestAssignmentTone.CANCELLED, snap.honestStatusForAssignment(closedReportedAssign).tone)
        assertEquals(HonestAssignmentTone.RUNNING, snap.honestStatusForAssignment(oneShotRunning).tone)

        val panel = FullScreenSwarmPanel(TuiTheme(ansi = false), TuiRedactor())
        val renderedPanel = panel.renderLines(snap, 100, warningBanner = "Refresh failed: timeout").joinToString("\n")
        assertTrue("Warning banner must render inside open swarm panel:\n$renderedPanel", "! Refresh failed: timeout" in renderedPanel)
        val summaryLines = panel.renderSummaryCardLines(snap, 100).joinToString("\n")
        assertTrue("Line-mode summary must include one-shot subagents:\n$summaryLines", "Subagents (1):" in summaryLines && "Audit Auth" in summaryLines)

        // Delayed RUNNING notification after SETTLED must be rejected and NEVER regress transcript.
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor())
        model.resetSessionState("s-1")
        model.swarmState.applyAssignmentList(AssignmentListResult("s-1", "s-1", listOf(oneShotRunning)))
        model.syncOneShotAssignments(listOf(oneShotRunning))
        val runningFrame = model.renderFrame(100, 28).rows.joinToString("\n")
        assertTrue("Expected Audit Auth running in transcript:\n$runningFrame", "Audit Auth" in runningFrame && "running" in runningFrame.lowercase())
        assertTrue(model.dockAgents().any { it.sessionId == "s-1:sub-os" && it.running })
        model.swarmState.applyAssignmentList(AssignmentListResult("s-1", "s-1", listOf(oneShotSettled)))
        model.syncOneShotAssignments(listOf(oneShotSettled))
        val settledFrame = model.renderFrame(100, 28).rows.joinToString("\n")
        assertTrue("Expected Audit Auth settled in transcript:\n$settledFrame", "Audit Auth" in settledFrame && "reported" in settledFrame.lowercase())
        assertTrue(model.dockAgents().any { it.sessionId == "s-1:sub-os" && !it.running })
        val staleRunningNotice = AssignmentUpdatedNotification("s-1", "s-1", oneShotRunning, oneShotRunning.latestResult)
        assertFalse("Delayed RUNNING notification must be rejected monotonically", model.swarmState.applyAssignmentUpdated(staleRunningNotice))
        assertEquals(AssignmentStateDto.SETTLED, model.swarmState.canonicalAssignment("asg:os")?.state)

        assertPinnedWarningAndResume(model, mRunningAfterSuccess)
    }

    private fun assertPinnedWarningAndResume(model: FullScreenTuiModel, mRunningAfterSuccess: SwarmMemberDto) {
        // Long board (> viewport height) scrolled to bottom MUST keep swarmPanelWarning pinned visibly at top.
        for (i in 1L..30L) {
            model.swarmState.applyBoardUpdated(
                BoardUpdatedNotification("s-1", "s-1", i, message = BoardMessageDto(seq = i, fromMemberId = "m-run", fromName = "builder", body = "Long board message #$i", createdAtEpochMillis = i * 1000L)),
            )
        }
        model.swarmPanelOpen = true
        model.swarmPanelWarning = "Refresh failed: timeout"
        model.scrollOffset = 0
        val longBoardFrame = model.renderFrame(100, 22).rows.joinToString("\n")
        assertTrue("Refresh warning must stay pinned on long scrolled board:\n$longBoardFrame", "! Refresh failed: timeout" in longBoardFrame)

        // Full-screen resume with preserveSwarmState = true MUST retain hydrated roster, messages, and assignments.
        model.swarmState.applyRosterChanged(SwarmRosterChangedNotification("s-1", "s-1", 31L, mRunningAfterSuccess, "running"))
        model.resetSessionState("s-1", title = "resumed", preserveSwarmState = true)
        assertEquals(1, model.swarmState.snapshot().members.size)
        assertEquals(1, model.swarmState.snapshot().assignments.size)
        assertTrue(model.swarmState.snapshot().messages.size >= 30)
    }

    @Test
    fun openAndFocusSessionHydratesActiveSwarmOnResume() = runBlocking {
        val ws = temp.newFolder("uds-resume-ws").toPath()
        val store = temp.newFolder("uds-resume-store").toPath()
        val sock = Files.createTempDirectory(Path.of("/tmp"), "bothy-resume-").resolve("rpc.sock")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = store, protocol = "mock", model = "mock-swarm", approvalPolicy = "approve_all")
        try {
            DesktopLauncher.open(overrides).use { server ->
                server.listenUnixSocket(sock).use {
                    val s1 = TuiClientSession(AppClient(DesktopTransports.connectUnixSocket(sock), scope))
                    val sid = try {
                        s1.initialize(interactive = true, maxApprovalMode = ApprovalMode.APPROVE_ALL)
                        val created = s1.createAndFocusSession(title = "resume-swarm")
                        s1.swarmPost("persisted-note")
                        created.sessionId
                    } finally { s1.client.close() }

                    val s2 = TuiClientSession(AppClient(DesktopTransports.connectUnixSocket(sock), scope))
                    try {
                        s2.initialize(interactive = true, maxApprovalMode = ApprovalMode.APPROVE_ALL)
                        s2.openAndFocusSession(sid)
                        assertEquals(sid, s2.swarmState.snapshot().sessionId)
                        assertTrue("Expected board headSeq hydrated on openAndFocusSession", s2.swarmState.snapshot().headSeq >= 1L)
                    } finally { s2.client.close() }
                }
            }
        } finally {
            scope.cancel(); Files.deleteIfExists(sock); Files.deleteIfExists(sock.parent)
        }
    }
}
