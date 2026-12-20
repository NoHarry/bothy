@file:OptIn(cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionReadParams
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopTodoToolTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    @Test
    fun updateTodoAndSwarmChildSessionReadWorkEndToEnd() = runBlocking {
        val ws = temp.newFolder("todo-ws").toPath()
        val store = temp.newFolder("todo-store").toPath()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val overrides = DesktopConfigOverrides(workspaceDir = ws, storageDir = store, protocol = "mock", model = "mock-todo", approvalPolicy = "approve_all")
        val script = listOf(
            DesktopMockRound(
                toolCalls = listOf(
                    DesktopMockToolCall("tc-1", "update_todo", """{"todos":[{"id":"1","content":"Setup SVG","status":"completed"},{"id":"2","content":"Spawn artist","status":"in_progress"}]}"""),
                    DesktopMockToolCall("tc-2", "swarm_add", """{"name":"scene-artist","preset":"worker","brief":"Draft SVG scene"}"""),
                ),
            ),
            DesktopMockRound(text = "Child agent report: SVG layers ready!"),
            DesktopMockRound(text = "Coordinator finished."),
        )
        val baseCfg = DesktopConfigLoader.load(overrides)
        val cfg = baseCfg.copy(model = baseCfg.model.copy(mockScript = script))
        try {
            DesktopProfileHost.open(cfg, overrides).use { host ->
                val client = host.openInProcessClient(scope)
                try {
                    val init = client.initialize(InitializeParams("test", "1.0", ConnectionCeilingDto(interactive = true, maxApprovalMode = ApprovalMode.APPROVE_ALL)))
                    assertTrue("todo" in init.features)
                    val root = client.createSession(SessionCreateParams(title = "todo-e2e"))
                    client.subscribe(root.sessionId, focus = true)
                    client.startTurn(TurnStartParams(root.sessionId, "build svg", approvalMode = ApprovalMode.APPROVE_ALL, interactive = true))
                    withTimeout(6_000L) {
                        while (client.swarmStatus(root.sessionId).members.isEmpty()) delay(25L)
                    }
                    val member = client.swarmStatus(root.sessionId).members.single()
                    var childItems = emptyList<cc.noharry.agent.appserver.protocol.SessionItemDto>()
                    withTimeout(6_000L) {
                        while (childItems.none { it.text?.contains("Draft SVG scene") == true }) {
                            childItems = client.readSession(SessionReadParams(member.sessionId, limit = 100)).items
                            delay(25L)
                        }
                    }
                    assertTrue(
                        "Child session must expose initial brief for click inspection: $childItems",
                        childItems.any { it.text?.contains("Draft SVG scene") == true },
                    )
                } finally {
                    client.close()
                }
            }
        } finally {
            scope.cancel()
        }
    }
}
