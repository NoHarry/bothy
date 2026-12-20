@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.workspaceStatus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopInteractiveSettingsTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test(timeout = 20000)
    fun interactiveDesktopAllowsOverTwentyRoundsByDefaultAndEnforcesExplicitCap() = runBlocking {
        val ws = temp.newFolder("ws-rounds").toPath()
        Files.writeString(ws.resolve("note.txt"), "hello\n", StandardCharsets.UTF_8)
        val rounds = (1..24).map { idx ->
            DesktopMockRound(
                toolCalls = listOf(
                    DesktopMockToolCall("read-$idx", "read_file", """{"path":"note.txt"}"""),
                ),
            )
        } + DesktopMockRound(text = "completed-24-rounds")
        val cfg = DesktopHostConfig(
            workspaceDir = ws,
            storageDir = temp.newFolder("st-rounds").toPath(),
            model = DesktopModelConfig("mock", "test", mockScript = rounds),
            approvalMode = ApprovalMode.ASK,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(interactive = true, approvalMode = ApprovalMode.APPROVE_ALL)
                    val sid = client.createSession(SessionCreateParams(title = "long")).sessionId
                    val res = client.runTurnAndAwait(sid, "run many read rounds", interactive = true)
                    assertTrue("Expected >20 rounds to succeed, got $res", res.succeeded)
                    assertEquals("completed-24-rounds", res.finalResponse)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun interactiveHostStartsInAskAndAllowsLiveApprovalSwitchAndReasoningPersistence() = runBlocking {
        val bothyHome = Files.createDirectories(temp.newFolder("home-opt").toPath().resolve(".bothy"))
        val cfgFile = bothyHome.resolve("config.json")
        Files.writeString(cfgFile, """{"model":"mock/default","approvalMode":"ASK"}""", StandardCharsets.UTF_8)
        val ws = temp.newFolder("ws-opt").toPath()
        val patch = "*** Begin Patch\n*** Add File: created.txt\n+ok\n*** End Patch"
        val tool = DesktopMockToolCall("c1", "apply_patch", buildJsonObject { put("patch", patch) }.toString())
        val env = mapOf("BOTHY_HOME" to bothyHome.toString())::get
        val baseCfg = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = ws, storageDir = temp.newFolder("st-opt").toPath(), configFile = cfgFile, protocol = "mock", model = "default"),
            envLookup = env,
        ).copy(model = DesktopModelConfig("mock", "default", mockScript = listOf(DesktopMockRound(toolCalls = listOf(tool)), DesktopMockRound("done"))))
        val prompts = AtomicInteger(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(baseCfg, envLookup = env).use { host ->
                val client = host.openInProcessClient(scope) { req ->
                    prompts.incrementAndGet()
                    ApprovalRespondParams(req.sessionId, req.approvalId, ApprovalDecision.APPROVE_ONCE)
                }
                try {
                    assertEquals(ApprovalMode.ASK, client.initTestClient(interactive = true, approvalMode = ApprovalMode.APPROVE_ALL).approvalMode)
                    val sid = client.createSession(SessionCreateParams(title = "live")).sessionId
                    assertEquals(ApprovalMode.APPROVE_ALL, client.setConfigOption(ConfigSetOptionParams("approvalMode", JsonPrimitive("APPROVE_ALL"))).approvalMode)
                    assertEquals("high", client.setConfigOption(ConfigSetOptionParams("reasoningEffort", JsonPrimitive("high"))).reasoningEffort)
                    assertEquals("high", client.workspaceStatus().reasoningEffort)
                    val savedHigh = Json.parseToJsonElement(Files.readString(cfgFile)).jsonObject
                    assertEquals("APPROVE_ALL", savedHigh["approvalMode"]?.jsonPrimitive?.content)
                    assertEquals("high", savedHigh["reasoningEffort"]?.jsonPrimitive?.content)
                    assertNull(client.setConfigOption(ConfigSetOptionParams("reasoningEffort", JsonPrimitive("default"))).reasoningEffort)
                    assertNull(client.workspaceStatus().reasoningEffort)
                    assertFalse("reasoningEffort" in Json.parseToJsonElement(Files.readString(cfgFile)).jsonObject)
                    val res = client.runTurnAndAwait(sid, "apply patch", approvalMode = ApprovalMode.APPROVE_ALL, interactive = true)
                    assertTrue("Expected patch to succeed without prompts after switching to APPROVE_ALL", res.succeeded)
                    assertEquals(0, prompts.get())
                    assertEquals("ok\n", Files.readString(ws.resolve("created.txt")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }
}
