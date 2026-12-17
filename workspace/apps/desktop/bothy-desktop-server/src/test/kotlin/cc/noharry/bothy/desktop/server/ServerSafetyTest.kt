@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ServerSafetyTest {
    @JvmField @Rule val temp = TemporaryFolder()

    private fun patchConfig(ws: java.nio.file.Path, approval: ApprovalMode = ApprovalMode.ASK): DesktopHostConfig {
        val patch = "*** Begin Patch\n*** Add File: result\n+confirmed\n*** End Patch"
        val tool = DesktopMockToolCall("call", "apply_patch", buildJsonObject { put("patch", patch) }.toString())
        return DesktopHostConfig(
            workspaceDir = ws, storageDir = temp.newFolder().toPath(),
            model = DesktopModelConfig("mock", "test", mockScript = listOf(DesktopMockRound(toolCalls = listOf(tool)), DesktopMockRound("done"))),
            approvalMode = approval,
        )
    }

    @Test(timeout = 15000)
    fun perConnectionCeilingsEnforceIndependentPoliciesAndAllowApprovalFlow() = runBlocking {
        val ws = temp.newFolder("ws-ceil").toPath()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(patchConfig(ws, ApprovalMode.ASK)).use { host ->
                val prompt = CompletableDeferred<ApprovalRequestParams>()
                val release = CompletableDeferred<Unit>()
                val first = host.openInProcessClient(scope) { req ->
                    prompt.complete(req)
                    release.await()
                    ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
                }
                val second = host.openInProcessClient(scope)
                try {
                    val i1 = first.initTestClient(interactive = true, approvalMode = ApprovalMode.ASK)
                    val i2 = second.initTestClient(interactive = true, approvalMode = ApprovalMode.DENY_ALL, allowShell = false)
                    assertEquals(ApprovalMode.ASK, i1.approvalMode)
                    assertEquals(ApprovalMode.DENY_ALL, i2.approvalMode)
                    assertFalse(i2.shellEnabled)

                    val sid = first.createSession(SessionCreateParams(approvalMode = ApprovalMode.ASK)).sessionId
                    val active = async { first.runTurnAndAwait(sid, "create", approvalMode = ApprovalMode.ASK) }
                    val req = prompt.await()
                    assertEquals("apply_patch", req.tool)
                    release.complete(Unit)
                    val res = active.await()
                    assertTrue(res.succeeded)
                    assertEquals("confirmed\n", Files.readString(ws.resolve("result")))
                } finally { first.close(); second.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 15000)
    fun interruptingLiveCommandStopsChildAndPreventsSubsequentTools() = runBlocking {
        val ws = temp.newFolder("ws-int").toPath()
        val shell = """{"command":"echo started > started; sleep 2; echo late > late","yield_ms":5000}"""
        val next = """{"command":"echo next > next"}"""
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = temp.newFolder().toPath(),
            model = DesktopModelConfig(
                "mock", "test",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("first", "exec_command", shell))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("second", "exec_command", next))),
                    DesktopMockRound("done"),
                ),
            ),
            approvalMode = ApprovalMode.APPROVE_ALL,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val run = async { client.runTurnAndAwait(sid, "run") }
                    while (!Files.exists(ws.resolve("started"))) delay(20)
                    assertTrue(client.interruptTurn(sid, "user-cancel").interrupted)
                    val outcome = run.await()
                    assertFalse(outcome.succeeded)
                    delay(2200)
                    assertFalse(Files.exists(ws.resolve("late")))
                    assertFalse(Files.exists(ws.resolve("next")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 15000)
    fun sessionExportMetricsEmitsCanonicalSchemaAndZeroLogDb() = runBlocking {
        val ws = temp.newFolder("ws-metrics").toPath()
        val store = temp.newFolder("st-metrics").toPath()
        val cfg = DesktopHostConfig(
            workspaceDir = ws, storageDir = store,
            model = DesktopModelConfig("mock", "test", mockScript = listOf(DesktopMockRound(text = "hello"))),
            approvalMode = ApprovalMode.APPROVE_ALL,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    assertTrue(client.runTurnAndAwait(sid, "hi").succeeded)
                    val exported = client.exportMetrics(sid)
                    assertEquals("metrics-export.v1", exported.schemaVersion)
                    val obj = Json.parseToJsonElement(exported.metricsJson).jsonObject
                    assertEquals("metrics-export.v1", obj["schemaVersion"]?.jsonPrimitive?.content)
                    assertEquals(sid, obj["sessionId"]?.jsonPrimitive?.content)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
        assertFalse("Zero log.db created", Files.exists(store.resolve("log.db")))
    }

    @Test(timeout = 15000)
    fun deleteSessionCancelsPendingApprovalTurnCleanly() = runBlocking {
        val ws = temp.newFolder("ws-del-cancel").toPath()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(patchConfig(ws, ApprovalMode.ASK)).use { host ->
                val prompt = CompletableDeferred<Unit>()
                val client = host.openInProcessClient(scope) {
                    prompt.complete(Unit)
                    awaitCancellation()
                }
                try {
                    client.initTestClient(approvalMode = ApprovalMode.ASK)
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.ASK)).sessionId
                    val run = async { runCatching { client.runTurnAndAwait(sid, "create", approvalMode = ApprovalMode.ASK) } }
                    prompt.await()
                    assertTrue(client.deleteSession(sid).deleted)
                    run.await()
                    assertTrue(client.listSessions().items.none { it.sessionId == sid })
                    assertFalse(Files.exists(ws.resolve("result")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }
}
