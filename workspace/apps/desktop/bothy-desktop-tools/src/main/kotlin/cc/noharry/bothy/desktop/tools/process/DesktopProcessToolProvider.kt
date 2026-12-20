@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.process

import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ToolAnnotations
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Host-owned desktop execution [ToolProvider] exposing session-isolated shell execution and interactive
 * background process session tools (`exec_command`, `write_stdin`, `poll_process`, `kill_process`, `list_processes`).
 */
class DesktopProcessToolProvider(
    private val manager: DesktopProcessManager,
    override val providerId: String = PROVIDER_ID,
    override val displayName: String = "Desktop Shell & Processes",
) : ToolProvider, ToolPrefetchProvider, ToolCatalogCacheIdentity, AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }

    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.threadSafe(4)

    override val catalogCacheIdentity: String = "bothy-desktop-exec-v6"
    override val remotePrefetchEnabled: Boolean get() = false

    override fun localToolNames(request: ToolPrefetchRequest): List<String> =
        listOf(TOOL_EXEC, TOOL_WRITE_STDIN, TOOL_POLL, TOOL_KILL, TOOL_LIST)

    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> = emptyList()

    override suspend fun listTools(): List<ToolDescriptor> = DESCRIPTORS

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult {
        val args = parseArgs(argumentsJson)
            ?: return domainRejected(
                code = ProcessErrorCodes.INVALID_ARGUMENT,
                message = "Invalid JSON object arguments.",
            )
        val owner = context.sessionId
        return try {
            when (toolName) {
                TOOL_EXEC -> handleExec(owner, args)
                TOOL_WRITE_STDIN -> handleWriteStdin(owner, args)
                TOOL_POLL -> handlePoll(owner, args)
                TOOL_KILL -> handleKill(owner, args)
                TOOL_LIST -> handleList(owner)
                else -> domainRejected(
                    code = ProcessErrorCodes.INVALID_ARGUMENT,
                    message = "Unknown desktop process tool '$toolName'.",
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (badPath: WorkspacePathException) {
            domainRejected(code = badPath.code, message = badPath.message, hint = badPath.hint)
        } catch (badInput: ProcessValidationException) {
            domainRejected(code = badInput.code, message = badInput.message, hint = badInput.hint)
        } catch (badInput: IllegalArgumentException) {
            domainRejected(code = ProcessErrorCodes.INVALID_ARGUMENT, message = badInput.message ?: "Invalid argument.")
        } catch (spawnFailed: ProcessSpawnException) {
            if (spawnFailed.processStarted) {
                indeterminate(
                    code = ProcessErrorCodes.PROCESS_SPAWN_FAILED,
                    message = spawnFailed.message ?: "Process launch started but initialization failed; side effects may have occurred.",
                )
            } else {
                unavailable(
                    code = ProcessErrorCodes.PROCESS_SPAWN_FAILED,
                    message = spawnFailed.message ?: "Failed to launch process.",
                    commit = RuntimeCommitStatus.NOT_COMMITTED,
                )
            }
        } catch (obsFailed: ProcessObservationException) {
            indeterminate(
                code = ProcessErrorCodes.PROCESS_OBSERVATION_FAILED,
                message = obsFailed.message ?: "Mutation completed but output observation failed.",
            )
        } catch (error: Exception) {
            unavailable(
                code = ProcessErrorCodes.PROCESS_ERROR,
                message = error.message ?: error::class.simpleName.orEmpty(),
                commit = RuntimeCommitStatus.UNKNOWN,
            )
        }
    }

    fun openConversation(sessionId: String) { manager.openConversation(sessionId) }

    fun hasRunningProcesses(): Boolean = manager.hasRunningProcesses()

    fun cleanupConversation(sessionId: String) {
        manager.killSessionsFor(sessionId)
    }

    override fun close() {
        manager.close()
    }

    private suspend fun handleExec(owner: String, args: JsonObject): ToolCallResult {
        val command = args.str("command")
            ?: return domainRejected(ProcessErrorCodes.INVALID_ARGUMENT, "Missing required parameter 'command'.")
        val snap = manager.execCommand(
            ownerSessionId = owner,
            command = command,
            cwd = args.str("cwd"),
            yieldMillis = args.long("yield_ms"),
            timeoutMillis = args.long("timeout_ms"),
            extraEnv = parseEnv(args["env"]),
        )
        return snapshotResult(snap)
    }

    private suspend fun handleWriteStdin(owner: String, args: JsonObject): ToolCallResult {
        val sid = args.str("session_id")
            ?: return domainRejected(ProcessErrorCodes.INVALID_ARGUMENT, "Missing required parameter 'session_id'.")
        val snap = manager.writeStdin(
            ownerSessionId = owner,
            sessionId = sid,
            input = args.str("input") ?: "",
            appendNewline = args.bool("append_newline") ?: false,
            closeStdin = args.bool("close_stdin") ?: false,
            yieldMillis = args.long("yield_ms"),
            cursor = args.str("cursor"),
        )
        return snapshotResult(snap)
    }

    private suspend fun handlePoll(owner: String, args: JsonObject): ToolCallResult {
        val sid = args.str("session_id")
            ?: return domainRejected(ProcessErrorCodes.INVALID_ARGUMENT, "Missing required parameter 'session_id'.")
        val snap = manager.poll(
            ownerSessionId = owner,
            sessionId = sid,
            waitMillis = args.long("wait_ms"),
            cursor = args.str("cursor"),
        )
        return snapshotResult(snap)
    }

    private suspend fun handleKill(owner: String, args: JsonObject): ToolCallResult {
        val sid = args.str("session_id")
            ?: return domainRejected(ProcessErrorCodes.INVALID_ARGUMENT, "Missing required parameter 'session_id'.")
        val snap = manager.kill(
            ownerSessionId = owner,
            sessionId = sid,
            cursor = args.str("cursor"),
        )
        if (snap.status == "termination_unverified" || !snap.terminationVerified) {
            return ToolCallResult(
                success = false,
                resultJson = encodeSnapshot(
                    snap = snap,
                    ok = false,
                    code = ProcessErrorCodes.TERMINATION_UNVERIFIED,
                    message = "Process tree termination could not be verified.",
                ),
                retryable = false,
                commitStatus = RuntimeCommitStatus.UNKNOWN,
                outcomeKind = ToolOutcomeKind.INDETERMINATE,
            )
        }
        return ToolCallResult(
            success = true,
            resultJson = encodeSnapshot(snap = snap, ok = true),
            retryable = false,
            commitStatus = null,
            outcomeKind = ToolOutcomeKind.COMPLETED,
        )
    }

    private fun handleList(owner: String): ToolCallResult {
        val body = buildJsonObject {
            put("ok", true)
            put(
                "sessions",
                buildJsonArray {
                    manager.listSessions(owner).forEach { s ->
                        add(
                            buildJsonObject {
                                put("session_id", s.sessionId)
                                put("command", s.command)
                                put("cwd", s.cwd)
                                put("status", s.status)
                                s.exitCode?.let { put("exit_code", it) }
                                put("elapsed_ms", s.elapsedMs)
                            },
                        )
                    }
                },
            )
        }.toString()
        return ToolCallResult(
            success = true,
            resultJson = body,
            retryable = false,
            commitStatus = null,
            outcomeKind = ToolOutcomeKind.COMPLETED,
        )
    }

    private fun snapshotResult(snap: ProcessSnapshot): ToolCallResult = when {
        snap.stdinDelivery == StdinDelivery.NOT_STARTED -> ToolCallResult(
            success = false,
            resultJson = encodeSnapshot(
                snap = snap,
                ok = false,
                code = ProcessErrorCodes.STDIN_NOT_DELIVERED,
                message = "Input was not delivered because the process is no longer accepting stdin or timed out before write started.",
            ),
            retryable = false,
            commitStatus = RuntimeCommitStatus.NOT_COMMITTED,
            outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
        )
        snap.stdinDelivery == StdinDelivery.UNCERTAIN_AFTER_START -> ToolCallResult(
            success = false,
            resultJson = encodeSnapshot(
                snap = snap,
                ok = false,
                code = ProcessErrorCodes.STDIN_UNCERTAIN,
                message = "Input write started but did not finish cleanly; the process may have received partial bytes.",
            ),
            retryable = false,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
            outcomeKind = ToolOutcomeKind.INDETERMINATE,
        )
        snap.status == "termination_unverified" -> ToolCallResult(
            success = false,
            resultJson = encodeSnapshot(
                snap = snap,
                ok = false,
                code = ProcessErrorCodes.TERMINATION_UNVERIFIED,
                message = "Process tree termination could not be verified.",
            ),
            retryable = false,
            commitStatus = RuntimeCommitStatus.UNKNOWN,
            outcomeKind = ToolOutcomeKind.INDETERMINATE,
        )
        else -> ToolCallResult(
            success = true,
            resultJson = encodeSnapshot(snap = snap, ok = true),
            retryable = false,
            commitStatus = null,
            outcomeKind = ToolOutcomeKind.COMPLETED,
        )
    }

    private fun encodeSnapshot(
        snap: ProcessSnapshot,
        ok: Boolean,
        code: String? = null,
        message: String? = null,
    ): String = buildJsonObject {
        put("ok", ok)
        if (!code.isNullOrBlank()) put("code", code)
        if (!message.isNullOrBlank()) put("message", message)
        put("session_id", snap.sessionId)
        put("status", snap.status)
        put("running", snap.status == "running")
        snap.stdinDelivery?.let { put("stdin_delivery", it.name) }
        put("cwd", snap.cwd)
        put("exited", snap.exitCode != null)
        put("exit_code", snap.exitCode)
        put(
            "command_succeeded",
            when {
                snap.status == "running" -> null
                snap.status == "exited" && snap.exitCode == 0 -> true
                else -> false
            },
        )
        put("stdout", snap.stdout)
        put("stderr", snap.stderr)
        snap.stdoutTail?.let { put("stdout_tail", it) }
        snap.stderrTail?.let { put("stderr_tail", it) }
        put("stdout_total_bytes", snap.stdoutTotalBytes)
        put("stderr_total_bytes", snap.stderrTotalBytes)
        put("next_cursor", snap.nextCursor)
        put("has_more", snap.hasMore)
        put("stdout_lost", snap.stdoutLost)
        put("stderr_lost", snap.stderrLost)
        put("output_complete", snap.outputComplete)
        put("truncated", snap.truncated)
        put("elapsed_ms", snap.elapsedMs)
        put("termination_verified", snap.terminationVerified)
        put("terminationVerified", snap.terminationVerified)
        put("sandboxed", snap.sandboxed)
        put("sandbox_backend", snap.sandboxBackend)
        snap.sandboxWarning?.let { put("sandbox_warning", it) }
        if (snap.workspaceMutationTracked || snap.workspaceMutated != null) {
            put("workspace_mutated", snap.workspaceMutated)
        }
        if (snap.mutatedFiles.isNotEmpty()) {
            val filesJson = buildJsonArray { snap.mutatedFiles.forEach { add(JsonPrimitive(it)) } }
            put("mutated_files", filesJson)
            put("mutatedPaths", filesJson)
        }
        if (snap.activeBackgroundSessions.isNotEmpty()) {
            put(
                "active_background_sessions",
                buildJsonArray {
                    snap.activeBackgroundSessions.forEach { s ->
                        add(
                            buildJsonObject {
                                put("session_id", s.sessionId)
                                put("command", s.command.take(120))
                                put("elapsed_ms", s.elapsedMs)
                            },
                        )
                    }
                },
            )
        }
        if (snap.status == "running") {
            put(
                "hint",
                "Process '${snap.sessionId}' is still running. Call poll_process(session_id='${snap.sessionId}', wait_ms=15000, cursor='${snap.nextCursor}') to wait for completion, write_stdin if waiting for input, or kill_process before starting overlapping runs.",
            )
        }
    }.toString()

    private fun domainRejected(
        code: String,
        message: String,
        hint: String? = null,
    ): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
            if (!hint.isNullOrBlank()) put("hint", hint)
            put("retryable", false)
        }.toString(),
        retryable = false,
        commitStatus = RuntimeCommitStatus.NOT_COMMITTED,
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    private fun indeterminate(
        code: String,
        message: String,
    ): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
            put("retryable", false)
        }.toString(),
        retryable = false,
        commitStatus = RuntimeCommitStatus.UNKNOWN,
        outcomeKind = ToolOutcomeKind.INDETERMINATE,
    )

    private fun unavailable(
        code: String,
        message: String,
        commit: RuntimeCommitStatus,
    ): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
            put("retryable", false)
        }.toString(),
        retryable = false,
        commitStatus = commit,
        outcomeKind = ToolOutcomeKind.UNAVAILABLE,
    )

    private fun parseArgs(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun parseEnv(element: JsonElement?): Map<String, String> {
        if (element == null) return emptyMap()
        val obj = runCatching { element.jsonObject }.getOrNull()
            ?: throw ProcessValidationException(
                code = ProcessErrorCodes.INVALID_ARGUMENT,
                message = "Parameter 'env' must be a JSON object of string values.",
            )
        return obj.mapValues { (_, v) -> v.jsonPrimitive.content }
    }

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.long(key: String): Long? = this[key]?.jsonPrimitive?.longOrNull
    private fun JsonObject.bool(key: String): Boolean? = this[key]?.jsonPrimitive?.booleanOrNull

    companion object {
        const val PROVIDER_ID = "desktop_exec"
        const val TOOL_EXEC = "exec_command"
        const val TOOL_WRITE_STDIN = "write_stdin"
        const val TOOL_POLL = "poll_process"
        const val TOOL_KILL = "kill_process"
        const val TOOL_LIST = "list_processes"

        private val EXEC_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "command": { "type": "string", "description": "Shell command to execute. Runs with the workspace root as default working directory (no need to prepend 'cd <workspace> &&')." },
                "cwd": { "type": "string", "description": "Optional working directory override (defaults to workspace root; accepts workspace-relative, '/workspace/...', or contained absolute path)." },
                "yield_ms": { "type": "integer", "description": "Milliseconds to wait before returning a live session_id if still running (default 45000; pass a smaller value only for interactive prompts or background daemons)." },
                "timeout_ms": { "type": "integer", "description": "Hard timeout in milliseconds before terminating the process tree (default 120000, max 3600000 for long-running background/dev-server commands)." },
                "env": { "type": "object", "additionalProperties": { "type": "string" }, "description": "Optional extra environment variables." }
              },
              "required": ["command"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val WRITE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "session_id": { "type": "string" },
                "input": { "type": "string" },
                "append_newline": { "type": "boolean" },
                "close_stdin": { "type": "boolean" },
                "yield_ms": { "type": "integer" },
                "cursor": { "type": "string", "description": "Pass next_cursor from a previous response to read only new output; omitting cursor reads from 0:0." }
              },
              "required": ["session_id"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val POLL_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "session_id": { "type": "string" },
                "wait_ms": { "type": "integer", "description": "Milliseconds to wait for process exit or idle output (default 15000, max 60000)." },
                "cursor": { "type": "string", "description": "Opaque cursor from previous next_cursor to read subsequent output; omit to read from 0:0." }
              },
              "required": ["session_id"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val KILL_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "session_id": { "type": "string" },
                "cursor": { "type": "string", "description": "Pass next_cursor from a previous response to read only new output; omitting cursor reads from 0:0." }
              },
              "required": ["session_id"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val LIST_SCHEMA = """{"type":"object","properties":{},"additionalProperties":false}"""

        private val DESCRIPTORS = listOf(
            ToolDescriptor(
                name = TOOL_EXEC,
                title = "Execute Shell Command",
                description = "Run a shell command with the workspace root as default working directory, sanitized env, bounded cursor-paginated output, and session continuation for long-running processes.",
                inputSchemaJson = EXEC_SCHEMA,
                effectKind = "MUTATING",
                completionImpact = CompletionImpact.ADVISORY.name,
                annotations = ToolAnnotations(title = "Execute Command", readOnlyHint = false, destructiveHint = true, openWorldHint = true),
                parameterAliases = mapOf("cmd" to "command", "yield_time_ms" to "yield_ms", "workdir" to "cwd"),
            ),
            ToolDescriptor(
                name = TOOL_WRITE_STDIN,
                title = "Write Process Stdin",
                description = "Send input bytes (or EOF) to an active process session owned by this conversation and return output.",
                inputSchemaJson = WRITE_SCHEMA,
                effectKind = "MUTATING",
                completionImpact = CompletionImpact.ADVISORY.name,
                annotations = ToolAnnotations(title = "Write Stdin", readOnlyHint = false, destructiveHint = true, openWorldHint = true),
                parameterAliases = mapOf("yield_time_ms" to "yield_ms", "chars" to "input"),
            ),
            ToolDescriptor(
                name = TOOL_POLL,
                title = "Poll Process Output",
                description = "Non-destructively read stdout/stderr and status from a running or exited process session owned by this conversation using next_cursor for pagination.",
                inputSchemaJson = POLL_SCHEMA,
                effectKind = "READ_ONLY",
                completionImpact = CompletionImpact.ADVISORY.name,
                annotations = ToolAnnotations(title = "Poll Process", readOnlyHint = true, destructiveHint = false, openWorldHint = false),
            ),
            ToolDescriptor(
                name = TOOL_KILL,
                title = "Kill Process Session",
                description = "Terminate an active process session and its descendant process tree (idempotent if already exited).",
                inputSchemaJson = KILL_SCHEMA,
                effectKind = "MUTATING",
                completionImpact = CompletionImpact.ADVISORY.name,
                annotations = ToolAnnotations(title = "Kill Process", readOnlyHint = false, destructiveHint = true, openWorldHint = false),
            ),
            ToolDescriptor(
                name = TOOL_LIST,
                title = "List Process Sessions",
                description = "List active and recently exited background process sessions owned by this conversation.",
                inputSchemaJson = LIST_SCHEMA,
                effectKind = "READ_ONLY",
                completionImpact = CompletionImpact.ADVISORY.name,
                annotations = ToolAnnotations(title = "List Processes", readOnlyHint = true, destructiveHint = false, openWorldHint = false),
            ),
        )
    }
}
