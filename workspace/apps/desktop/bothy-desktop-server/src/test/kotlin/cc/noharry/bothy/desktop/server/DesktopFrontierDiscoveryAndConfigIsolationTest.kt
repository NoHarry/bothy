@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.agent.appserver.protocol.ConfigSetOptionParams
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.listDesktopSkills
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopFrontierDiscoveryAndConfigIsolationTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test
    fun bothyHomeAndUserHomeRespectPrecedenceWithoutPollutingRealHome() {
        val fallback = temp.newFolder("fallback-home").toPath()
        val envHome = temp.newFolder("env-home").toPath()
        val explicitBothy = temp.newFolder("explicit-bothy").toPath()

        assertEquals(fallback, DesktopConfigLoader.userHome(envLookup = { null }, defaultHomeDir = fallback))
        assertEquals(fallback.resolve(".bothy"), DesktopConfigLoader.bothyHome(envLookup = { null }, defaultHomeDir = fallback))
        assertEquals(envHome, DesktopConfigLoader.userHome(envLookup = mapOf("HOME" to envHome.toString())::get, defaultHomeDir = fallback))
        assertEquals(envHome.resolve(".bothy"), DesktopConfigLoader.bothyHome(envLookup = mapOf("HOME" to envHome.toString())::get, defaultHomeDir = fallback))
        assertEquals(
            explicitBothy,
            DesktopConfigLoader.bothyHome(
                envLookup = mapOf("BOTHY_HOME" to explicitBothy.toString(), "HOME" to envHome.toString())::get,
                defaultHomeDir = fallback,
            ),
        )
    }

    @Test(timeout = 20000)
    fun cliMockOverrideDoesNotLeakIntoOnDiskConfigWhenTogglingUnrelatedOption() = runBlocking {
        val fakeHome = temp.newFolder("fake-home").toPath()
        val bothyHome = Files.createDirectories(fakeHome.resolve(".bothy"))
        val cfgFile = bothyHome.resolve("config.json")
        Files.writeString(
            cfgFile,
            """{"model":"openai/gpt-5","provider":{"openai":{"api":"openai-completions","options":{"baseURL":"https://api.openai.com/v1","apiKey":"sk-real-key"}}}}""",
            StandardCharsets.UTF_8,
        )
        val env = mapOf("HOME" to fakeHome.toString())::get
        val overrides = DesktopConfigOverrides(
            workspaceDir = temp.newFolder("ws-cli-iso").toPath(),
            storageDir = temp.newFolder("st-cli-iso").toPath(),
            configFile = cfgFile,
            protocol = "mock",
            model = "mock-smoke",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.openFromOverrides(overrides, envLookup = env).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient(interactive = true)
                    assertEquals("mock", client.getConfig().providerId)
                    assertEquals("mock-smoke", client.getConfig().model)
                    assertTrue(client.setConfigOption(ConfigSetOptionParams("planMode", JsonPrimitive(true))).planMode)
                    assertEquals("high", client.setConfigOption(ConfigSetOptionParams("reasoningEffort", JsonPrimitive("high"))).reasoningEffort)
                    assertOnDiskConfigUntouchedModelAndProvider(cfgFile, expectedModel = "openai/gpt-5")

                    val switched = client.setModel(ConfigSetModelParams(providerId = "openai", model = "gpt-5-mini"))
                    assertEquals("openai", switched.providerId)
                    assertEquals("gpt-5-mini", switched.model)
                    assertOnDiskConfigUntouchedModelAndProvider(cfgFile, expectedModel = "openai/gpt-5-mini")
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test
    fun skillsDiscoveryWalksGitAncestorsGlobalAgentsAndControlledSymlinks() {
        val fakeHome = temp.newFolder("skills-user-home").toPath()
        val bothyHome = Files.createDirectories(fakeHome.resolve(".bothy"))
        val outsideRoot = temp.newFolder("outside-repo").toPath()
        val repoRoot = Files.createDirectories(outsideRoot.resolve("repo"))
        Files.createDirectories(repoRoot.resolve(".git"))
        val subCwd = Files.createDirectories(repoRoot.resolve("packages/app"))

        writeSkill(outsideRoot.resolve(".agents/skills/escaped-parent/SKILL.md"), "escaped-parent", "Must NOT cross .git")
        writeSkill(repoRoot.resolve(".agents/skills/shared/SKILL.md"), "shared", "Repo root shared")
        writeSkill(repoRoot.resolve(".agents/skills/root-only/SKILL.md"), "root-only", "From repo root")
        writeSkill(subCwd.resolve(".agents/skills/shared/SKILL.md"), "shared", "CWD override shared")
        writeSkill(fakeHome.resolve(".agents/skills/global-agent/SKILL.md"), "global-agent", "From ~/.agents/skills")
        writeSkill(fakeHome.resolve(".claude/skills/global-claude/SKILL.md"), "global-claude", "From ~/.claude/skills")
        writeSkill(bothyHome.resolve("skills/global-bothy/SKILL.md"), "global-bothy", "From ~/.bothy/skills")

        val externalLinked = Files.createDirectories(temp.newFolder("linked-store").toPath().resolve("linked-skill"))
        writeSkill(externalLinked.resolve("SKILL.md"), "linked-skill", "Symlinked directory skill")
        val subAgentsSkills = Files.createDirectories(subCwd.resolve(".agents/skills"))
        Files.createSymbolicLink(subAgentsSkills.resolve("linked-skill"), externalLinked)

        val secretFile = temp.newFile("secret-outside.md").toPath().also { Files.writeString(it, "---\nname: bad\n---\nsecret") }
        val badSkillDir = Files.createDirectories(subAgentsSkills.resolve("escaping-skill-md"))
        Files.createSymbolicLink(badSkillDir.resolve("SKILL.md"), secretFile)

        val discovered = DesktopSkillsLoader.discoverSkills(bothyHome, WorkspacePathGuard(subCwd), fakeHome)
        val byName = discovered.associateBy { it.name }
        assertFalse("Must not escape above .git root", "escaped-parent" in byName)
        assertFalse("Must reject escaping SKILL.md symlink", "bad" in byName || "escaping-skill-md" in byName)
        assertEquals("CWD override shared", byName["shared"]?.rawDescription)
        assertEquals("workspace", byName["root-only"]?.scope)
        assertEquals("workspace", byName["linked-skill"]?.scope)
        assertEquals("global", byName["global-agent"]?.scope)
        assertEquals("global", byName["global-claude"]?.scope)
        assertEquals("global", byName["global-bothy"]?.scope)
    }

    @Test(timeout = 25000)
    fun skillsAreSessionCachedForPromptCacheRefreshForNewSessionsAndLiveReloadViaRpc() = runBlocking {
        val fakeHome = temp.newFolder("skills-live-home").toPath()
        val repoRoot = temp.newFolder("skills-live-repo").toPath().also { Files.createDirectories(it.resolve(".git")) }
        writeSkill(repoRoot.resolve(".agents/skills/alpha/SKILL.md"), "alpha", "Alpha v1", body = "Alpha body v1")

        val captured = mutableListOf<String>()
        val cfg = DesktopHostConfig(
            repoRoot, temp.newFolder("skills-live-st").toPath(),
            DesktopModelConfig("openai", "gpt-5", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-1", stream = false),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("HOME" to fakeHome.toString())::get, modelHttpTransport = capturingTransport(captured)).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val s1 = client.createSession(SessionCreateParams(title = "s1")).sessionId
                    assertTrue(client.runTurnAndAwait(s1, "turn 1").succeeded)
                    val sys1 = extractSystemPrompt(captured[0])
                    assertTrue("alpha" in sys1)

                    writeSkill(repoRoot.resolve(".agents/skills/beta/SKILL.md"), "beta", "Beta live skill", body = "Beta body live")
                    writeSkill(repoRoot.resolve(".agents/skills/alpha/SKILL.md"), "alpha", "Alpha v1", body = "Alpha body v2 edited")

                    assertTrue(client.runTurnAndAwait(s1, "turn 2").succeeded)
                    assertEquals("Active session must keep byte-identical system prompt for KV cache", sys1, extractSystemPrompt(captured[1]))

                    val s2 = client.createSession(SessionCreateParams(title = "s2")).sessionId
                    assertTrue(client.runTurnAndAwait(s2, "turn 1").succeeded)
                    assertTrue("New session must discover beta", "Beta live skill" in extractSystemPrompt(captured[2]))

                    val liveRead = DesktopSkillToolProvider(host.kitPlugin.skillManager)
                        .callTool("read_skill", """{"name":"alpha"}""", ToolCallContext(s1, "r1", "t1"))
                    assertTrue(liveRead.success && "Alpha body v2 edited" in liveRead.resultJson)

                    val listed = client.listDesktopSkills(refresh = true).skills
                    assertTrue(listed.any { it.name == "beta" && it.scope == "workspace" })
                    assertTrue(client.runTurnAndAwait(s1, "turn 3 after refresh").succeeded)
                    assertTrue("Refresh=true must invalidate cached session snapshot", "Beta live skill" in extractSystemPrompt(captured[3]))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 25000)
    fun agentsLoaderDeduplicatesSymlinksRefreshesPerSessionWithoutDoubleInjectAndPreservesCache() = runBlocking {
        val fakeHome = temp.newFolder("agents-home").toPath()
        val repoRoot = temp.newFolder("agents-repo").toPath().also { Files.createDirectories(it.resolve(".git")) }
        val subCwd = Files.createDirectories(repoRoot.resolve("packages/core"))
        Files.writeString(repoRoot.resolve("AGENTS.md"), "ROOT_REPO_RULE_UNIQUE", StandardCharsets.UTF_8)
        Files.writeString(subCwd.resolve("AGENTS.md"), "SUB_CWD_RULE_V1", StandardCharsets.UTF_8)
        Files.createSymbolicLink(subCwd.resolve("CLAUDE.md"), subCwd.resolve("AGENTS.md"))
        Files.writeString(subCwd.resolve("AGENT.md"), "SUB_AGENT_MD_FALLBACK", StandardCharsets.UTF_8)

        val captured = mutableListOf<String>()
        val cfg = DesktopHostConfig(
            subCwd, temp.newFolder("agents-st").toPath(),
            DesktopModelConfig("openai", "gpt-5", api = "openai-completions", baseUrl = "http://mock.local/v1", explicitApiKey = "k-1", stream = false),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("HOME" to fakeHome.toString())::get, modelHttpTransport = capturingTransport(captured)).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val s1 = client.createSession(SessionCreateParams(title = "a1")).sessionId
                    assertTrue(client.runTurnAndAwait(s1, "hi").succeeded)
                    val sys1 = extractSystemPrompt(captured[0])
                    assertTrue("ROOT_REPO_RULE_UNIQUE" in sys1)
                    assertTrue("SUB_AGENT_MD_FALLBACK" in sys1)
                    assertEquals("Symlinked CLAUDE.md -> AGENTS.md must be injected exactly once", 1, Regex("SUB_CWD_RULE_V1").findAll(sys1).count())

                    Files.writeString(subCwd.resolve("AGENTS.md"), "SUB_CWD_RULE_V2", StandardCharsets.UTF_8)
                    assertTrue(client.runTurnAndAwait(s1, "turn 2").succeeded)
                    assertEquals("Active session prefix must stay byte-identical", sys1, extractSystemPrompt(captured[1]))

                    val s2 = client.createSession(SessionCreateParams(title = "a2")).sessionId
                    assertTrue(client.runTurnAndAwait(s2, "hi").succeeded)
                    val sys2 = extractSystemPrompt(captured[2])
                    assertNotEquals(sys1, sys2)
                    assertTrue("New session must pick up edited AGENTS.md", "SUB_CWD_RULE_V2" in sys2)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun stage2SubdirectoryInstructionsAttachInToolResultWithoutChangingSystemPrompt() = runBlocking {
        val fakeHome = temp.newFolder("s2-home").toPath()
        val repoRoot = temp.newFolder("s2-repo").toPath().also { Files.createDirectories(it.resolve(".git")) }
        val nested = Files.createDirectories(repoRoot.resolve("packages/web/src"))
        Files.writeString(repoRoot.resolve("packages/web/AGENTS.md"), "WEB_PKG_LAZY_RULE", StandardCharsets.UTF_8)
        Files.writeString(nested.resolve("App.kt"), "val hello = 1\n", StandardCharsets.UTF_8)

        val script = listOf(
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("r1", "read_file", """{"path":"packages/web/src/App.kt"}"""))),
            DesktopMockRound(text = "read-1-done"),
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("r2", "read_file", """{"path":"packages/web/src/App.kt"}"""))),
            DesktopMockRound(text = "read-2-done"),
        )
        val cfg = DesktopHostConfig(
            repoRoot, temp.newFolder("s2-st").toPath(), DesktopModelConfig("mock", "m", mockScript = script),
            approvalMode = ApprovalMode.APPROVE_ALL, sandboxMode = ProtocolSandboxMode.OFF,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = mapOf("HOME" to fakeHome.toString())::get).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(title = "s2")).sessionId
                    val t1 = client.runTurnAndAwait(sid, "read app")
                    assertTrue(t1.succeeded)
                    val out1 = t1.toolCalls.single { it.tool == "read_file" }.output.orEmpty()
                    assertTrue("Expected directory_instructions in first read: $out1", "directory_instructions" in out1 && "WEB_PKG_LAZY_RULE" in out1)

                    val t2 = client.runTurnAndAwait(sid, "read app again")
                    assertTrue(t2.succeeded)
                    val out2 = t2.toolCalls.single { it.tool == "read_file" }.output.orEmpty()
                    assertFalse("Must not repeat seen directory_instructions in same session: $out2", "directory_instructions" in out2)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    private fun assertOnDiskConfigUntouchedModelAndProvider(cfgFile: Path, expectedModel: String) {
        val disk = Json.parseToJsonElement(Files.readString(cfgFile)).jsonObject
        assertEquals(expectedModel, disk["model"]?.jsonPrimitive?.content)
        val providers = disk["provider"]!!.jsonObject
        assertFalse("Transient mock provider must never leak to disk: $disk", "mock" in providers)
        assertEquals("sk-real-key", providers["openai"]!!.jsonObject["options"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content)
        assertEquals("true", disk["planMode"]?.jsonPrimitive?.content)
        assertEquals("high", disk["reasoningEffort"]?.jsonPrimitive?.content)
    }

    private fun writeSkill(path: Path, name: String, desc: String, body: String = "Instructions.") {
        Files.createDirectories(path.parent)
        Files.writeString(path, "---\nname: $name\ndescription: $desc\n---\n# $name\n$body\n", StandardCharsets.UTF_8)
    }

    private fun extractSystemPrompt(requestBody: String): String =
        Json.parseToJsonElement(requestBody).jsonObject["messages"]!!.jsonArray
            .first { it.jsonObject["role"]!!.jsonPrimitive.content == "system" }
            .jsonObject["content"]!!.jsonPrimitive.content

    private fun capturingTransport(captured: MutableList<String>): HttpTransport = object : HttpTransport {
        override val supportsStreaming: Boolean = true
        override suspend fun execute(request: HttpRequest): HttpResponse {
            captured += request.body?.decodeToString().orEmpty()
            val body = """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""
            return HttpResponse(200, mapOf("Content-Type" to listOf("application/json")), body.encodeToByteArray())
        }
        override fun stream(request: HttpRequest) = flow {
            captured += request.body?.decodeToString().orEmpty()
            emit(HttpEvent.Response(200, mapOf("Content-Type" to listOf("text/event-stream"))))
            emit(HttpEvent.Data("data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\ndata: [DONE]\n\n".encodeToByteArray()))
            emit(HttpEvent.Done)
        }
    }
}
