@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Fail-closed Plan Mode policy: blocks workspace edits and mutating shell commands while Plan Mode
 * is active, permitting read-only exploration so the model can produce a plan for user approval.
 */
internal object DesktopPlanMode {
    const val ERROR_CODE = "PLAN_MODE_READ_ONLY"

    private val BLOCKED_TOOLS = setOf(
        "write_file", "edit_file", "apply_patch", "patch_file", "delete_file",
        "create_file", "move_file", "rename_file", "replace_in_file", "write_stdin",
    )

    private val SHELL_TOOLS = setOf("exec_command", "run_command", "shell", "bash")

    private val SAFE_READ_ONLY_CMDS = setOf(
        "ls", "ll", "pwd", "cat", "head", "tail", "wc", "grep", "egrep", "fgrep", "rg", "ag", "fd",
        "tree", "stat", "file", "which", "whereis", "uname", "whoami", "id", "env", "printenv",
        "echo", "printf", "date", "du", "df", "realpath", "readlink", "dirname", "basename",
        "sort", "uniq", "cut", "tr", "diff", "cmp", "comm", "jq", "yq", "ps", "pgrep", "test", "[",
        "true", "false",
    )

    private val SAFE_GIT_SUBCOMMANDS = setOf(
        "status", "diff", "log", "show", "rev-parse", "ls-files", "ls-tree", "grep",
        "describe", "blame", "shortlog", "rev-list", "cat-file", "merge-base", "name-rev",
    )

    private val UNSAFE_FIND_FLAGS = setOf(
        "-exec", "-execdir", "-ok", "-okdir", "-delete", "-fprint", "-fprint0", "-fprintf", "-fls",
    )

    private val ENV_ASSIGN_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*$")

    fun instructions(): String =
        "Plan Mode is ACTIVE (read-only). Explore with read-only file and search tools and produce a clear structured plan for user approval before executing edits. File edits and shell commands are disabled until Plan Mode is turned off."

    fun rejectionMessage(toolName: String): String =
        "Plan Mode is active: '$toolName' is blocked in read-only mode. Explore read-only and produce a clear structured plan for user approval before executing edits."

    fun isBlockedTool(toolName: String): Boolean =
        toolName.substringAfterLast("__").lowercase() in BLOCKED_TOOLS

    fun isShellTool(toolName: String): Boolean =
        toolName.substringAfterLast("__").lowercase() in SHELL_TOOLS

    fun isReadOnlyShellCommand(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return false
        val segments = splitSafeSegments(trimmed) ?: return false
        return segments.isNotEmpty() && segments.all(::isReadOnlySegment)
    }

    private fun isReadOnlySegment(segment: String): Boolean {
        val tokens = tokenizeWords(segment) ?: return false
        val firstIdx = tokens.indexOfFirst { !ENV_ASSIGN_REGEX.matches(it) }
        if (firstIdx < 0) return false
        val cmd = tokens[firstIdx].substringAfterLast('/').lowercase()
        val args = tokens.subList(firstIdx + 1, tokens.size)
        return when (cmd) {
            in SAFE_READ_ONLY_CMDS -> true
            "find" -> args.none { it.lowercase() in UNSAFE_FIND_FLAGS }
            "git" -> isSafeGitCommand(args)
            else -> false
        }
    }

    private fun isSafeGitCommand(args: List<String>): Boolean {
        var idx = 0
        while (idx < args.size) {
            val tok = args[idx]
            if (tok == "-C" || tok == "--git-dir" || tok == "--work-tree") {
                idx += 2
                continue
            }
            if (tok == "--no-pager" || tok == "--paginate" || tok == "-p" || tok == "-P") {
                idx += 1
                continue
            }
            if (tok.startsWith("-")) return false
            val sub = tok.lowercase()
            val rest = args.subList(idx + 1, args.size)
            return when (sub) {
                in SAFE_GIT_SUBCOMMANDS -> true
                "branch" -> rest.none { it in setOf("-d", "-D", "-m", "-M", "-c", "-C", "--delete", "--move", "--copy") } &&
                    rest.all { it.startsWith("-") }
                "tag" -> rest.isEmpty() || (rest.all { it in setOf("-l", "--list", "-n") })
                "remote" -> rest.isEmpty() || rest == listOf("-v") || rest == listOf("--verbose")
                else -> false
            }
        }
        return false
    }

    private fun splitSafeSegments(cmd: String): List<String>? {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char = '\u0000'
        var i = 0
        while (i < cmd.length) {
            val ch = cmd[i]
            if (quote == '\'') {
                if (ch == '\'') quote = '\u0000'
                cur.append(ch); i++; continue
            }
            if (quote == '"') {
                if (ch == '\\' && i + 1 < cmd.length) { cur.append(ch).append(cmd[i + 1]); i += 2; continue }
                if (ch == '`' || (ch == '$' && i + 1 < cmd.length && cmd[i + 1] == '(')) return null
                if (ch == '"') quote = '\u0000'
                cur.append(ch); i++; continue
            }
            when {
                ch == '\\' && i + 1 < cmd.length -> { cur.append(ch).append(cmd[i + 1]); i += 2 }
                ch == '\'' || ch == '"' -> { quote = ch; cur.append(ch); i++ }
                ch in setOf('>', '`', '(', ')', '{', '}', '\n', '\r') -> return null
                ch == '<' && i + 1 < cmd.length && cmd[i + 1] == '(' -> return null
                ch == '$' && i + 1 < cmd.length && cmd[i + 1] == '(' -> return null
                ch == ';' -> { flushSegment(cur, out) ?: return null; i++ }
                ch == '&' && i + 1 < cmd.length && cmd[i + 1] == '&' -> { flushSegment(cur, out) ?: return null; i += 2 }
                ch == '&' -> return null
                ch == '|' && i + 1 < cmd.length && cmd[i + 1] == '|' -> { flushSegment(cur, out) ?: return null; i += 2 }
                ch == '|' -> { flushSegment(cur, out) ?: return null; i++ }
                else -> { cur.append(ch); i++ }
            }
        }
        if (quote != '\u0000') return null
        flushSegment(cur, out) ?: return null
        return out
    }

    private fun flushSegment(cur: StringBuilder, out: MutableList<String>): Unit? {
        val text = cur.toString().trim()
        if (text.isEmpty()) return null
        out += text
        cur.setLength(0)
        return Unit
    }

    private fun tokenizeWords(segment: String): List<String>? {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char = '\u0000'
        var i = 0
        while (i < segment.length) {
            val ch = segment[i]
            when {
                quote == '\'' -> { if (ch == '\'') quote = '\u0000' else cur.append(ch); i++ }
                quote == '"' -> {
                    if (ch == '\\' && i + 1 < segment.length) { cur.append(segment[i + 1]); i += 2 }
                    else if (ch == '"') { quote = '\u0000'; i++ }
                    else { cur.append(ch); i++ }
                }
                ch == '\\' && i + 1 < segment.length -> { cur.append(segment[i + 1]); i += 2 }
                ch == '\'' || ch == '"' -> { quote = ch; i++ }
                ch.isWhitespace() -> { if (cur.isNotEmpty()) { out += cur.toString(); cur.setLength(0) }; i++ }
                else -> { cur.append(ch); i++ }
            }
        }
        if (quote != '\u0000') return null
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }
}

/** Wraps a [ToolProvider] to enforce read-only workspace policy whenever Plan Mode is active. */
internal class PlanModeEnforcingToolProvider(
    private val delegate: ToolProvider,
    private val isPlanModeActive: () -> Boolean,
) : ToolProvider by delegate {
    override val providerConcurrency: ProviderConcurrencyDeclaration get() = delegate.providerConcurrency

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (!isPlanModeActive()) return delegate.callTool(toolName, argumentsJson, context)
        if (DesktopPlanMode.isBlockedTool(toolName)) return reject(toolName)
        if (DesktopPlanMode.isShellTool(toolName)) {
            val cmd = extractCommand(argumentsJson)
            if (cmd == null || !DesktopPlanMode.isReadOnlyShellCommand(cmd)) return reject(toolName)
        }
        return delegate.callTool(toolName, argumentsJson, context)
    }

    private fun extractCommand(argumentsJson: String): String? {
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull() ?: return null
        return (obj["command"] as? JsonPrimitive)?.contentOrNull
    }

    private fun reject(toolName: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", DesktopPlanMode.ERROR_CODE)
            put("message", DesktopPlanMode.rejectionMessage(toolName))
        }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )
}
