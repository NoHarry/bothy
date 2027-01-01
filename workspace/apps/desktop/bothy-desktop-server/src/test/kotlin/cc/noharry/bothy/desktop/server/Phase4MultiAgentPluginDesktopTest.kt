@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.transport.*
import cc.noharry.bothy.desktop.protocol.*
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * End-to-end Phase 4 verification for Bothy Desktop Server adopting first-party `MultiAgentPlugin`,
 * structured `swarm/launch`, lossless `assignment/updated`, honest `MISSING_RESULT` classification,
 * worker role-context isolation, and Ring-1 `TurnOutcomeReader` checkpoint waiting.
 */
class Phase4MultiAgentPluginDesktopTest {
    @get:Rule val temp = TemporaryFolder()

    private val isolatedPolicy = AgentProfilePolicy(
        name = "worker",
        basePreset = AgentPreset.WORKER,
        workspace = WorkspaceIsolationMode.ISOLATED,
        canSpawn = false,
        maxSpawnDepth = 0,
        allowWrite = true,
        allowShell = true,
    )


    @Test(timeout = 30000)
    fun structuredSwarmLaunchAdvertisesV3FeaturesIsolatesWorkerSystemPromptAndSettlesAssignments() = runBlocking {
        val ws = temp.newFolder("ws-p4-swarm").toPath()
        val storage = temp.newFolder("st-p4-swarm").toPath()
        val home = temp.newFolder("home-p4-swarm").toPath()
        Files.writeString(ws.resolve("README.md"), "# Demo Project\n")
        val capturedWorkerSystemPrompts = CopyOnWriteArrayList<String>()
        val transport = swarmLaunchTransport(capturedWorkerSystemPrompts)
        val model = DesktopModelConfig("openai", "gpt-test", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-p4", stream = false)
        val cfg = DesktopHostConfig(ws, storage, model, approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    val init = client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    assertTrue("Expected MULTIAGENT_ASSIGNMENTS_V1 feature", ProtocolFeatures.MULTIAGENT_ASSIGNMENTS_V1 in init.features)
                    assertTrue("Expected SWARM_LAUNCH_V1 feature", ProtocolFeatures.SWARM_LAUNCH_V1 in init.features)
                    assertTrue("Expected swarm & subagents features", "swarm" in init.features && "subagents" in init.features)

                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    client.subscribe(sid, focus = true)
                    val updates = CopyOnWriteArrayList<AssignmentUpdatedNotification>()
                    val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        client.notificationsOf(ServerNotifications.ASSIGNMENT_UPDATED).collect { updates += it }
                    }
                    try {
                        assertStructuredLaunch(client, sid, updates, capturedWorkerSystemPrompts)
                    } finally {
                        collector.cancel()
                    }
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    private suspend fun assertStructuredLaunch(
        client: AppClient, sid: String, updates: List<AssignmentUpdatedNotification>, capturedWorkerSystemPrompts: List<String>,
    ) {
        val launched = client.swarmLaunch(
            SwarmLaunchParams(
                sessionId = sid,
                task = "coordinate-launch-test",
                members = listOf(
                    SwarmLaunchMemberSpecDto(name = "Architecture Analyst", preset = "explorer", brief = "Inspect README"),
                    SwarmLaunchMemberSpecDto(name = "Silent Worker", preset = "explorer", brief = "Produce empty response"),
                ),
                approvalMode = ApprovalMode.APPROVE_ALL,
                interactive = true,
                requestId = "p4-req-1",
            ),
        )
        assertEquals(2, launched.launchedMemberIds.size)
        assertTrue(launched.turnId.isNotBlank())

        awaitUntil {
            val list = client.listAssignments(AssignmentListParams(sid)).assignments
            list.size == 2 && list.all { it.latestResult != null }
        }
        val assignments = client.listAssignments(AssignmentListParams(sid)).assignments
        val analyst = assignments.first { it.displayName == "Architecture Analyst" }
        val silent = assignments.first { it.displayName == "Silent Worker" }
        assertEquals("architecture-analyst", analyst.handle)
        assertEquals(AssignmentResultStatusDto.SUCCEEDED, analyst.latestResult?.status)
        assertTrue("Expected captured worker output", analyst.latestResult?.summary.orEmpty().contains("README inspected"))
        assertEquals(AssignmentResultStatusDto.MISSING_RESULT, silent.latestResult?.status)
        assertTrue("Expected assignment/updated notifications on Channel A", updates.isNotEmpty())

        // Verify worker system prompt NEVER contains leaked coordinator Turn-1 rules.
        assertTrue("Expected worker prompts captured", capturedWorkerSystemPrompts.isNotEmpty())
        capturedWorkerSystemPrompts.forEach { sys ->
            assertFalse("Worker system prompt must not leak '/swarm' coordinator directive: $sys", "Swarm mode (`/swarm`): act as coordinator" in sys)
            assertFalse("Worker system prompt must not force Turn 1 worker spawning: $sys", "Immediately on Turn 1" in sys)
            assertFalse("Worker system prompt must not reference obsolete swarm_wait: $sys", "swarm_wait" in sys)
        }
    }

    @Test(timeout = 20000)
    fun checkpointUndoStillWorksWithTurnOutcomeReader() = runBlocking {
        val ws = temp.newFolder("ws-p4-undo").toPath()
        val storage = temp.newFolder("st-p4-undo").toPath()
        val home = temp.newFolder("home-p4-undo").toPath()
        Files.writeString(ws.resolve("note.txt"), "v1\n")
        val mock = listOf(
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("w1", "write_file", """{"path":"note.txt","content":"v2\n"}"""))),
            DesktopMockRound("edited"),
        )
        val cfg = DesktopHostConfig(
            ws, storage, DesktopModelConfig("mock", "m", mockScript = mock),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    assertTrue(client.runTurnAndAwait(sid, "update note", interactive = true).succeeded)
                    assertEquals("v2\n", Files.readString(ws.resolve("note.txt")))
                    val undo = client.undoTurn(sid)
                    assertTrue("Expected checkpoint undo to succeed via TurnOutcomeReader: ${undo.message}", undo.ok)
                    assertEquals("v1\n", Files.readString(ws.resolve("note.txt")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun oneShotWorktreePersistsAcrossHostRestartAndFailsClosedWhenCheckoutRemoved() = runBlocking {
        val repo = initGitRepo("repo-p4-oneshot-restart", mapOf("shared.txt" to "base\n"))
        val storage = temp.newFolder("st-p4-oneshot-restart").toPath()
        val home = temp.newFolder("home-p4-oneshot-restart").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())::get
        val cfg = DesktopHostConfig(repo, storage, DesktopModelConfig("mock", "m"), approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (childId, wsId, checkoutPath) = DesktopProfileHost.open(cfg, envLookup = env).use { host ->
                val client = host.openTestClient(scope)
                val parentSid = try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    SessionId(client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId)
                } finally { client.close() }
                val childSid = SessionId("${parentSid.value}:oneshot-1")
                val provisioned = requireNotNull(host.worktreeManager.provisionForSubagent(parentSid, childSid, isolatedPolicy))
                val patch = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
                assertTrue(patch.callTool("write_file", """{"path":"shared.txt","content":"child-v1\n"}""", ToolCallContext(childSid.value, "r1", "t1")).success)
                assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))
                assertTrue("Expected persisted worktree-sessions.json", Files.isRegularFile(storage.resolve("worktree-sessions.json")))
                val cp: Path = requireNotNull(host.worktreeManager.activeResourcesFor(provisioned)).workspaceRoot
                Triple(childSid.value, provisioned, cp)
            }
            // Re-open host with fresh in-memory state: one-shot child MUST still resolve to persisted worktree, NEVER primary.
            DesktopProfileHost.open(cfg, envLookup = env).use { host ->
                assertTrue("Persisted one-shot worktree binding must survive restart", host.worktreeManager.isIsolatedWorktreeSession(childId))
                val patch = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
                assertTrue(patch.callTool("write_file", """{"path":"shared.txt","content":"child-v2\n"}""", ToolCallContext(childId, "r2", "t2")).success)
                assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))
                assertEquals("child-v2\n", Files.readString(checkoutPath.resolve("shared.txt")))

                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    assertTrue(client.discardWorktree(wsId, confirm = true).discarded)
                } finally { client.close() }

                // After discard/removal, reopened child MUST fail closed with WORKTREE_UNAVAILABLE and NEVER touch primary.
                val failClosed = patch.callTool("write_file", """{"path":"escape.txt","content":"bad\n"}""", ToolCallContext(childId, "r3", "t3"))
                assertFalse(failClosed.success)
                assertTrue("Expected WORKTREE_UNAVAILABLE, got: ${failClosed.resultJson}", "WORKTREE_UNAVAILABLE" in failClosed.resultJson)
                assertFalse(Files.exists(repo.resolve("escape.txt")))
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun worktreeDiscardAndIntegrateStopActiveExecutionAndFailClosedIfStopUnconfirmed() = runBlocking {
        val repo = initGitRepo("repo-p4-cancel", mapOf("shared.txt" to "base\n"))
        val storage = temp.newFolder("st-p4-cancel").toPath()
        val home = temp.newFolder("home-p4-cancel").toPath()
        val cfg = DesktopHostConfig(repo, storage, DesktopModelConfig("mock", "m"), approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val parentSid = SessionId(client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId)
                    val childSid = SessionId("${parentSid.value}:oneshot-cancel")
                    val wsId = requireNotNull(host.worktreeManager.provisionForSubagent(parentSid, childSid, isolatedPolicy))
                    val checkout: Path = requireNotNull(host.worktreeManager.activeResourcesFor(wsId)).workspaceRoot
                    val patch = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
                    assertTrue(patch.callTool("write_file", """{"path":"shared.txt","content":"worker-edit\n"}""", ToolCallContext(childSid.value, "r1", "t1")).success)

                    val cancelAttempts = AtomicInteger(0)
                    host.worktreeManager.bindExecutionCanceller(WorktreeExecutionCanceller { _, _, sid, id, _ ->
                        if (id == wsId && sid == childSid.value) cancelAttempts.incrementAndGet()
                        false
                    })
                    val blockedIntegrate = client.integrateWorktree(wsId, confirm = true)
                    assertFalse(blockedIntegrate.ok)
                    assertTrue(blockedIntegrate.preserved)
                    assertTrue("Expected WORKTREE_ACTIVE_EXECUTION, got: ${blockedIntegrate.message}", "WORKTREE_ACTIVE_EXECUTION" in blockedIntegrate.message)
                    assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))

                    val blockedDiscard = client.discardWorktree(wsId, confirm = true)
                    assertFalse(blockedDiscard.ok)
                    assertFalse(blockedDiscard.discarded)
                    assertTrue("Expected WORKTREE_ACTIVE_EXECUTION, got: ${blockedDiscard.message}", "WORKTREE_ACTIVE_EXECUTION" in blockedDiscard.message)
                    assertTrue(Files.isDirectory(checkout))
                    assertEquals(2, cancelAttempts.get())

                    // Once cancellation confirms stopped, discard proceeds cleanly.
                    host.worktreeManager.bindExecutionCanceller(WorktreeExecutionCanceller { _, _, _, _, _ ->
                        cancelAttempts.incrementAndGet(); true
                    })
                    val discarded = client.discardWorktree(wsId, confirm = true)
                    assertTrue("Expected discard to succeed once execution stopped: ${discarded.message}", discarded.ok && discarded.discarded)
                    assertFalse(Files.exists(checkout))
                    assertEquals(3, cancelAttempts.get())
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun corruptedWorktreeRegistryFailsClosedForChildSessionsAcrossRestart() = runBlocking {
        val repo = initGitRepo("repo-p4-corrupt", mapOf("shared.txt" to "base\n"))
        val storage = temp.newFolder("st-p4-corrupt").toPath()
        val home = temp.newFolder("home-p4-corrupt").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())::get
        val cfg = DesktopHostConfig(repo, storage, DesktopModelConfig("mock", "m"), approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val childId = DesktopProfileHost.open(cfg, envLookup = env).use { host ->
                val client = host.openTestClient(scope)
                val parentSid = try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    SessionId(client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId)
                } finally { client.close() }
                val childSid = SessionId("${parentSid.value}:oneshot-corrupt")
                assertNotNull(host.worktreeManager.provisionForSubagent(parentSid, childSid, isolatedPolicy))
                childSid.value
            }
            // Corrupt persisted registry before restart.
            Files.writeString(storage.resolve("worktree-sessions.json"), "{not-valid-json")
            DesktopProfileHost.open(cfg, envLookup = env).use { host ->
                val patch = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
                val failClosed = patch.callTool("write_file", """{"path":"pwn.txt","content":"bad\n"}""", ToolCallContext(childId, "r1", "t1"))
                assertFalse("Corrupted registry must fail closed for child session", failClosed.success)
                assertTrue("Expected WORKTREE_UNAVAILABLE, got: ${failClosed.resultJson}", "WORKTREE_UNAVAILABLE" in failClosed.resultJson)
                assertEquals("WORKTREE_UNAVAILABLE", Json.parseToJsonElement(failClosed.resultJson).jsonObject.getValue("code").jsonPrimitive.content)
                assertFalse("Primary checkout must never be written on corrupted registry", Files.exists(repo.resolve("pwn.txt")))
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun nestedInheritGrandchildSharesParentWorktreeAcrossRestart() = runBlocking {
        val repo = initGitRepo("repo-p4-nested", mapOf("shared.txt" to "base\n"))
        val storage = temp.newFolder("st-p4-nested").toPath()
        val home = temp.newFolder("home-p4-nested").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())::get
        val cfg = DesktopHostConfig(repo, storage, DesktopModelConfig("mock", "m"), approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val isolatedPolicy = AgentProfilePolicy("worker", AgentPreset.WORKER, workspace = WorkspaceIsolationMode.ISOLATED, canSpawn = true, maxSpawnDepth = 1, allowWrite = true, allowShell = true)
        val inheritPolicy = AgentProfilePolicy("explorer", AgentPreset.EXPLORER, workspace = WorkspaceIsolationMode.INHERIT, canSpawn = false, maxSpawnDepth = 0, allowWrite = true, allowShell = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val (grandChildId, checkoutPath) = DesktopProfileHost.open(cfg, envLookup = env).use { host ->
                val client = host.openTestClient(scope)
                val rootSid = try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    SessionId(client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId)
                } finally { client.close() }
                val workerSid = SessionId("${rootSid.value}:worker-1")
                val grandSid = SessionId("${rootSid.value}:grand-1")
                val workerWs = requireNotNull(host.worktreeManager.provisionForSubagent(rootSid, workerSid, isolatedPolicy))
                val grandWs = requireNotNull(host.worktreeManager.provisionForSubagent(workerSid, grandSid, inheritPolicy))
                assertEquals("Nested INHERIT grandchild must inherit parent's worktree", workerWs, grandWs)
                val patch = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
                assertTrue(patch.callTool("write_file", """{"path":"shared.txt","content":"grand-v1\n"}""", ToolCallContext(grandSid.value, "r1", "t1")).success)
                assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))
                val cp: Path = requireNotNull(host.worktreeManager.activeResourcesFor(workerWs)).workspaceRoot
                assertEquals("grand-v1\n", Files.readString(cp.resolve("shared.txt")))
                grandSid.value to cp
            }
            DesktopProfileHost.open(cfg, envLookup = env).use { host ->
                assertTrue(host.worktreeManager.isIsolatedWorktreeSession(grandChildId))
                val patch = host.worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
                assertTrue(patch.callTool("write_file", """{"path":"shared.txt","content":"grand-v2\n"}""", ToolCallContext(grandChildId, "r2", "t2")).success)
                assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))
                assertEquals("grand-v2\n", Files.readString(checkoutPath.resolve("shared.txt")))
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun productionWorktreeDisposalStopsAndClosesRealActiveDirectChildTurn() = runBlocking {
        val repo = initGitRepo("repo-p4-prod-cancel", mapOf("shared.txt" to "base\n"))
        val storage = temp.newFolder("st-p4-prod-cancel").toPath()
        val home = temp.newFolder("home-p4-prod-cancel").toPath()
        val transport = WorkerTransport()
        val model = DesktopModelConfig("openai", "gpt-test", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-p4", stream = false)
        val cfg = DesktopHostConfig(repo, storage, model, approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get, modelHttpTransport = transport).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(approvalMode = ApprovalMode.APPROVE_ALL)
                    val parentSid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    assertTrue(client.runTurnAndAwait(parentSid, "spawn-isolated-oneshot", interactive = true).succeeded)
                    val assignments = client.listAssignments(AssignmentListParams(parentSid)).assignments
                    assertEquals(1, assignments.size)
                    assertEquals("One-shot child must be settled/consumed before direct follow-up turn", AssignmentStateDto.CONSUMED, assignments.single().state)
                    val childSid = assignments.single().childSessionId
                    val wts = client.listWorktrees().worktrees
                    assertEquals("Expected one-shot worker worktree provisioned", 1, wts.size)
                    val wsId = wts.single().workspaceId
                    assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))

                    // Start a REAL direct follow-up turn on the already-settled one-shot child session.
                    client.startTurn(TurnStartParams(sessionId = childSid, inputText = "direct-followup-slow", approvalMode = ApprovalMode.APPROVE_ALL, interactive = true))
                    withTimeout(5_000L) { transport.directTurnEntered.await() }

                    // Exercise PRODUCTION DesktopProfileHost.stopWorktreeExecution (no stub canceller!).
                    val discarded = client.discardWorktree(wsId, confirm = true)
                    assertTrue("Production discard must cancel direct child turn and succeed: ${discarded.message}", discarded.ok && discarded.discarded)
                    withTimeout(5_000L) { transport.directTurnCancelled.await() }
                    assertFalse(Files.exists(Path.of(wts.single().checkoutPath)))
                    assertEquals("base\n", Files.readString(repo.resolve("shared.txt")))

                    // Any subsequent direct turn on the closed child session must be rejected by Ring-1.
                    val rejected = runCatching {
                        client.startTurn(TurnStartParams(sessionId = childSid, inputText = "after-discard", approvalMode = ApprovalMode.APPROVE_ALL))
                    }
                    assertTrue("Direct turn after worktree discard must be rejected because subtree is closed", rejected.isFailure)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    private inner class WorkerTransport : HttpTransport {
        val directTurnEntered = CompletableDeferred<Unit>()
        val directTurnCancelled = CompletableDeferred<Unit>()
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest): HttpResponse {
            val body = request.body!!.decodeToString()
            val msgs = Json.parseToJsonElement(body).jsonObject["messages"]?.jsonArray ?: JsonArray(emptyList())
            val userText = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "user" }
                .joinToString("\n") { it.jsonObject["content"]?.jsonPrimitive?.content.orEmpty() }
            val tools = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" }
            if ("direct-followup-slow" in userText) {
                directTurnEntered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    directTurnCancelled.complete(Unit)
                }
            }
            if ("hold-one-shot" in userText) {
                held.complete(Unit)
                release.await()
            }
            val json = when {
                "spawn-held" in userText && tools.isEmpty() ->
                    toolCall("held", "spawn_subagent", """{"prompt":"hold-one-shot","preset":"worker","label":"alpha"}""")
                "spawn-explorer" in userText && tools.isEmpty() ->
                    toolCall("inspect", "spawn_subagent", """{"prompt":"inspect-only","preset":"explorer","label":"wt-worker"}""")
                "spawn-explorer" in userText && tools.size == 1 ->
                    toolCall("wait", "await_subagent", """{"handle":"wt-worker","timeout_seconds":10}""")
                "spawn-isolated-oneshot" in userText && tools.isEmpty() ->
                    toolCall("sp1", "spawn_subagent", """{"prompt":"edit-in-worktree","preset":"worker","label":"wt-worker"}""")
                "spawn-isolated-oneshot" in userText && tools.size == 1 ->
                    toolCall("aw1", "await_subagent", """{"handle":"wt-worker","timeout_seconds":10}""")
                "edit-in-worktree" in userText && tools.isEmpty() ->
                    toolCall("wr1", "write_file", """{"path":"shared.txt","content":"isolated-edit\n"}""")
                "edit-in-worktree" in userText ->
                    textResp("Worktree edit complete.")
                else -> textResp("Parent done.")
            }
            return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), json.encodeToByteArray())
        }
        override fun stream(request: HttpRequest) = flow<HttpEvent> {
            val resp = execute(request)
            val msg = Json.parseToJsonElement(resp.body.decodeToString()).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val delta = msg["tool_calls"]?.jsonArray?.firstOrNull()?.jsonObject?.let { c ->
                val fn = c["function"]!!.jsonObject
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":${c["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}]}}]}"""
            } ?: """{"choices":[{"delta":{"content":${msg["content"]}}}]}"""
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
    }

    private inner class WorkerFixture {
        val repo = initGitRepo("repo", mapOf("shared.txt" to "base\n"))
        private val storage = temp.newFolder("storage").toPath()
        val registry: Path = storage.resolve("worktree-sessions.json")
        private val home = temp.newFolder("home").toPath()
        val transport = WorkerTransport()
        private val model = DesktopModelConfig("openai", "gpt-test", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-p4", stream = false)
        private val cfg = DesktopHostConfig(repo, storage, model, approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF)

        suspend fun <T> open(block: suspend (DesktopProfileHost, AppClient) -> T): T {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                return DesktopProfileHost.open(cfg, envLookup = mapOf("BOTHY_HOME" to home.toString())::get, modelHttpTransport = transport).use { host ->
                    val client = host.openTestClient(scope)
                    try {
                        client.initTestClient()
                        block(host, client)
                    } finally { client.close() }
                }
            } finally { scope.cancel() }
        }

        suspend fun spawnOneShot(prompt: String): String = open { host, client ->
            val parent = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(parent, prompt).succeeded)
            val assignment = client.listAssignments(AssignmentListParams(parent)).assignments.single()
            assertEquals(AssignmentStateDto.CONSUMED, assignment.state)
            val child = assignment.childSessionId
            val summary = requireNotNull(host.flogStore.getSummary(SessionId(child), false))
            assertEquals(parent, summary.parentSessionId?.value)
            assertEquals(host.flogStore.getSummary(SessionId(parent), false)?.workspaceId, summary.workspaceId)
            if (prompt == "spawn-isolated-oneshot") {
                val checkout = Path.of(client.listWorktrees().worktrees.single().checkoutPath)
                assertEquals("isolated-edit\n", Files.readString(checkout.resolve("shared.txt")))
            }
            child
        }
    }

    private suspend fun DesktopProfileHost.writeProbe(child: String) =
        worktreeManager.routingToolProviders().first { it.providerId == ApplyPatchToolProvider.PROVIDER_ID }
            .callTool("write_file", """{"path":"probe.txt","content":"test"}""", ToolCallContext(child, "r", "t"))

    private suspend fun DesktopProfileHost.assertUnavailable(child: String) {
        val result = writeProbe(child)
        assertFalse(result.resultJson, result.success)
        assertEquals("WORKTREE_UNAVAILABLE", Json.parseToJsonElement(result.resultJson).jsonObject.getValue("code").jsonPrimitive.content)
        assertFalse(Files.exists(canonicalWorkspaceDir.resolve("probe.txt")))
    }

    private suspend fun assertLostRegistry(damage: (Path, String) -> Unit) {
        val fixture = WorkerFixture()
        val child = fixture.spawnOneShot("spawn-isolated-oneshot")
        damage(fixture.registry, child)
        fixture.open { host, _ -> host.assertUnavailable(child) }
    }

    @Test(timeout = 30000)
    fun missingRegistryRejectsRealOneShotAfterRestart() = runBlocking {
        assertLostRegistry { file, _ -> Files.delete(file) }
    }

    @Test(timeout = 30000)
    fun emptyRegistryRejectsRealOneShotAfterRestart() = runBlocking {
        assertLostRegistry { file, _ -> Files.writeString(file, "{}") }
    }

    @Test(timeout = 30000)
    fun partialRegistryRejectsRealOneShotAfterRestart() = runBlocking {
        assertLostRegistry { file, child ->
            val registry = Json.parseToJsonElement(Files.readString(file)).jsonObject
            val sessions = registry.getValue("sessions").jsonObject
            assertTrue(child in sessions)
            Files.writeString(file, JsonObject(registry + ("sessions" to JsonObject(sessions - child))).toString())
        }
    }

    @Test(timeout = 30000)
    fun wellFormedRegistryMissingBothRecordsRejectsRealOneShotAfterRestart() = runBlocking {
        assertLostRegistry { file, _ -> Files.writeString(file, """{"sessions":{},"workspaces":{}}""") }
    }

    @Test(timeout = 30000)
    fun malformedRegistryRejectsRealOneShotAfterRestart() = runBlocking {
        assertLostRegistry { file, _ -> Files.writeString(file, "{truncated") }
    }

    @Test(timeout = 30000)
    fun explicitlyInheritedPrimarySurvivesRestart() = runBlocking {
        val fixture = WorkerFixture()
        val child = fixture.spawnOneShot("spawn-explorer")
        fixture.open { host, _ ->
            assertFalse(host.worktreeManager.isIsolatedWorktreeSession(child))
            assertTrue(host.writeProbe(child).success)
            assertEquals("test", Files.readString(fixture.repo.resolve("probe.txt")))
        }
    }

    private suspend fun AppClient.launchAlpha(parent: String, request: String): SwarmMemberDto {
        val launched = swarmLaunch(SwarmLaunchParams(
            parent, "coordinate", listOf(SwarmLaunchMemberSpecDto("alpha", "worker", "check files")),
            requestId = request, approvalMode = ApprovalMode.APPROVE_ALL, interactive = true,
        ))
        val id = launched.launchedMemberIds.single()
        awaitUntil { swarmStatus(parent).members.any { it.memberId == id && it.state == SwarmMemberStateDto.PARKED } }
        return swarmStatus(parent).members.single { it.memberId == id }
    }

    @Test(timeout = 30000)
    fun discardSwarmAlphaLeavesRunningOneShotAlphaAlone() = runBlocking {
        val fixture = WorkerFixture()
        fixture.open { host, client ->
            val parent = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            assertTrue(client.runTurnAndAwait(parent, "spawn-held").succeeded)
            withTimeout(5_000) { fixture.transport.held.await() }
            val member = client.launchAlpha(parent, "collision")
            assertEquals("alpha", member.name)
            suspend fun assignments() = client.listAssignments(AssignmentListParams(parent)).assignments
            val oneShot = assignments().single { it.mode == AssignmentModeDto.ONE_SHOT }
            assertEquals("alpha", oneShot.handle)
            assertEquals("alpha-2", assignments().single { it.childSessionId == member.sessionId }.handle)
            assertEquals(AssignmentStateDto.RUNNING, oneShot.state)
            assertTrue(client.discardWorktree(requireNotNull(member.workspaceId), confirm = true).discarded)
            assertEquals(AssignmentStateDto.RUNNING, assignments().single { it.assignmentId == oneShot.assignmentId }.state)
            fixture.transport.release.complete(Unit)
            awaitUntil { assignments().single { it.assignmentId == oneShot.assignmentId }.latestResult != null }
            assertEquals(AssignmentResultStatusDto.SUCCEEDED, assignments().single { it.assignmentId == oneShot.assignmentId }.latestResult?.status)
            assertTrue(client.runTurnAndAwait(oneShot.childSessionId, "still open").succeeded)
            assertTrue(host.writeProbe(oneShot.childSessionId).success)
            assertFalse(Files.exists(fixture.repo.resolve("probe.txt")))
        }
    }

    @Test(timeout = 30000)
    fun recreateDiscardedHandleRoutesOnlyNewGenerationAcrossRestart() = runBlocking {
        val fixture = WorkerFixture()
        val (old, fresh) = fixture.open { host, client ->
            val parent = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
            val old = client.launchAlpha(parent, "first")
            val id = requireNotNull(old.workspaceId)
            assertTrue(host.writeProbe(old.sessionId).success)
            assertTrue(client.discardWorktree(id, confirm = true).discarded)
            host.assertUnavailable(old.sessionId)
            val fresh = client.launchAlpha(parent, "second")
            assertEquals(id, fresh.workspaceId)
            assertNotEquals(old.sessionId, fresh.sessionId)
            host.assertUnavailable(old.sessionId)
            val probe = Path.of(client.listWorktrees().worktrees.single().checkoutPath).resolve("probe.txt")
            assertFalse(Files.exists(probe))
            assertTrue(host.writeProbe(fresh.sessionId).success)
            assertEquals("test", Files.readString(probe))
            old to fresh
        }
        fixture.open { host, _ ->
            host.assertUnavailable(old.sessionId)
            assertTrue(host.writeProbe(fresh.sessionId).success)
            assertFalse(Files.exists(fixture.repo.resolve("probe.txt")))
        }
    }

    private fun initGitRepo(name: String, files: Map<String, String>): Path {
        val dir = temp.newFolder(name).toPath()
        runGit(dir, "init", "-b", "main")
        runGit(dir, "config", "user.email", "test@bothy.local")
        runGit(dir, "config", "user.name", "Bothy Test")
        files.forEach { (rel, content) ->
            val target = dir.resolve(rel)
            Files.createDirectories(target.parent)
            Files.writeString(target, content)
        }
        runGit(dir, "add", "-A")
        runGit(dir, "commit", "-m", "initial")
        return dir
    }

    private fun runGit(dir: Path, vararg args: String) {
        val proc = ProcessBuilder(listOf("git") + args).directory(dir.toFile()).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("git ${args.joinToString(" ")} failed:\n$out", 0, proc.waitFor())
    }

    private fun swarmLaunchTransport(capturedWorkerSys: CopyOnWriteArrayList<String>): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = false
        override suspend fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), compute(request).encodeToByteArray())
        override fun stream(request: HttpRequest) = flow {
            val msg = Json.parseToJsonElement(compute(request)).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject
            val delta = msg["tool_calls"]?.jsonArray?.firstOrNull()?.jsonObject?.let { c ->
                val fn = c["function"]!!.jsonObject
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":${c["id"]},"type":"function","function":{"name":${fn["name"]},"arguments":${fn["arguments"]}}}]}}]}"""
            } ?: """{"choices":[{"delta":{"content":${msg["content"]}}}]}"""
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: $delta\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
        private fun compute(request: HttpRequest): String {
            val msgs = Json.parseToJsonElement(request.body!!.decodeToString()).jsonObject["messages"]?.jsonArray ?: JsonArray(emptyList())
            val sysText = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "system" }
                .joinToString("\n") { it.jsonObject["content"]?.jsonPrimitive?.content.orEmpty() }
            val userText = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "user" }
                .joinToString("\n") { it.jsonObject["content"]?.jsonPrimitive?.content.orEmpty() }
            val tools = msgs.filter { (it as? JsonObject)?.get("role")?.jsonPrimitive?.content == "tool" }
            if ("Inspect README" in userText || "Produce empty response" in userText) {
                capturedWorkerSys += sysText
            }
            return when {
                "Inspect README" in userText && tools.isEmpty() ->
                    toolCall("rp1", "report_and_park", """{"report":"README inspected cleanly","mentions_only":true}""")
                "Produce empty response" in userText ->
                    textResp("")
                "coordinate-launch-test" in userText && tools.isEmpty() ->
                    toolCall("aw1", "await_results", """{"timeout_seconds":10}""")
                else -> textResp("Coordinator synthesized results.")
            }
        }
    }

    private suspend fun awaitUntil(timeoutMs: Long = 10_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) { if (predicate()) return; delay(50L) }
        fail("Condition not satisfied within ${timeoutMs}ms")
    }

    private fun textResp(text: String) = """{"choices":[{"message":{"role":"assistant","content":${JsonPrimitive(text)}}}]}"""
    private fun toolCall(id: String, name: String, argsJson: String) =
        """{"choices":[{"message":{"role":"assistant","content":"","tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(argsJson)}}}]}}]}"""
}
