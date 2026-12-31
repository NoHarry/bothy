package cc.noharry.bothy.tui

import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopMcpHttpConfig
import cc.noharry.bothy.desktop.protocol.DesktopMcpStdioConfig
import cc.noharry.bothy.desktop.server.DesktopLauncher
import java.nio.file.Path

sealed interface RemoteConnection {
    data object Embedded : RemoteConnection
    data class UnixSocket(val path: Path) : RemoteConnection
    data class StdioCommand(val command: List<String>) : RemoteConnection
}

sealed interface TuiCommand {
    data object Help : TuiCommand
    data object Version : TuiCommand

    data class Chat(
        val overrides: DesktopConfigOverrides,
        val resumeSessionId: String? = null,
        val connection: RemoteConnection = RemoteConnection.Embedded,
    ) : TuiCommand

    data class Serve(
        val overrides: DesktopConfigOverrides,
        val useStdio: Boolean,
        val socketPath: Path?,
    ) : TuiCommand

    data class Acp(
        val overrides: DesktopConfigOverrides,
    ) : TuiCommand

    data class RunSpec(
        val specPath: String?,
        val outputPath: String?,
    ) : TuiCommand

    data class ExecOnce(
        val prompt: String,
        val overrides: DesktopConfigOverrides,
        val resumeSessionId: String? = null,
        val jsonOutput: Boolean = false,
        val exportMetricsPath: Path? = null,
        val connection: RemoteConnection = RemoteConnection.Embedded,
    ) : TuiCommand
}

object TuiCliArgs {
    fun parse(args: Array<String>): TuiCommand {
        if (args.isEmpty()) return TuiCommand.Chat(DesktopConfigOverrides())
        return when (val first = args[0]) {
            "-h", "--help", "help" -> TuiCommand.Help
            "-v", "--version", "version" -> TuiCommand.Version
            "serve" -> parseServe(args.drop(1))
            "acp" -> parseAcp(args.drop(1))
            "run" -> parseRun(args.drop(1))
            "exec" -> parseExec(args.drop(1))
            "chat" -> parseChat(args.drop(1))
            else -> if (first.startsWith("-")) parseChat(args.toList()) else parseExec(args.toList())
        }
    }

    fun helpText(): String = """
        Bothy Desktop TUI, Decoupled App-Server & Headless Benchmark Runner (KMP agent-runtime + agent-models)

        Usage:
          bothy-tui [chat] [options]                      Start interactive terminal UI (embedded or remote server)
          bothy-tui exec "<prompt>" [options] [--json]     Run a single non-interactive turn
          bothy-tui serve [--stdio] [--socket [path]] ...  Run decoupled JSON-RPC 2.0 desktop app-server daemon
          bothy-tui acp [options]                          Run standard Agent Client Protocol (ACP v1) stdio agent server
          bothy-tui run [--spec <file>] [--output <file>]  Run headless JSON benchmark spec
          bothy-tui --help | --version

        Connection Options (Codex-style decoupled frontend):
          --connect-socket [path]   Connect to an existing bothy-desktop-server Unix domain socket
          --connect-stdio <cmd>     Spawn a decoupled server command over stdio NDJSON

        BOTHY_HOME overrides ~/.bothy for config, data and run/server.sock.
        Omit the path after --socket or --connect-socket to use that socket.

        Model & Runtime Options:
          --workspace <dir>         Workspace root (default: current directory)
          --storage <dir>           Session .flog storage dir (default: ~/.bothy/data)
          --config <file>           JSON config file (default: ~/.bothy/config.json)
          --protocol <provider>     Any agent-models provider/API (openai, anthropic, google, deepseek, mistral,
                                    groq, openrouter, azure, amazon-bedrock, google-vertex, ollama, mock, ...)
          --model <id>              Model identifier
          --effort <level>          Thinking effort: default | none | minimal | low | medium | high | xhigh | max (aliases: --reasoning, --reasoning-effort)
          --base-url <url>          Provider base URL
          --api-key-env <ENV>       Environment variable name holding the API key
          --approval <mode>         ask (default) | approve_all | deny_all
          --sandbox <mode>          auto (default) | strict | off
          --max-rounds <n>          Max model rounds per turn (default: unbounded)
          --max-tools <n>           Max tool calls per turn (default: unbounded; alias: --max-tool-calls)
          --max-wall-ms <ms>        Max turn wall-clock budget in ms (default: unbounded)
          --context-window <tokens> Explicit model context window
          --session <id>            Resume an existing session ID
          --export-metrics <file>   Write canonical metrics-export.v1.json via session/exportMetrics (exec mode)
          --mcp-http <id=url>       Attach Streamable HTTP MCP server (repeatable)
          --mcp-stdio <id=cmd...>   Attach local stdio MCP server command (repeatable)
          --no-shell                Disable desktop shell/process tools
          --no-patch                Disable desktop apply_patch tool
          --json                    Emit structured JSON summary (exec mode)
    """.trimIndent()

    private fun parseServe(rest: List<String>): TuiCommand.Serve {
        val parsed = parseCommonFlags(rest, allowPositional = false)
        require(parsed.serveStdio || parsed.serveSocket != null) { "'serve' requires --stdio or --socket [path]." }
        return TuiCommand.Serve(parsed.overrides, parsed.serveStdio, parsed.serveSocket)
    }

    private fun parseAcp(rest: List<String>): TuiCommand.Acp {
        val parsed = parseCommonFlags(rest, allowPositional = false)
        return TuiCommand.Acp(parsed.overrides)
    }

    private fun parseRun(rest: List<String>): TuiCommand.RunSpec {
        var specPath: String? = null
        var outputPath: String? = null
        var i = 0
        while (i < rest.size) {
            when (val arg = rest[i]) {
                "--spec" -> specPath = nextArg(rest, ++i, arg)
                "--output" -> outputPath = nextArg(rest, ++i, arg)
                else -> throw IllegalArgumentException("Unknown 'run' option: $arg")
            }
            i++
        }
        return TuiCommand.RunSpec(specPath = specPath, outputPath = outputPath)
    }

    private fun parseChat(rest: List<String>): TuiCommand.Chat {
        val parsed = parseCommonFlags(rest, allowPositional = false)
        return TuiCommand.Chat(parsed.overrides, parsed.sessionId, parsed.connection)
    }

    private fun parseExec(rest: List<String>): TuiCommand.ExecOnce {
        val parsed = parseCommonFlags(rest, allowPositional = true)
        val prompt = parsed.positionals.joinToString(" ").trim()
        require(prompt.isNotEmpty()) { "'exec' requires a non-empty prompt." }
        return TuiCommand.ExecOnce(prompt, parsed.overrides, parsed.sessionId, parsed.jsonOutput, parsed.exportMetricsPath, parsed.connection)
    }

    private class ParsedFlags(
        val overrides: DesktopConfigOverrides,
        val sessionId: String?,
        val jsonOutput: Boolean,
        val exportMetricsPath: Path?,
        val connection: RemoteConnection,
        val serveStdio: Boolean,
        val serveSocket: Path?,
        val positionals: List<String>,
    )

    private fun parseCommonFlags(rest: List<String>, allowPositional: Boolean): ParsedFlags {
        val acc = FlagAccumulator()
        var i = 0
        while (i < rest.size) {
            val arg = rest[i]
            val consumed = acc.consumeFlag(arg, rest, i)
            when {
                consumed > 0 -> i += consumed
                allowPositional && !arg.startsWith("-") -> { acc.positionals += arg; i++ }
                else -> throw IllegalArgumentException("Unknown option: $arg")
            }
        }
        val flags = acc.build()
        if (flags.connection != RemoteConnection.Embedded) {
            val allowedRemote = flags.overrides.copy(
                approvalPolicy = null,
                maxModelRounds = null,
                maxToolCallsPerTurn = null,
                maxWallClockMillis = null,
                reasoningEffort = null,
            )
            require(allowedRemote == DesktopConfigOverrides() && flags.serveSocket == null && !flags.serveStdio) {
                "Remote connections cannot override daemon workspace, storage, model or tool configuration."
            }
        }
        return flags
    }

    private class FlagAccumulator {
        var workspaceDir: Path? = null
        var storageDir: Path? = null
        var configFile: Path? = null
        var protocol: String? = null
        var model: String? = null
        var reasoningEffort: String? = null
        var baseUrl: String? = null
        var apiKeyEnv: String? = null
        var approvalPolicy: String? = null
        var sandboxMode: String? = null
        var maxModelRounds: Int? = null
        var maxToolCalls: Int? = null
        var maxWallMs: Long? = null
        var contextWindow: Long? = null
        var enableShell: Boolean? = null
        var enablePatch: Boolean? = null
        var sessionId: String? = null
        var jsonOutput: Boolean = false
        var exportMetricsPath: Path? = null
        var connectSocket: Path? = null
        var connectStdio: List<String>? = null
        var serveStdio: Boolean = false
        var serveSocket: Path? = null
        val mcpHttp = mutableListOf<DesktopMcpHttpConfig>()
        val mcpStdio = mutableListOf<DesktopMcpStdioConfig>()
        val positionals = mutableListOf<String>()

        fun consumeFlag(arg: String, rest: List<String>, i: Int): Int = when (arg) {
            "--workspace" -> { workspaceDir = Path.of(nextArg(rest, i + 1, arg)); 2 }
            "--storage" -> { storageDir = Path.of(nextArg(rest, i + 1, arg)); 2 }
            "--config" -> { configFile = Path.of(nextArg(rest, i + 1, arg)); 2 }
            "--protocol" -> { protocol = nextArg(rest, i + 1, arg); 2 }
            "--model" -> { model = nextArg(rest, i + 1, arg); 2 }
            "--reasoning", "--effort", "--reasoning-effort" -> { reasoningEffort = nextArg(rest, i + 1, arg); 2 }
            "--base-url" -> { baseUrl = nextArg(rest, i + 1, arg); 2 }
            "--api-key-env" -> { apiKeyEnv = nextArg(rest, i + 1, arg); 2 }
            "--approval" -> { approvalPolicy = nextArg(rest, i + 1, arg); 2 }
            "--sandbox" -> { sandboxMode = nextArg(rest, i + 1, arg); 2 }
            "--max-rounds" -> { maxModelRounds = nextArg(rest, i + 1, arg).toInt(); 2 }
            "--max-tools", "--max-tool-calls" -> { maxToolCalls = nextArg(rest, i + 1, arg).toInt(); 2 }
            "--max-wall-ms" -> { maxWallMs = nextArg(rest, i + 1, arg).toLong(); 2 }
            "--context-window" -> { contextWindow = nextArg(rest, i + 1, arg).toLong(); 2 }
            "--session" -> { sessionId = nextArg(rest, i + 1, arg); 2 }
            "--export-metrics" -> { exportMetricsPath = Path.of(nextArg(rest, i + 1, arg)); 2 }
            "--mcp-http" -> { mcpHttp += parseHttpEntry(nextArg(rest, i + 1, arg)); 2 }
            "--mcp-stdio" -> { mcpStdio += parseStdioEntry(nextArg(rest, i + 1, arg)); 2 }
            "--connect-socket" -> socketArg(rest, i) { connectSocket = it }
            "--connect-stdio" -> { connectStdio = parseCommandLine(nextArg(rest, i + 1, arg), arg); 2 }
            "--stdio" -> { serveStdio = true; 1 }
            "--socket" -> socketArg(rest, i) { serveSocket = it }
            "--no-shell" -> { enableShell = false; 1 }
            "--no-patch" -> { enablePatch = false; 1 }
            "--json" -> { jsonOutput = true; 1 }
            else -> 0
        }

        fun build(): ParsedFlags {
            require(connectSocket == null || connectStdio == null) { "Specify at most one of --connect-socket or --connect-stdio." }
            val conn = when {
                connectSocket != null -> RemoteConnection.UnixSocket(connectSocket!!)
                connectStdio != null -> RemoteConnection.StdioCommand(connectStdio!!)
                else -> RemoteConnection.Embedded
            }
            return ParsedFlags(
                overrides = DesktopConfigOverrides(
                    workspaceDir = workspaceDir, storageDir = storageDir, protocol = protocol, model = model,
                    baseUrl = baseUrl, apiKeyEnv = apiKeyEnv, approvalPolicy = approvalPolicy,
                    maxModelRounds = maxModelRounds, maxToolCallsPerTurn = maxToolCalls,
                    maxWallClockMillis = maxWallMs, contextWindowTokens = contextWindow,
                    enableShellTools = enableShell, enablePatchTool = enablePatch,
                    mcpHttpServers = mcpHttp.toList(), mcpStdioServers = mcpStdio.toList(),
                    configFile = configFile, reasoningEffort = reasoningEffort, sandboxMode = sandboxMode,
                ),
                sessionId = sessionId, jsonOutput = jsonOutput, exportMetricsPath = exportMetricsPath,
                connection = conn, serveStdio = serveStdio, serveSocket = serveSocket, positionals = positionals.toList(),
            )
        }
    }

    private fun socketArg(args: List<String>, index: Int, set: (Path) -> Unit): Int {
        val path = args.getOrNull(index + 1)?.takeUnless { it.startsWith("--") }
        set(path?.let { Path.of(it) } ?: DesktopLauncher.defaultSocket())
        return if (path == null) 1 else 2
    }

    private fun parseHttpEntry(raw: String): DesktopMcpHttpConfig {
        val idx = raw.indexOf('=')
        require(idx > 0 && idx < raw.lastIndex) { "--mcp-http expects '<id>=<url>', got: $raw" }
        return DesktopMcpHttpConfig(id = raw.substring(0, idx).trim(), url = raw.substring(idx + 1).trim())
    }

    private fun parseStdioEntry(raw: String): DesktopMcpStdioConfig {
        val idx = raw.indexOf('=')
        require(idx > 0 && idx < raw.lastIndex) { "--mcp-stdio expects '<id>=<command args...>', got: $raw" }
        return DesktopMcpStdioConfig(id = raw.substring(0, idx).trim(), command = parseCommandLine(raw.substring(idx + 1), "--mcp-stdio"))
    }

    private fun parseCommandLine(raw: String, flag: String): List<String> =
        raw.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.also { require(it.isNotEmpty()) { "$flag command must not be blank." } }

    private fun nextArg(rest: List<String>, index: Int, flag: String): String =
        rest.getOrNull(index) ?: throw IllegalArgumentException("Option $flag requires a value.")
}
