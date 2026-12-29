@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.patch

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
import cc.noharry.bothy.desktop.tools.fs.ManagedFileMutation
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathException
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.fs.WorkspaceRollbackException
import cc.noharry.bothy.desktop.tools.workspace.SubdirectoryInstruction
import cc.noharry.bothy.desktop.tools.workspace.SubdirectoryInstructionsLoader
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Host-owned workspace patch tool (`apply_patch`) providing multi-file Codex/V4A patch application
 * with conflict detection, backup/rollback journaling, and typed domain error codes.
 */
class ApplyPatchToolProvider(
    pathGuard: WorkspacePathGuard,
    override val providerId: String = PROVIDER_ID,
    override val displayName: String = "Desktop Patch",
    beforeCleanup: (Path) -> Unit = {},
    private val onManagedMutations: (threadId: String, mutations: List<ManagedFileMutation>) -> Unit = { _, _ -> },
    private val onIndeterminateMutation: (threadId: String) -> Unit = {},
    private val subdirectoryInstructions: SubdirectoryInstructionsLoader? = null,
) : ToolProvider, ToolPrefetchProvider, ToolCatalogCacheIdentity {
    constructor(
        workspaceRoot: Path,
        providerId: String = PROVIDER_ID,
        displayName: String = "Desktop Patch",
        beforeCleanup: (Path) -> Unit = {},
    ) : this(WorkspacePathGuard(workspaceRoot), providerId, displayName, beforeCleanup)

    private val applier = PatchApplier(pathGuard, beforeCleanup = beforeCleanup)
    private val fileEditor = WorkspaceFileEditor(pathGuard)
    private val json = Json { ignoreUnknownKeys = true }

    override val providerConcurrency: ProviderConcurrencyDeclaration =
        ProviderConcurrencyDeclaration.serialized()

    override val catalogCacheIdentity: String = "bothy-desktop-patch-v3"
    override val remotePrefetchEnabled: Boolean get() = false

    override fun localToolNames(request: ToolPrefetchRequest): List<String> =
        listOf(TOOL_NAME, TOOL_WRITE_FILE, TOOL_EDIT_FILE)

    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> = emptyList()

    override suspend fun listTools(): List<ToolDescriptor> =
        listOf(APPLY_PATCH_DESCRIPTOR, WRITE_FILE_DESCRIPTOR, EDIT_FILE_DESCRIPTOR)

    override suspend fun callTool(
        toolName: String,
        argumentsJson: String,
        context: ToolCallContext,
    ): ToolCallResult = when (toolName) {
        TOOL_NAME -> handleApplyPatch(argumentsJson, context.sessionId)
        TOOL_WRITE_FILE -> handleWriteFile(argumentsJson, context.sessionId)
        TOOL_EDIT_FILE -> handleEditFile(argumentsJson, context.sessionId)
        else -> domainRejected(
            code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
            message = "Unknown tool '$toolName'.",
        )
    }

    private suspend fun handleApplyPatch(argumentsJson: String, sessionId: String): ToolCallResult {
        val patchText = parsePatchArgument(argumentsJson)
            ?: return domainRejected(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = "Missing required string parameter 'patch'.",
                hint = "Pass a JSON object with a non-empty 'patch' field enclosed in '*** Begin Patch' and '*** End Patch'.",
            )
        return runGuardedIo(sessionId) {
            val outcome = applier.apply(patchText)
            onManagedMutations(sessionId, outcome.committedMutations)
            val extra = subdirectoryInstructions?.collectForPaths(sessionId, outcome.changes.map { it.path }).orEmpty()
            ToolCallResult(
                success = true,
                resultJson = encodeSuccess(outcome, extra),
                modelContent = formatPatchModelContent(outcome, extra),
                retryable = false,
                commitStatus = RuntimeCommitStatus.COMMITTED,
                outcomeKind = ToolOutcomeKind.COMPLETED,
            )
        }
    }

    private suspend fun handleWriteFile(argumentsJson: String, sessionId: String): ToolCallResult {
        val obj = parseObject(argumentsJson)
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Arguments must be a JSON object.")
        val path = obj["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Missing required string parameter 'path'.")
        val content = obj["content"]?.jsonPrimitive?.contentOrNull
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Missing required string parameter 'content'.")
        val expectedRevision = obj["expected_revision"]?.jsonPrimitive?.contentOrNull
        return runGuardedIo(sessionId) {
            val outcome = fileEditor.writeFile(path, content, expectedRevision)
            onManagedMutations(
                sessionId,
                listOf(
                    ManagedFileMutation(
                        path = outcome.path,
                        beforeExisted = outcome.beforeExisted,
                        beforeSha256 = outcome.beforeSha256,
                        beforePermissions = outcome.beforePermissions,
                        beforeBytes = outcome.beforeBytes,
                        afterExisted = true,
                        afterSha256 = outcome.afterSha256,
                        afterPermissions = outcome.afterPermissions,
                    ),
                ),
            )
            val extra = subdirectoryInstructions?.collectForPath(sessionId, outcome.path).orEmpty()
            ToolCallResult(
                success = true,
                resultJson = encodeFileEditSuccess(outcome, extra),
                modelContent = formatFileEditModelContent(outcome, extra),
                retryable = false,
                commitStatus = RuntimeCommitStatus.COMMITTED,
                outcomeKind = ToolOutcomeKind.COMPLETED,
            )
        }
    }

    private suspend fun handleEditFile(argumentsJson: String, sessionId: String): ToolCallResult {
        val obj = parseObject(argumentsJson)
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Arguments must be a JSON object.")
        val path = obj["path"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Missing required string parameter 'path'.")
        val oldString = obj["old_string"]?.jsonPrimitive?.contentOrNull
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Missing required string parameter 'old_string'.")
        val newString = obj["new_string"]?.jsonPrimitive?.contentOrNull
            ?: return domainRejected(PatchErrorCodes.PATCH_SYNTAX_ERROR, "Missing required string parameter 'new_string'.")
        val replaceAll = obj["replace_all"]?.jsonPrimitive?.booleanOrNull ?: false
        val expectedRevision = obj["expected_revision"]?.jsonPrimitive?.contentOrNull
        return runGuardedIo(sessionId) {
            val outcome = fileEditor.editFile(path, oldString, newString, replaceAll, expectedRevision)
            onManagedMutations(
                sessionId,
                listOf(
                    ManagedFileMutation(
                        path = outcome.path,
                        beforeExisted = outcome.beforeExisted,
                        beforeSha256 = outcome.beforeSha256,
                        beforePermissions = outcome.beforePermissions,
                        beforeBytes = outcome.beforeBytes,
                        afterExisted = true,
                        afterSha256 = outcome.afterSha256,
                        afterPermissions = outcome.afterPermissions,
                    ),
                ),
            )
            val extra = subdirectoryInstructions?.collectForPath(sessionId, outcome.path).orEmpty()
            ToolCallResult(
                success = true,
                resultJson = encodeFileEditSuccess(outcome, extra),
                modelContent = formatFileEditModelContent(outcome, extra),
                retryable = false,
                commitStatus = RuntimeCommitStatus.COMMITTED,
                outcomeKind = ToolOutcomeKind.COMPLETED,
            )
        }
    }

    private suspend fun runGuardedIo(sessionId: String, block: () -> ToolCallResult): ToolCallResult = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: PatchRollbackException) {
            onIndeterminateMutation(sessionId)
            indeterminateResult(
                code = PatchErrorCodes.PATCH_ROLLBACK_FAILED,
                message = e.message ?: "Patch rollback failed; disk state may be partially modified.",
            )
        } catch (e: WorkspaceRollbackException) {
            onIndeterminateMutation(sessionId)
            indeterminateResult(
                code = PatchErrorCodes.PATCH_ROLLBACK_FAILED,
                message = e.message ?: "Patch rollback failed; disk state may be partially modified.",
            )
        } catch (e: PatchException) {
            domainRejected(
                code = e.code,
                message = e.message,
                path = e.path,
                hint = e.hint,
            )
        } catch (e: WorkspacePathException) {
            val code = if (e.code == WorkspacePathCodes.PATH_CONFLICT) {
                PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION
            } else {
                e.code
            }
            domainRejected(
                code = code,
                message = e.message,
                hint = e.hint,
            )
        } catch (e: IllegalArgumentException) {
            domainRejected(
                code = PatchErrorCodes.PATCH_SYNTAX_ERROR,
                message = e.message ?: "Patch validation failed.",
            )
        } catch (e: Exception) {
            val msg = e.message ?: e::class.simpleName.orEmpty()
            if (msg.contains("conflict", ignoreCase = true)) {
                domainRejected(
                    code = PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION,
                    message = msg,
                    hint = "Re-read the modified file and retry the edit.",
                )
            } else {
                ToolCallResult(
                    success = false,
                    resultJson = encodeError(
                        code = PatchErrorCodes.PATCH_IO_FAILED,
                        message = msg,
                        path = null,
                        hint = null,
                    ),
                    retryable = false,
                    commitStatus = RuntimeCommitStatus.NOT_COMMITTED,
                    outcomeKind = ToolOutcomeKind.UNAVAILABLE,
                )
            }
        }
    }

    private fun parseObject(argumentsJson: String): JsonObject? =
        runCatching { json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()

    private fun parsePatchArgument(argumentsJson: String): String? =
        parseObject(argumentsJson)?.get("patch")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun encodeFileEditSuccess(
        outcome: FileEditOutcome,
        dirInstructions: List<SubdirectoryInstruction> = emptyList(),
    ): String = buildJsonObject {
        put("ok", true)
        put("path", outcome.path)
        put("action", outcome.action)
        put("bytes", outcome.bytes)
        put("lines", outcome.lines)
        put("replacements", outcome.replacements)
        put("addedLines", outcome.addedLines)
        put("removedLines", outcome.removedLines)
        put("revision", outcome.revision)
        put("diff", outcome.diffPreview)
        if (dirInstructions.isNotEmpty()) {
            put(SubdirectoryInstructionsLoader.RESULT_FIELD, SubdirectoryInstructionsLoader.encodeJsonArray(dirInstructions))
        }
    }.toString()

    private fun formatFileEditModelContent(
        outcome: FileEditOutcome,
        dirInstructions: List<SubdirectoryInstruction>,
    ): String = buildString {
        append("OK ").append(outcome.action).append(' ').append(outcome.path)
        append(" (bytes=").append(outcome.bytes)
        append(", lines=").append(outcome.lines)
        append(", +").append(outcome.addedLines).append("/-").append(outcome.removedLines)
        if (outcome.replacements > 0) append(", replacements=").append(outcome.replacements)
        append(", rev=").append(outcome.revision).append(')')
        appendDirInstructions(dirInstructions)
    }

    private fun formatPatchModelContent(
        outcome: PatchApplyOutcome,
        dirInstructions: List<SubdirectoryInstruction>,
    ): String = buildString {
        append("OK apply_patch: ")
        append(
            outcome.changes.joinToString(", ") { c ->
                val moved = c.movedFrom?.let { " from $it" }.orEmpty()
                "${c.path} (${c.action}$moved +${c.addedLines}/-${c.removedLines})"
            },
        )
        if (outcome.warnings.isNotEmpty()) {
            append("\nwarnings: ").append(outcome.warnings.joinToString("; "))
        }
        appendDirInstructions(dirInstructions)
    }

    private fun StringBuilder.appendDirInstructions(dirInstructions: List<SubdirectoryInstruction>) {
        if (dirInstructions.isEmpty()) return
        for (inst in dirInstructions) {
            append("\n[directory instructions: ").append(inst.path).append("]\n")
            append(inst.content)
        }
    }

    private fun encodeSuccess(
        outcome: PatchApplyOutcome,
        dirInstructions: List<SubdirectoryInstruction> = emptyList(),
    ): String = buildJsonObject {
        put("ok", true)
        put(
            "files",
            buildJsonArray {
                outcome.changes.forEach { change ->
                    add(
                        buildJsonObject {
                            put("path", change.path)
                            put("action", change.action)
                            change.movedFrom?.let { put("movedFrom", it) }
                            put("addedLines", change.addedLines)
                            put("removedLines", change.removedLines)
                        },
                    )
                }
            },
        )
        put("diff", outcome.diffPreview)
        put("warnings", buildJsonArray { outcome.warnings.forEach { add(JsonPrimitive(it)) } })
        if (dirInstructions.isNotEmpty()) {
            put(SubdirectoryInstructionsLoader.RESULT_FIELD, SubdirectoryInstructionsLoader.encodeJsonArray(dirInstructions))
        }
    }.toString()

    private fun domainRejected(
        code: String,
        message: String,
        path: String? = null,
        hint: String? = null,
    ): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = encodeError(code, message, path, hint),
        retryable = false,
        commitStatus = RuntimeCommitStatus.NOT_COMMITTED,
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    private fun indeterminateResult(
        code: String,
        message: String,
    ): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = encodeError(code, message, path = null, hint = "Inspect the workspace and preserved backup journal before retrying."),
        retryable = false,
        commitStatus = RuntimeCommitStatus.UNKNOWN,
        outcomeKind = ToolOutcomeKind.INDETERMINATE,
    )

    private fun encodeError(
        code: String,
        message: String,
        path: String?,
        hint: String?,
    ): String = buildJsonObject {
        put("ok", false)
        put("code", code)
        put("message", message)
        if (!path.isNullOrBlank()) put("path", path)
        if (!hint.isNullOrBlank()) put("hint", hint)
        put("retryable", false)
    }.toString()

    companion object {
        const val PROVIDER_ID = "desktop_patch"
        const val TOOL_NAME = "apply_patch"
        const val TOOL_WRITE_FILE = "write_file"
        const val TOOL_EDIT_FILE = "edit_file"

        private val INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "patch": {
                  "type": "string",
                  "description": "Multi-file patch enclosed in '*** Begin Patch' and '*** End Patch' using '*** Add File:', '*** Update File:', '*** Move to:', '*** Delete File:', and '@@' anchor or unified '@@ -a,b +c,d @@' hunks."
                }
              },
              "required": ["patch"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val WRITE_FILE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "path": { "type": "string", "description": "Workspace-relative, '/workspace/...', or contained absolute path of the file to create or overwrite." },
                "content": { "type": "string", "description": "Complete UTF-8 text content to write atomically to the file." },
                "expected_revision": { "type": "string", "description": "Optional revision token from read_file/write_file/edit_file for optimistic conflict protection." }
              },
              "required": ["path", "content"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val EDIT_FILE_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "path": { "type": "string", "description": "Workspace-relative, '/workspace/...', or contained absolute path of an existing UTF-8 file." },
                "old_string": { "type": "string", "description": "Exact existing text block to replace (must uniquely match unless replace_all is true)." },
                "new_string": { "type": "string", "description": "Replacement text block." },
                "replace_all": { "type": "boolean", "description": "Replace every occurrence of old_string instead of requiring a unique match (default false)." },
                "expected_revision": { "type": "string", "description": "Optional revision token from read_file/write_file/edit_file for optimistic conflict protection." }
              },
              "required": ["path", "old_string", "new_string"],
              "additionalProperties": false
            }
        """.trimIndent()

        private val APPLY_PATCH_DESCRIPTOR = ToolDescriptor(
            name = TOOL_NAME,
            title = "Apply Patch",
            description = "Apply a multi-file Codex/V4A patch inside the workspace (add, update, move, or delete files) with rollback on mid-commit failure and strict unique context matching. Accepts workspace-relative, '/workspace/...', or contained absolute workspace paths.",
            inputSchemaJson = INPUT_SCHEMA,
            effectKind = "MUTATING",
            completionImpact = CompletionImpact.ADVISORY.name,
            annotations = ToolAnnotations(
                title = "Apply Patch",
                readOnlyHint = false,
                destructiveHint = true,
                idempotentHint = false,
                openWorldHint = false,
            ),
            parameterAliases = mapOf("input" to "patch"),
        )

        private val WRITE_FILE_DESCRIPTOR = ToolDescriptor(
            name = TOOL_WRITE_FILE,
            title = "Write File",
            description = "Atomically create or overwrite a file inside the workspace (auto-creates parent directories, preserves permissions on overwrite, returns unified diff and revision). Prefer this for new files or full rewrites instead of shell heredocs.",
            inputSchemaJson = WRITE_FILE_SCHEMA,
            effectKind = "MUTATING",
            completionImpact = CompletionImpact.ADVISORY.name,
            annotations = ToolAnnotations(
                title = "Write File",
                readOnlyHint = false,
                destructiveHint = true,
                idempotentHint = true,
                openWorldHint = false,
            ),
            parameterAliases = mapOf("file_path" to "path", "text" to "content"),
        )

        private val EDIT_FILE_DESCRIPTOR = ToolDescriptor(
            name = TOOL_EDIT_FILE,
            title = "Edit File",
            description = "Atomically replace an exact text block in an existing workspace file with unique-match validation, CRLF/LF preservation, and unified diff preview. Prefer this for targeted single-file edits.",
            inputSchemaJson = EDIT_FILE_SCHEMA,
            effectKind = "MUTATING",
            completionImpact = CompletionImpact.ADVISORY.name,
            annotations = ToolAnnotations(
                title = "Edit File",
                readOnlyHint = false,
                destructiveHint = true,
                idempotentHint = false,
                openWorldHint = false,
            ),
            parameterAliases = mapOf(
                "file_path" to "path",
                "old_text" to "old_string",
                "new_text" to "new_string",
                "old" to "old_string",
                "new" to "new_string",
            ),
        )
    }
}
