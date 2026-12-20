package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.server.DesktopLauncher
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.ArrayDeque
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TuiConfigCommandsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class ScriptedConsole(
        inputs: List<String>,
        private val secretInputs: List<String> = emptyList(),
    ) : TuiConsole {
        private val queue = ArrayDeque(inputs)
        private val secretQueue = ArrayDeque(secretInputs)
        val output = StringBuilder()
        var secretPromptsRead = 0

        override val ansiEnabled: Boolean = false
        override val isInteractiveTty: Boolean = true
        override fun printRaw(text: String) { output.append(text) }
        override fun printlnRaw(text: String) { output.append(text).append('\n') }
        override fun printlnStyled(text: String) { output.append(text).append('\n') }
        override fun writeMachineOutput(text: String) { output.append(text).append('\n') }
        override fun readInputLine(prompt: String): ConsoleReadResult =
            if (queue.isEmpty()) ConsoleReadResult.Eof else ConsoleReadResult.Line(queue.removeFirst())
        override fun readSecretLine(prompt: String): ConsoleReadResult {
            secretPromptsRead++
            return if (secretQueue.isEmpty()) ConsoleReadResult.Line("") else ConsoleReadResult.Line(secretQueue.removeFirst())
        }
        override fun setInterruptHandler(handler: () -> Unit) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    @Test(timeout = 15000)
    fun opensWithoutKeyThenConfiguresViaConnectModelsAndConfigCommands() = runBlocking {
        val bothyHome = temp.newFolder("bothy-home").toPath()
        val configFile = bothyHome.resolve("config.json")
        val authJsonFile = bothyHome.resolve("auth.json")
        val authEnvFile = bothyHome.resolve("auth.env")
        val ws = temp.newFolder("ws").toPath()
        Files.writeString(configFile, """{"model":"deepseek/deepseek-chat"}""", StandardCharsets.UTF_8)

        val console = ScriptedConsole(
            inputs = listOf(
                "/status",
                "/config",
                "/connect my-gw",
                "chat_completions",
                "https://gw.example.invalid/v1",
                "qwen4",
                "/config",
                "/model mock/test-model",
                "hello bothy",
                "/config set approval deny_all",
                "/",
                "/help",
                "/clear",
                "/exit",
            ),
            secretInputs = listOf("sk-super-secret-xyz"),
        )

        val overrides = DesktopConfigOverrides(
            workspaceDir = ws,
            storageDir = bothyHome.resolve("data"),
            configFile = configFile,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            DesktopLauncher.open(overrides, allowUnconfiguredModel = true).use { launcher ->
                val session = TuiClientSession(
                    initialClient = launcher.openInProcessClient(scope),
                    reconnectClient = { launcher.openInProcessClient(scope) },
                )
                try {
                    val rc = InteractiveTuiApp(session, console, endpointLabel = "in-process").runLoop()
                    assertEquals(0, rc)
                } finally { session.client.close() }
            }
        } finally { scope.cancel() }

        val text = console.output.toString()
        assertEquals(1, console.secretPromptsRead)
        assertTrue("Banner should indicate setup required:\n$text", "setup required" in text || "NOT READY" in text)
        assertTrue("Should connect my-gw/qwen4:\n$text", "Active model: my-gw/qwen4" in text)
        assertTrue("Should switch to mock/test-model:\n$text", "Active model: mock/test-model" in text)
        assertTrue("Mock turn should complete after switch:\n$text", "COMPLETED" in text)
        assertFalse("Raw secret must never be printed to terminal output:\n$text", "sk-super-secret-xyz" in text)
        assertFalse("No separate auth.json should be created", Files.exists(authJsonFile))
        assertFalse("No separate auth.env should be created", Files.exists(authEnvFile))
        assertTrue("my-gw" in Files.readString(configFile))
        assertTrue("DENY_ALL" in Files.readString(configFile))
        assertTrue("Command Palette" in text)
        assertTrue("Setup & Models" in text)
    }

    @Test
    fun themeBoxesAlignWideCharactersAndMarkdownRendersCodeBlocks() {
        val theme = TuiTheme(ansi = true)
        val lines = theme.box(
            title = "Bothy 测试",
            lines = listOf(theme.accentBold("模型") + "  deepseek/deepseek-chat", theme.ok("● ready")),
            width = 64,
        )
        assertEquals(listOf(64), lines.map { TuiTheme.visibleWidth(it) }.distinct())

        val md = TuiMarkdown(theme).renderBlock("# Title\n- item with `code` and **bold**\n```kt\nval x = 1\n```")
        val plain = TuiTheme.stripAnsi(md)
        assertTrue("Title" in plain)
        assertTrue("• item with code and bold" in plain)
        assertTrue("╭─ kt" in plain)
        assertTrue("│ val x = 1" in plain)

        assertEquals("420", formatReasoningUsage(UsageDto(reasoningTokens = 420)))
        assertEquals("0", formatReasoningUsage(UsageDto(reasoningTokens = 0)))
    }

    @Test(timeout = 15000)
    fun fullScreenConnectPersistsKeyAndAutoFetchesLiveModelsBeforePrompt() = runBlocking {
        val http = startAuthModelsServer("sk-live-fetch-key", listOf("live-model-a", "live-model-b"))
        val bothyHome = temp.newFolder("bothy-home-fetch").toPath()
        val configFile = bothyHome.resolve("config.json")
        Files.writeString(configFile, """{"model":"deepseek/deepseek-chat"}""", StandardCharsets.UTF_8)
        val overrides = DesktopConfigOverrides(
            workspaceDir = temp.newFolder("ws-fetch").toPath(),
            storageDir = bothyHome.resolve("data"),
            configFile = configFile,
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            DesktopLauncher.open(overrides, allowUnconfiguredModel = true).use { launcher ->
                val session = TuiClientSession(launcher.openInProcessClient(scope), reconnectClient = { launcher.openInProcessClient(scope) })
                try {
                    session.initialize()
                    val model = FullScreenTuiModel(TuiTheme(ansi = false), TuiRedactor(emptySet()), endpointLabel = "in-process")
                    val flows = FullScreenTuiFlows(session, model, scope, postUi = { it() })
                    flows.openConnectFlow("my-relay")
                    waitForModal<FullScreenModal.Picker>(model).onConfirm("chat_completions")
                    (model.modal as FullScreenModal.TextPrompt).onConfirm("http://127.0.0.1:${http.address.port}")
                    (model.modal as FullScreenModal.TextPrompt).onConfirm("sk-live-fetch-key")
                    val picker = waitForModal<FullScreenModal.Picker>(model)
                    assertEquals(listOf("live-model-a", "live-model-b"), picker.items.map { it.value })
                } finally { session.client.close() }
            }
        } finally {
            scope.cancel()
            http.stop(0)
        }
    }

    private fun startAuthModelsServer(expectedKey: String, models: List<String>): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val payload = """{"data":[${models.joinToString(",") { """{"id":"$it"}""" }}]}"""
        server.createContext("/") { ex ->
            ex.requestBody.use { it.readAllBytes() }
            val ok = ex.requestURI.path == "/v1/models" && ex.requestHeaders.getFirst("Authorization") == "Bearer $expectedKey"
            val code = when {
                ex.requestURI.path != "/v1/models" -> 404
                ok -> 200
                else -> 401
            }
            val bytes = (if (ok) payload else """{"error":"$code"}""").toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        return server.apply { start() }
    }

    private suspend inline fun <reified T : FullScreenModal> waitForModal(model: FullScreenTuiModel): T {
        repeat(100) {
            (model.modal as? T)?.let { return it }
            delay(25)
        }
        throw AssertionError("Expected modal ${T::class.simpleName}, got ${model.modal}")
    }
}
