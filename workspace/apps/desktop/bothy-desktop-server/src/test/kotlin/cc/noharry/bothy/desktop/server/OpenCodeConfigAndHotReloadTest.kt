@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSetModelParams
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeConfigAndHotReloadTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun loadsOpenCodeProviderModelOptionsEnvLimitsAndMcp() {
        val home = temp.newFolder("home").toPath()
        val bothyHome = Files.createDirectories(home.resolve(".bothy"))
        Files.writeString(
            bothyHome.resolve("config.json"),
            """
            {
              "model": "my-relay/qwen4",
              "approvalPolicy": "remember",
              "stream": false,
              "provider": {
                "my-relay": {
                  "name": "Custom Relay",
                  "npm": "@ai-sdk/openai-compatible",
                  "options": {
                    "baseURL": "https://relay.example.invalid/v1",
                    "apiKey": "{env:MY_RELAY_SECRET}",
                    "headers": {
                      "X-Tenant": "team-a",
                      "X-Relay-Token": "{env:RELAY_HDR_TOKEN}"
                    }
                  },
                  "models": {
                    "qwen4": { "name": "Qwen 4 256K", "limit": { "context": 262144, "output": 8192 } }
                  }
                }
              },
              "mcp": {
                "docs": { "type": "remote", "url": "https://mcp.example.invalid/mcp", "headers": { "Authorization": "Bearer {env:MCP_TOK}" } },
                "disabled-srv": { "type": "remote", "url": "https://disabled.example.invalid/mcp", "enabled": false },
                "fs-local": { "type": "local", "command": ["echo", "ok"], "environment": { "MODE": "safe" } }
              }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val env = mapOf("MY_RELAY_SECRET" to "sk-relay-999", "RELAY_HDR_TOKEN" to "hdr-tok-888", "MCP_TOK" to "mcp-tok-777")
        val loaded = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = temp.newFolder("ws").toPath()),
            envLookup = env::get, defaultHomeDir = home,
        )
        assertEquals("my-relay", loaded.model.protocol)
        assertEquals("qwen4", loaded.model.model)
        assertEquals("openai-completions", loaded.model.api)
        assertEquals("https://relay.example.invalid/v1", loaded.model.baseUrl)
        assertEquals("{env:MY_RELAY_SECRET}", loaded.model.explicitApiKey)
        assertEquals(mapOf("X-Tenant" to "team-a", "X-Relay-Token" to "{env:RELAY_HDR_TOKEN}"), loaded.model.headers)
        assertEquals(false, loaded.model.stream)
        assertEquals(8192, loaded.model.maxOutputTokens)
        assertEquals(262144L, loaded.budget.contextWindowTokens)
        assertEquals(ApprovalMode.ASK, loaded.approvalMode)
        assertEquals(listOf("docs"), loaded.mcpHttpServers.map { it.id })
        assertEquals("Bearer mcp-tok-777", loaded.mcpHttpServers.single().headers["Authorization"])
        assertEquals(listOf("fs-local"), loaded.mcpStdioServers.map { it.id })
    }

    @Test
    fun loadsOllamaCloudDeepSeekHarborMcpServersAndUtf8Bom() {
        val home = temp.newFolder("home2").toPath()
        val bothyHome = Files.createDirectories(home.resolve(".bothy"))
        val rawJson = """
            {
              "model": "ollama/deepseek-v4.1-flash",
              "provider": {
                "ollama": { "options": { "baseURL": "https://ollama.com/v1", "apiKey": "ollama-cloud-secret-123" } },
                "ollama_anthropic": { "api": "anthropic-messages", "options": { "baseURL": "https://ollama.com/v1", "apiKey": "ollama-anth-456" } },
                "deepseek": { "options": { "baseURL": "https://api.deepseek.com/v1", "apiKey": "{env:DEEPSEEK_API_KEY}" } }
              },
              "mcpServers": {
                "harbor-http": { "url": "http://127.0.0.1:9001/mcp", "headers": { "X-Key": "hv1" } },
                "harbor-stdio": { "command": "python3", "args": ["-c", "print(1)"] }
              }
            }
        """.trimIndent()
        Files.write(bothyHome.resolve("config.json"), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + rawJson.toByteArray(StandardCharsets.UTF_8))

        val loaded = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = temp.newFolder("ws2").toPath()),
            envLookup = mapOf("DEEPSEEK_API_KEY" to "ds-live-key")::get, defaultHomeDir = home,
        )
        assertEquals("ollama", loaded.model.protocol)
        assertEquals("https://ollama.com/v1", loaded.model.baseUrl)
        assertEquals("ollama-cloud-secret-123", loaded.model.explicitApiKey)
        assertEquals(listOf("harbor-http"), loaded.mcpHttpServers.map { it.id })
        assertEquals(listOf("harbor-stdio"), loaded.mcpStdioServers.map { it.id })
        assertEquals(listOf("python3", "-c", "print(1)"), loaded.mcpStdioServers.single().command)

        val ds = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = temp.newFolder("ws-ds").toPath(), model = "deepseek/deepseek-chat"),
            envLookup = mapOf("DEEPSEEK_API_KEY" to "ds-live-key")::get, defaultHomeDir = home,
        )
        assertEquals("deepseek", ds.model.protocol)
        assertEquals("deepseek-chat", ds.model.model)
        assertEquals("https://api.deepseek.com/v1", ds.model.baseUrl)
        assertEquals("{env:DEEPSEEK_API_KEY}", ds.model.explicitApiKey)
    }

    @Test(timeout = 15000)
    fun hotReloadAndConnectPreserveExistingMcpAndEnvPlaceholders() = runBlocking {
        val home = temp.newFolder("home-reload").toPath()
        val bothyHome = Files.createDirectories(home.resolve(".bothy"))
        val cfgFile = bothyHome.resolve("config.json")
        Files.writeString(
            cfgFile,
            """
            {
              "model": "deepseek/deepseek-chat",
              "provider": {
                "deepseek": { "api": "openai-completions", "options": { "baseURL": "https://api.deepseek.com/v1", "apiKey": "{env:DEEPSEEK_API_KEY}" } }
              },
              "mcp": {
                "keep-me": { "type": "remote", "url": "https://keep.example.invalid/mcp" }
              }
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )
        val env = mapOf("BOTHY_HOME" to bothyHome.toString(), "DEEPSEEK_API_KEY" to "ds-secret-1")
        val ws = temp.newFolder("ws-reload").toPath()
        val store = temp.newFolder("st-reload").toPath()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.openFromOverrides(
                DesktopConfigOverrides(workspaceDir = ws, storageDir = store, configFile = cfgFile),
                envLookup = env::get,
            ).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val before = client.getConfig()
                    assertEquals("deepseek", before.providerId)
                    assertEquals("deepseek-chat", before.model)

                    val switched = client.setModel(ConfigSetModelParams(providerId = "deepseek", model = "deepseek-reasoner"))
                    assertEquals("deepseek-reasoner", switched.model)

                    val connected = client.connectModel(
                        ConfigConnectParams(
                            providerId = "custom-gw", baseUrl = "https://gw.example.invalid/v1",
                            wire = "openai-completions", model = "gw-model", apiKey = "gw-secret-key", setActive = true,
                        ),
                    )
                    assertEquals("custom-gw", connected.providerId)
                    assertEquals("gw-model", connected.model)

                    // Persisted config.json must still preserve untouched `mcp` AND `{env:DEEPSEEK_API_KEY}`!
                    val persisted = Json.parseToJsonElement(Files.readString(cfgFile)).jsonObject
                    assertTrue("mcp must survive config/connect", "mcp" in persisted)
                    assertTrue("keep-me" in persisted["mcp"]!!.jsonObject)
                    val dsKey = persisted["provider"]!!.jsonObject["deepseek"]!!.jsonObject["options"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content
                    assertEquals("{env:DEEPSEEK_API_KEY}", dsKey)

                    // Direct host.reloadConfig() must initialize, reload external disk edits, and close cleanly without NOT_INITIALIZED.
                    Files.writeString(
                        cfgFile,
                        """{"model":"deepseek/deepseek-chat","provider":{"deepseek":{"api":"openai-completions","options":{"baseURL":"https://api.deepseek.com/v1","apiKey":"{env:DEEPSEEK_API_KEY}"}}}}""",
                        StandardCharsets.UTF_8,
                    )
                    host.reloadConfig()
                    val reloaded = client.getConfig()
                    assertEquals("deepseek", reloaded.providerId)
                    assertEquals("deepseek-chat", reloaded.model)
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test
    fun agentsLoaderLayersGlobalAndWorkspaceAgentsMd() {
        val home = temp.newFolder("home-agents").toPath()
        val cfgFile = home.resolve("config.json")
        val ws = temp.newFolder("ws-agents").toPath()
        Files.writeString(home.resolve("AGENTS.md"), "Global rule: be concise.")
        Files.writeString(ws.resolve("AGENTS.md"), "Workspace rule: run ./gradlew test.")
        val resolved = DesktopAgentsLoader.resolve(cfgFile, ws, explicitSystemPrompt = null)
        assertTrue(resolved.globalAgentsExists)
        assertTrue("Global rule: be concise." in resolved.instructionsText)
        assertTrue("Workspace rule: run ./gradlew test." in resolved.instructionsText)
        assertTrue("for code edits, run targeted checks/tests when appropriate" in resolved.instructionsText)
        assertTrue("for simple file operations, confirming the state directly is sufficient" in resolved.instructionsText)
        assertEquals("Workspace rule: run ./gradlew test.", resolved.vfsFallbackAgentsMd)
    }

    @Test
    fun strictVerificationDefaultsOffInteractiveOnHeadlessAndSupportsConfigOrEnvOptIn() = runBlocking {
        val home = temp.newFolder("home-sv").toPath()
        val bothyHome = Files.createDirectories(home.resolve(".bothy"))
        val ws = temp.newFolder("ws-sv").toPath()
        val defaultCfg = DesktopConfigLoader.load(DesktopConfigOverrides(workspaceDir = ws), envLookup = { null }, defaultHomeDir = home)
        assertFalse(defaultCfg.headless)
        assertNull(defaultCfg.strictVerification)
        assertFalse(defaultCfg.effectiveStrictVerification)

        Files.writeString(bothyHome.resolve("config.json"), """{"strictVerification":true}""", StandardCharsets.UTF_8)
        val fileOptIn = DesktopConfigLoader.load(DesktopConfigOverrides(workspaceDir = ws), envLookup = { null }, defaultHomeDir = home)
        assertEquals(true, fileOptIn.strictVerification)
        assertTrue(fileOptIn.effectiveStrictVerification)
        DesktopProfileHost.open(fileOptIn.copy(storageDir = temp.newFolder("st-sv").toPath()), envLookup = mapOf("BOTHY_HOME" to bothyHome.toString())::get).use {
            assertTrue("Explicit strictVerification=true must enable CodingVerificationHook on interactive host", it.kitPlugin.codingVerificationEnabled)
        }

        val envOverrideOff = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = ws), envLookup = mapOf("BOTHY_STRICT_VERIFICATION" to "false")::get, defaultHomeDir = home,
        )
        assertEquals(false, envOverrideOff.strictVerification)
        assertFalse(envOverrideOff.effectiveStrictVerification)

        val envOptIn = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = ws, configFile = home.resolve("absent.json")),
            envLookup = mapOf("BOTHY_STRICT_VERIFICATION" to "1")::get, defaultHomeDir = home,
        )
        assertEquals(true, envOptIn.strictVerification)
        assertTrue(envOptIn.effectiveStrictVerification)

        val specOn = DesktopSpecRunner.parseSpec("""{"storageDir":"${home.resolve("st-on")}","turns":["hi"]}""").hostConfig
        assertTrue(specOn.headless)
        assertTrue(specOn.effectiveStrictVerification)
        val specOff = DesktopSpecRunner.parseSpec("""{"storageDir":"${home.resolve("st-off")}","strictVerification":false,"turns":["hi"]}""").hostConfig
        assertTrue(specOff.headless)
        assertFalse(specOff.effectiveStrictVerification)
    }
}
