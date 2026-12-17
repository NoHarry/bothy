@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * First-principles end-to-end desktop verification over canonical `DesktopProfileHost` + `AppClient`:
 * 1. Bad absolute patch path -> structured PATH_OUTSIDE_WORKSPACE -> corrected patch -> COMPLETED.
 * 2. Five consecutive non-zero shell commands -> patch -> passing command -> COMPLETED (no breaker trip).
 * 3. Five consecutive patch context mismatches -> valid patch -> COMPLETED.
 * 4. Unified workspace inspection (`list_dir`, `glob`, `read_file`, `grep`) + human ASK approval flow.
 */
class FirstPrinciplesDesktopTest {
    @JvmField @Rule val temp = TemporaryFolder()

    private fun hostConfig(ws: Path, mode: ApprovalMode = ApprovalMode.APPROVE_ALL, vararg rounds: DesktopMockRound) = DesktopHostConfig(
        workspaceDir = ws, storageDir = temp.newFolder().toPath(),
        model = DesktopModelConfig(protocol = "mock", model = "mock-fp", mockScript = rounds.toList()),
        approvalMode = mode,
    )

    private fun patchCall(id: String, patch: String) =
        DesktopMockToolCall(id, "apply_patch", buildJsonObject { put("patch", patch) }.toString())

    @Test(timeout = 15000)
    fun badAbsolutePatchPathRecoversWithTypedErrorAndFinishesCompleted() = runBlocking {
        val ws = temp.newFolder("ws-abs").toPath()
        val target = ws.resolve("app.py")
        Files.writeString(target, "x = 1\n")
        val badPatch = "*** Begin Patch\n*** Update File: /etc/app.py\n@@\n-x = 1\n+x = 2\n*** End Patch"
        val goodPatch = "*** Begin Patch\n*** Update File: ${target.toRealPath()}\n@@ -1,1 +1,1 @@\n-x = 1\n+x = 2\n*** End Patch"
        val cfg = hostConfig(
            ws, ApprovalMode.APPROVE_ALL,
            DesktopMockRound(toolCalls = listOf(patchCall("p1", badPatch))),
            DesktopMockRound(toolCalls = listOf(patchCall("p2", goodPatch))),
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("v1", "exec_command", """{"command":"python3 app.py"}"""))),
            DesktopMockRound(text = "Updated app.py cleanly."),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val res = client.runTurnAndAwait(sid, "update app.py")
                    assertTrue(res.succeeded)
                    assertEquals("Updated app.py cleanly.", res.finalResponse)
                    assertEquals("x = 2\n", Files.readString(target))
                    assertEquals(3, res.toolCalls.size)
                    val errJson = res.toolCalls[0].output.orEmpty()
                    assertTrue("Expected PATH_OUTSIDE_WORKSPACE, got: $errJson", "PATH_OUTSIDE_WORKSPACE" in errJson)
                    assertFalse("Must never emit opaque Failed requirement., got: $errJson", "Failed requirement" in errJson)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun fiveFailingCommandsThenPatchThenPassingCommandFinishesCompleted() = runBlocking {
        val ws = temp.newFolder("ws-tdd").toPath()
        Files.writeString(ws.resolve("check.py"), "import sys\nsys.exit(1)\n")
        val runCheck = """{"command":"python3 check.py"}"""
        val fixPatch = "*** Begin Patch\n*** Update File: check.py\n@@\n-sys.exit(1)\n+print('PASS')\n*** End Patch"
        val rounds = buildList {
            repeat(5) { idx -> add(DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("fail-$idx", "exec_command", runCheck)))) }
            add(DesktopMockRound(toolCalls = listOf(patchCall("fix", fixPatch))))
            add(DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("pass", "exec_command", runCheck))))
            add(DesktopMockRound(text = "All tests now pass."))
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(hostConfig(ws, ApprovalMode.APPROVE_ALL, *rounds.toTypedArray())).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val res = client.runTurnAndAwait(sid, "fix check.py")
                    assertTrue(res.succeeded)
                    assertEquals("All tests now pass.", res.finalResponse)
                    assertEquals(7, res.toolCalls.size)
                    for (i in 0 until 5) {
                        val obj = Json.parseToJsonElement(res.toolCalls[i].output!!).jsonObject
                        assertTrue(obj["ok"]!!.jsonPrimitive.boolean)
                        assertFalse(obj["command_succeeded"]!!.jsonPrimitive.boolean)
                        assertEquals(1, obj["exit_code"]!!.jsonPrimitive.int)
                    }
                    val finalCheck = Json.parseToJsonElement(res.toolCalls[6].output!!).jsonObject
                    assertTrue(finalCheck["command_succeeded"]!!.jsonPrimitive.boolean)
                    assertTrue("PASS" in finalCheck["stdout"]!!.jsonPrimitive.content)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 15000)
    fun fivePatchContextMismatchesDoNotBlockSubsequentValidPatch() = runBlocking {
        val ws = temp.newFolder("ws-mismatch").toPath()
        Files.writeString(ws.resolve("target.txt"), "hello\nworld\n")
        val wrong = "*** Begin Patch\n*** Update File: target.txt\n@@\n-nope\n+yes\n*** End Patch"
        val right = "*** Begin Patch\n*** Update File: target.txt\n@@\n-world\n+earth\n*** End Patch"
        val rounds = buildList {
            repeat(5) { idx -> add(DesktopMockRound(toolCalls = listOf(patchCall("bad-$idx", wrong)))) }
            add(DesktopMockRound(toolCalls = listOf(patchCall("good", right))))
            add(DesktopMockRound(text = "Patched target.txt."))
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(hostConfig(ws, ApprovalMode.APPROVE_ALL, *rounds.toTypedArray())).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val res = client.runTurnAndAwait(sid, "patch target.txt")
                    assertTrue(res.succeeded)
                    assertEquals("hello\nearth\n", Files.readString(ws.resolve("target.txt")))
                    assertEquals(6, res.toolCalls.size)
                    for (i in 0 until 5) assertTrue("PATCH_CONTEXT_MISMATCH" in res.toolCalls[i].output.orEmpty())
                    assertTrue("\"ok\":true" in res.toolCalls[5].output.orEmpty())
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 15000)
    fun workspaceInspectionAndHumanAskApprovalWorkWithShortToolNames() = runBlocking {
        val ws = temp.newFolder("ws-ask").toPath()
        Files.writeString(ws.resolve("a.txt"), "alpha\nbeta\n")
        val approvals = AtomicInteger(0)
        val cfg = hostConfig(
            ws, ApprovalMode.ASK,
            DesktopMockRound(
                toolCalls = listOf(
                    DesktopMockToolCall("l1", "list_dir", "{}"),
                    DesktopMockToolCall("g1", "glob", """{"pattern":"*.txt"}"""),
                    DesktopMockToolCall("r1", "read_file", """{"path":"a.txt"}"""),
                    DesktopMockToolCall("s1", "grep", """{"pattern":"beta"}"""),
                ),
            ),
            DesktopMockRound(
                toolCalls = listOf(DesktopMockToolCall("e1", "edit_file", """{"path":"a.txt","old_string":"beta","new_string":"gamma"}""")),
            ),
            DesktopMockRound(text = "Edited after approval."),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openInProcessClient(scope) { req ->
                    approvals.incrementAndGet()
                    assertEquals("edit_file", req.tool)
                    ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
                }
                try {
                    client.initTestClient(approvalMode = ApprovalMode.ASK)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.ASK)).sessionId
                    val res = client.runTurnAndAwait(sid, "inspect and edit", approvalMode = ApprovalMode.ASK)
                    assertTrue(res.succeeded)
                    assertEquals(1, approvals.get())
                    assertEquals("alpha\ngamma\n", Files.readString(ws.resolve("a.txt")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }
}
