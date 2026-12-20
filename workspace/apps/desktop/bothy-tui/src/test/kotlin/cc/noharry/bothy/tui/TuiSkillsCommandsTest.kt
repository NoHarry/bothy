package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ClientRequests
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.InitializeResult
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcPeer
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.transport.InProcessChannels
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.desktop.protocol.DesktopSkillsListParams
import cc.noharry.bothy.desktop.protocol.DesktopSkillsListResult
import cc.noharry.bothy.desktop.protocol.WorkspaceStatusResult
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TuiSkillsCommandsTest {
    private fun newModel(): FullScreenTuiModel {
        val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor())
        val init = InitializeResult(3, "bothy-desktop-server", "1.0.0", workspaceRoot = "/tmp/ws", approvalMode = ApprovalMode.ASK)
        val cfg = ConfigSnapshotDto(1L, "openai", "gpt-5", "https://api.openai.com/v1", "openai-completions", approvalMode = ApprovalMode.ASK, sandboxMode = SandboxMode.AUTO, hasApiKey = true)
        model.applySnapshot(TuiHostSnapshot(init, cfg, WorkspaceStatusResult("/tmp/ws", "p", "/tmp/st", "1.0.0")), "sess-1", ApprovalMode.ASK)
        return model
    }

    @Test
    fun slashCatalogPopupAndPromptBuilderSupportDynamicSkillsWithoutShadowingBuiltins() {
        val skills = listOf(
            DesktopSkillItemDto("code-review", "Audit changes carefully", "workspace", ".agents/skills/code-review/SKILL.md"),
            DesktopSkillItemDto("deploy", "Release checklist", "global", "~/.agents/skills/deploy/SKILL.md"),
            DesktopSkillItemDto("help", "Should never shadow /help", "workspace", ".agents/skills/help/SKILL.md"),
        )
        val model = newModel()
        model.updateDiscoveredSkills(skills)

        model.insertInput("/")
        val all = model.slashMatches().map { it.first }
        assertTrue("/skills" in all)
        assertTrue("/reload-skills" in all)
        assertTrue("/code-review" in all)
        assertTrue("/deploy" in all)
        assertEquals(1, all.count { it == "/help" })
        assertTrue("/swarm" in all)
        assertTrue("/agents" !in all)
        assertTrue(TuiSlashCommands.insertsDraftOnSelect("/swarm", skills))
        assertTrue(TuiSlashCommands.insertsDraftOnSelect("/steer", skills))
        assertTrue(TuiSlashCommands.insertsDraftOnSelect("/code-review", skills))
        assertTrue(!TuiSlashCommands.insertsDraftOnSelect("/models", skills))
        assertTrue(!TuiSlashCommands.insertsDraftOnSelect("/skills", skills))

        model.clearInput()
        model.insertInput("/code-r")
        assertEquals(listOf("/code-review"), model.slashMatches().map { it.first })

        assertNull(TuiSlashCommands.resolveSkillCommand("/help", skills))
        assertEquals("code-review", TuiSlashCommands.resolveSkillCommand("/CODE-REVIEW", skills)?.name)
        val promptWithArgs = TuiSlashCommands.buildSkillInvocationPrompt("code-review", "check auth.kt")
        assertTrue("read_skill" in promptWithArgs && "code-review" in promptWithArgs && "check auth.kt" in promptWithArgs)
        val card = model.buildSkillsCardLines(skills).joinToString("\n")
        assertTrue("/code-review" in card && "[workspace]" in card && "[global]" in card)
    }

    @Test(timeout = 10000)
    fun fullScreenExtraFlowsListAndReloadSkillsViaDesktopRpc() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (clientCh, serverCh) = InProcessChannels.pair()
        val refreshFlags = CopyOnWriteArrayList<Boolean>()
        val serverPeer = startMockSkillsPeer(serverCh, scope, refreshFlags)
        val client = AppClient(clientCh, scope)
        val model = newModel()
        val uiBlocks = CopyOnWriteArrayList<() -> Unit>()
        val flows = FullScreenExtraFlows(TuiClientSession(client), model, scope) { uiBlocks += it }
        try {
            flows.handleSkillsCommand()
            withTimeout(3_000L) { while (uiBlocks.isEmpty()) delay(10L) }
            uiBlocks.removeAt(0).invoke()
            assertEquals(listOf("alpha"), model.discoveredSkills.map { it.name })

            flows.handleReloadSkillsCommand()
            withTimeout(3_000L) { while (uiBlocks.isEmpty()) delay(10L) }
            uiBlocks.removeAt(0).invoke()
            assertEquals(listOf("alpha", "beta"), model.discoveredSkills.map { it.name })
            assertEquals(listOf(false, true), refreshFlags.toList())
        } finally {
            client.close()
            serverPeer.close()
            scope.cancel()
        }
    }

    private fun startMockSkillsPeer(
        serverCh: cc.noharry.agent.appserver.protocol.transport.MessageChannel,
        scope: CoroutineScope,
        refreshFlags: CopyOnWriteArrayList<Boolean>,
    ): JsonRpcPeer = JsonRpcPeer(serverCh, scope, onNotification = {}, onRequest = { req ->
        when (req.method) {
            ClientRequests.INITIALIZE.name -> ProtocolJson.encodeToJsonElement(
                InitializeResult.serializer(),
                InitializeResult(3, "bothy-desktop-server", "1.0.0", workspaceRoot = "/tmp/ws", approvalMode = ApprovalMode.ASK),
            )
            DesktopExtensionMethods.SKILLS_LIST.name -> {
                val p = ProtocolJson.decodeFromJsonElement(DesktopSkillsListParams.serializer(), req.params!!)
                refreshFlags += p.refresh
                val items = if (p.refresh) {
                    listOf(
                        DesktopSkillItemDto("alpha", "Alpha skill", "workspace", ".agents/skills/alpha/SKILL.md"),
                        DesktopSkillItemDto("beta", "Newly added skill", "global", "~/.agents/skills/beta/SKILL.md"),
                    )
                } else {
                    listOf(DesktopSkillItemDto("alpha", "Alpha skill", "workspace", ".agents/skills/alpha/SKILL.md"))
                }
                ProtocolJson.encodeToJsonElement(DesktopSkillsListResult.serializer(), DesktopSkillsListResult(items))
            }
            else -> error("Unexpected RPC: ${req.method}")
        }
    }).also { it.start() }
}
