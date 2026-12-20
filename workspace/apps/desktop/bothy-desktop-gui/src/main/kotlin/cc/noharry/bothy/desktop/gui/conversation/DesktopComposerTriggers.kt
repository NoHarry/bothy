package cc.noharry.bothy.desktop.gui.conversation

import cc.noharry.bothy.client.state.LosslessJsonArray
import cc.noharry.bothy.client.state.LosslessJsonObject
import cc.noharry.bothy.client.state.LosslessJsonString
import cc.noharry.bothy.client.state.LosslessJsonValue
import cc.noharry.bothy.client.state.tryParseLosslessJson
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto

/** Metadata describing one desktop composer `/` slash command. */
data class SlashCommandSpec(
    val command: String,
    val titleEn: String,
    val titleZh: String,
    val descEn: String,
    val descZh: String,
    val insertDraftOnSelect: Boolean = false,
) {
    fun title(isZh: Boolean): String = if (isZh) titleZh else titleEn

    fun description(isZh: Boolean): String = if (isZh) descZh else descEn
}

/** Built-in desktop coding workbench slash commands. */
val DESKTOP_SLASH_COMMANDS: List<SlashCommandSpec> = listOf(
    SlashCommandSpec("/new", "New Thread", "新建对话", "Start a fresh conversation thread", "开启一个全新对话线程"),
    SlashCommandSpec("/models", "Models", "模型设置", "Configure providers and active model", "配置模型服务与当前模型"),
    SlashCommandSpec("/undo", "Undo Turn", "撤销上轮", "Revert file edits from the last turn", "撤销上一轮产生的文件修改"),
    SlashCommandSpec("/changes", "Git Changes", "查看变更", "Inspect uncommitted repository diffs", "在右侧面板查看未提交变更"),
    SlashCommandSpec("/files", "Workspace Files", "工作区文件", "Browse and preview workspace files", "浏览与预览工作区文件"),
    SlashCommandSpec("/worktrees", "Worktrees", "工作树", "Inspect or integrate git worktrees", "查看、合并或清理工作树"),
    SlashCommandSpec("/plan", "Plan", "规划模式", "Toggle read-only Plan Mode (/plan [on|off])", "切换只读规划模式（/plan [on|off]）"),
    SlashCommandSpec("/skills", "Skills", "技能列表", "Inspect discovered workspace and global skills", "查看工作区与全局已发现技能"),
    SlashCommandSpec("/reload-skills", "Reload Skills", "重载技能", "Rescan skills from disk and refresh autocomplete", "重新扫描磁盘技能并刷新补全"),
    SlashCommandSpec("/swarm", "Swarm", "多代理协作", "Launch a multi-agent swarm task (/swarm <task>)", "以多代理协作执行任务（/swarm <任务>）", insertDraftOnSelect = true),
    SlashCommandSpec("/acp", "External ACP", "外部 ACP", "Run or configure external ACP v1 agents", "运行或配置外部 ACP v1 代理"),
    SlashCommandSpec("/settings", "Settings", "打开设置", "Open desktop preferences and providers", "打开桌面端偏好与服务设置"),
    SlashCommandSpec("/clear", "Clear Thread", "清空对话", "Reset draft and start a clean thread", "重置输入并切换到干净对话"),
)

/** Resolved action when the user submits text in the desktop composer. */
sealed interface ComposerSubmitAction {
    data class SlashCommand(val command: String) : ComposerSubmitAction
    data class PlanModeCommand(val enabled: Boolean?) : ComposerSubmitAction
    data class SwarmTask(val task: String, val modelPrompt: String) : ComposerSubmitAction
    data class SkillInvocation(val skillName: String, val args: String, val modelPrompt: String) : ComposerSubmitAction
    data class SendMessage(val text: String) : ComposerSubmitAction
}

/** Builds the user prompt triggering immediate `read_skill` invocation for `/<skill-name> [args]`. */
fun buildDesktopSkillPrompt(skillName: String, args: String): String {
    val cleanName = skillName.trim()
    val cleanArgs = args.trim()
    return if (cleanArgs.isEmpty()) {
        "Use the `$cleanName` skill now. Immediately call `read_skill` with `{\"name\":\"$cleanName\"}` and follow its instructions."
    } else {
        "Use the `$cleanName` skill now. Immediately call `read_skill` with `{\"name\":\"$cleanName\"}` and follow its instructions for the following request:\n\n$cleanArgs"
    }
}

/** Converts discovered desktop skills into dynamic `/` slash command autocomplete entries. */
fun buildDesktopSkillSlashCommands(skills: List<DesktopSkillItemDto>): List<SlashCommandSpec> {
    if (skills.isEmpty()) return emptyList()
    val reserved = DESKTOP_SLASH_COMMANDS.mapTo(HashSet()) { it.command.lowercase() }
    return skills.mapNotNull { skill ->
        val name = skill.name.trim()
        val cmd = "/$name"
        if (name.isEmpty() || cmd.lowercase() in reserved) {
            null
        } else {
            SlashCommandSpec(
                command = cmd,
                titleEn = skill.scope,
                titleZh = if (skill.scope == "workspace") "工作区技能" else "全局技能",
                descEn = skill.description,
                descZh = skill.description,
                insertDraftOnSelect = true,
            )
        }
    }
}

/** Combines built-in desktop slash commands with discovered dynamic skill commands. */
fun mergeDesktopSlashCommands(skills: List<DesktopSkillItemDto>): List<SlashCommandSpec> =
    DESKTOP_SLASH_COMMANDS + buildDesktopSkillSlashCommands(skills)

/** Builds the coordinator Swarm Mode prompt matching Bothy TUI's `/swarm <task>` flow. */
fun buildDesktopSwarmTaskPrompt(task: String): String =
    "[Swarm Mode] You are the Swarm Coordinator (@coordinator). Do NOT implement the whole task solo:\n" +
        "1. Immediately on Turn 1, decompose the task into 2+ focused, non-overlapping specialist roles and launch them in parallel via `swarm_add` (for a single deliverable, split independent concerns such as structure/visual design vs logic/animation, or parallel specialist drafts / static review).\n" +
        "2. In each member brief, require a concise report via `post_message` mentioning `@coordinator` (omit `directed_to`; no `@all` peer chatter) and pass all user constraints verbatim.\n" +
        "3. Wait for results with `swarm_wait` (never run shell `sleep` loops, never call `await_subagent` on swarm members), inspect results via `read_board`, integrate/polish, close finished workers with `swarm_close`, and summarize.\n\n" +
        task.trim()

/** Resolves composer submission into a built-in slash command, `/plan`, `/swarm <task>`, `/<skill-name> [args]`, or chat message. */
fun resolveComposerSubmitAction(
    rawText: String,
    skills: List<DesktopSkillItemDto> = emptyList(),
): ComposerSubmitAction? {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty()) return null
    val lower = trimmed.lowercase()
    if (lower == "/swarm" || lower.startsWith("/swarm ") || lower.startsWith("/swarm\t") || lower.startsWith("/swarm\n")) {
        val task = trimmed.substring(6).trim()
        return if (task.isEmpty()) {
            ComposerSubmitAction.SlashCommand("/swarm")
        } else {
            ComposerSubmitAction.SwarmTask(task = task, modelPrompt = buildDesktopSwarmTaskPrompt(task))
        }
    }
    if (lower == "/plan" || lower.startsWith("/plan ") || lower.startsWith("/plan\t")) {
        val arg = trimmed.substring(5).trim().lowercase()
        val explicit = when (arg) {
            "on", "true", "1", "enable" -> true
            "off", "false", "0", "disable" -> false
            else -> null
        }
        return ComposerSubmitAction.PlanModeCommand(enabled = explicit)
    }
    val exactSlash = DESKTOP_SLASH_COMMANDS.firstOrNull { it.command.equals(trimmed, ignoreCase = true) }
    if (exactSlash != null) return ComposerSubmitAction.SlashCommand(exactSlash.command)
    if (trimmed.startsWith("/") && skills.isNotEmpty()) {
        val parts = trimmed.split(WHITESPACE_RUN_RE, limit = 2)
        val cmdName = parts[0].removePrefix("/")
        val matchedSkill = skills.firstOrNull { it.name.equals(cmdName, ignoreCase = true) }
        if (matchedSkill != null) {
            val args = parts.getOrNull(1)?.trim().orEmpty()
            return ComposerSubmitAction.SkillInvocation(
                skillName = matchedSkill.name,
                args = args,
                modelPrompt = buildDesktopSkillPrompt(matchedSkill.name, args),
            )
        }
    }
    return ComposerSubmitAction.SendMessage(trimmed)
}

/** Active trailing `@query` token range in the composer draft. */
data class AtMentionMatch(
    val startIndex: Int,
    val endIndex: Int,
    val query: String,
)

/** Concise extracted command/path summary for a developer tool call row. */
data class ToolCallSummary(
    val command: String? = null,
    val filePath: String? = null,
    val preview: String? = null,
) {
    val displayText: String? get() = preview ?: command ?: filePath
}

/** Line category for syntax-tinted inline diffs in expanded tool-call rows. */
enum class ToolDiffLineKind {
    HEADER,
    ADDED,
    REMOVED,
    CONTEXT,
}

/** Single line rendered inside an expanded tool-call inline diff preview. */
data class ToolDiffLine(
    val kind: ToolDiffLineKind,
    val text: String,
)

private val COMMAND_ARG_KEYS: List<String> = listOf("command", "cmd", "script", "shell")
private val FILE_PATH_ARG_KEYS: List<String> = listOf("path", "file_path", "filePath", "target", "target_path", "file")
private val SEARCH_QUERY_KEYS: List<String> = listOf("query", "pattern", "glob", "regex", "text")
private val OLD_NEW_PAIR_KEYS: List<Pair<String, String>> = listOf(
    "old_string" to "new_string",
    "oldText" to "newText",
    "old_str" to "new_str",
    "old" to "new",
)
private val DIFF_STRING_KEYS: List<String> = listOf("diff", "unified_diff", "patch")
private val RESULT_DIFF_CONTAINER_KEYS: List<String> = listOf("result", "data", "payload", "output", "files", "edits")
private val WHITESPACE_RUN_RE = Regex("\\s+")

/**
 * Returns the slash query without leading `/` when [text] starts with `/` and has no whitespace yet.
 * Returns `null` once a space/newline appears or when [text] does not begin with `/`.
 */
fun detectActiveSlashQuery(text: String): String? {
    if (!text.startsWith('/')) return null
    if (text.any { it.isWhitespace() }) return null
    return text.substring(1)
}

/** Filters [DESKTOP_SLASH_COMMANDS] by command prefix, substring, or localized title. */
fun filterSlashCommands(
    query: String,
    commands: List<SlashCommandSpec> = DESKTOP_SLASH_COMMANDS,
): List<SlashCommandSpec> {
    val needle = query.trim().removePrefix("/").lowercase()
    if (needle.isEmpty()) return commands
    val prefixMatches = commands.filter { it.command.removePrefix("/").lowercase().startsWith(needle) }
    val otherMatches = commands.filter { spec ->
        spec !in prefixMatches && (
            spec.command.lowercase().contains(needle) ||
                spec.titleEn.lowercase().contains(needle) ||
                spec.titleZh.lowercase().contains(needle)
            )
    }
    return prefixMatches + otherMatches
}

/**
 * Detects a trailing `@query` file mention at the end of [text] when `@` is preceded by
 * start-of-string, whitespace, or opening punctuation (`(`, `[`, `{`).
 */
fun detectActiveAtMention(text: String): AtMentionMatch? {
    if (text.isEmpty() || text.last().isWhitespace()) return null
    var idx = text.length - 1
    while (idx >= 0 && !text[idx].isWhitespace()) {
        if (text[idx] == '@') {
            val validBoundary = idx == 0 || isMentionBoundaryChar(text[idx - 1])
            if (!validBoundary) return null
            val query = text.substring(idx + 1)
            return AtMentionMatch(startIndex = idx, endIndex = text.length, query = query)
        }
        idx--
    }
    return null
}

/** Replaces [match] in [text] with `@<relativePath> ` so the user can continue typing immediately. */
fun applyAtMention(
    text: String,
    match: AtMentionMatch,
    relativePath: String,
): String {
    val safeStart = match.startIndex.coerceIn(0, text.length)
    val safeEnd = match.endIndex.coerceIn(safeStart, text.length)
    val normalized = normalizeRelativePath(relativePath)
    val prefix = text.substring(0, safeStart)
    val suffix = text.substring(safeEnd)
    val trailingSpace = if (suffix.startsWith(' ')) "" else " "
    return "$prefix@$normalized$trailingSpace$suffix"
}

/** Appends an externally injected snippet (e.g. `@path/to/file` or starter prompt) cleanly into [current]. */
fun appendInsertedSnippet(current: String, snippet: String): String {
    val cleanSnippet = snippet.trim()
    if (cleanSnippet.isEmpty()) return current
    if (current.isBlank()) return "$cleanSnippet "
    val separator = if (current.last().isWhitespace()) "" else " "
    return "$current$separator$cleanSnippet "
}

/** Extracts single-line monospace command, clickable file path, or search preview from tool arguments. */
fun extractToolCallSummary(toolName: String, argumentsJson: String?): ToolCallSummary {
    val parsed = argumentsJson?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { tryParseLosslessJson(it) as? LosslessJsonObject }
        ?: return ToolCallSummary()
    val command = findFirstString(parsed, COMMAND_ARG_KEYS)?.let(::collapseToSingleLine)
    val rawPath = findFirstString(parsed, FILE_PATH_ARG_KEYS)
    val filePath = rawPath?.let(::normalizeRelativePath)?.takeIf { it.isNotEmpty() }
    val searchQuery = findFirstString(parsed, SEARCH_QUERY_KEYS)?.let(::collapseToSingleLine)
    val preview = when {
        command != null -> command
        filePath != null && searchQuery != null -> "$searchQuery · $filePath"
        filePath != null -> filePath
        searchQuery != null -> searchQuery
        else -> fallbackFirstString(parsed, toolName)
    }
    return ToolCallSummary(command = command, filePath = filePath, preview = preview)
}

/**
 * Extracts syntax-tinted inline diff lines, preferring real server diffs embedded in [resultJson]
 * (including nested JSON `"diff"` fields) before falling back to reconstructing from [argumentsJson].
 */
fun extractToolCallDiffLines(
    argumentsJson: String?,
    resultJson: String? = null,
    maxLines: Int = 120,
): List<ToolDiffLine> {
    val limit = maxLines.coerceAtLeast(1)
    val fromResult = extractDiffFromResultJson(resultJson, limit)
    if (fromResult.isNotEmpty()) return fromResult
    val parsedArgs = argumentsJson?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { tryParseLosslessJson(it) as? LosslessJsonObject }
        ?: return emptyList()
    val fromPairs = extractDiffFromObject(parsedArgs, limit)
    if (fromPairs.isNotEmpty()) return fromPairs
    val patchStr = findFirstString(parsedArgs, DIFF_STRING_KEYS) ?: return emptyList()
    return parseUnifiedDiffLines(patchStr, limit)
}

private fun extractDiffFromResultJson(resultJson: String?, limit: Int): List<ToolDiffLine> {
    val raw = resultJson?.trim().orEmpty()
    if (raw.isEmpty()) return emptyList()
    val parsed = tryParseResultValue(raw)
    if (parsed != null) {
        val embedded = extractNestedDiffStrings(parsed, depth = 0)
        if (embedded.isNotEmpty()) {
            val combined = embedded.joinToString("\n")
            val parsedLines = parseUnifiedDiffLines(combined, limit, allowImplicitDiff = true)
            if (parsedLines.isNotEmpty()) return parsedLines
        }
    }
    return parseUnifiedDiffLines(raw, limit, allowImplicitDiff = false)
}

private fun tryParseResultValue(raw: String): LosslessJsonValue? {
    tryParseLosslessJson(raw)?.let { return it }
    for (line in raw.lineSequence()) {
        val trimmed = line.trim()
        if (trimmed.startsWith("result=")) {
            tryParseLosslessJson(trimmed.substring("result=".length).trim())?.let { return it }
        }
    }
    return null
}

private fun extractNestedDiffStrings(value: LosslessJsonValue, depth: Int): List<String> {
    if (depth > 4) return emptyList()
    return when (value) {
        is LosslessJsonObject -> extractNestedDiffsFromObject(value, depth)
        is LosslessJsonArray -> value.items.flatMap { extractNestedDiffStrings(it, depth + 1) }
        else -> emptyList()
    }
}

private fun extractNestedDiffsFromObject(obj: LosslessJsonObject, depth: Int): List<String> {
    val direct = findFirstString(obj, DIFF_STRING_KEYS)
    if (!direct.isNullOrBlank()) return listOf(direct)
    val out = mutableListOf<String>()
    for (key in RESULT_DIFF_CONTAINER_KEYS) {
        val child = obj.entries.firstOrNull { it.first == key }?.second ?: continue
        out += extractNestedDiffStrings(child, depth + 1)
    }
    if (out.isNotEmpty()) return out
    for ((_, child) in obj.entries) {
        if (child is LosslessJsonObject || child is LosslessJsonArray) {
            out += extractNestedDiffStrings(child, depth + 1)
        }
    }
    return out
}

private fun extractDiffFromObject(obj: LosslessJsonObject, limit: Int): List<ToolDiffLine> {
    for ((oldKey, newKey) in OLD_NEW_PAIR_KEYS) {
        val oldVal = findString(obj, oldKey)
        val newVal = findString(obj, newKey)
        if (oldVal != null || newVal != null) {
            return buildPairDiffLines(oldVal.orEmpty(), newVal.orEmpty(), limit)
        }
    }
    val editsArray = obj.entries.firstOrNull { it.first == "edits" }?.second as? LosslessJsonArray
    if (editsArray != null) {
        return extractEditsArrayDiff(editsArray, limit)
    }
    return emptyList()
}

private fun extractEditsArrayDiff(editsArray: LosslessJsonArray, limit: Int): List<ToolDiffLine> {
    val out = mutableListOf<ToolDiffLine>()
    editsArray.items.forEachIndexed { index, item ->
        if (out.size >= limit) return out
        val entry = item as? LosslessJsonObject ?: return@forEachIndexed
        for ((oldKey, newKey) in OLD_NEW_PAIR_KEYS) {
            val oldVal = findString(entry, oldKey)
            val newVal = findString(entry, newKey)
            if (oldVal != null || newVal != null) {
                if (editsArray.items.size > 1) {
                    out += ToolDiffLine(ToolDiffLineKind.HEADER, "@@ edit ${index + 1} @@")
                }
                out += buildPairDiffLines(oldVal.orEmpty(), newVal.orEmpty(), (limit - out.size).coerceAtLeast(1))
                break
            }
        }
    }
    return out.take(limit)
}

private fun buildPairDiffLines(oldText: String, newText: String, limit: Int): List<ToolDiffLine> {
    val oldLines = if (oldText.isEmpty()) emptyList() else oldText.lines()
    val newLines = if (newText.isEmpty()) emptyList() else newText.lines()
    var prefix = 0
    while (prefix < oldLines.size && prefix < newLines.size && oldLines[prefix] == newLines[prefix]) {
        prefix++
    }
    var suffix = 0
    while (
        suffix < oldLines.size - prefix &&
        suffix < newLines.size - prefix &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) {
        suffix++
    }
    return assembleTrimmedDiff(oldLines, newLines, prefix, suffix, limit)
}

private fun assembleTrimmedDiff(
    oldLines: List<String>,
    newLines: List<String>,
    prefix: Int,
    suffix: Int,
    limit: Int,
): List<ToolDiffLine> {
    val out = mutableListOf<ToolDiffLine>()
    val contextStart = (prefix - 2).coerceAtLeast(0)
    for (i in contextStart until prefix) {
        out += ToolDiffLine(ToolDiffLineKind.CONTEXT, "  ${oldLines[i]}")
    }
    for (i in prefix until (oldLines.size - suffix)) {
        out += ToolDiffLine(ToolDiffLineKind.REMOVED, "- ${oldLines[i]}")
    }
    for (i in prefix until (newLines.size - suffix)) {
        out += ToolDiffLine(ToolDiffLineKind.ADDED, "+ ${newLines[i]}")
    }
    val tailStart = newLines.size - suffix
    val tailEnd = (tailStart + 2).coerceAtMost(newLines.size)
    for (i in tailStart until tailEnd) {
        out += ToolDiffLine(ToolDiffLineKind.CONTEXT, "  ${newLines[i]}")
    }
    return out.take(limit)
}

private fun parseUnifiedDiffLines(
    raw: String,
    limit: Int,
    allowImplicitDiff: Boolean = false,
): List<ToolDiffLine> {
    val lines = raw.lines()
    val hasDiffMarker = lines.any {
        it.startsWith("@@") || it.startsWith("diff --git") || it.startsWith("+++ ") || it.startsWith("--- ")
    }
    val hasImplicitDiff = allowImplicitDiff && lines.any { it.startsWith("+") || it.startsWith("-") }
    if (!hasDiffMarker && !hasImplicitDiff) return emptyList()
    val out = mutableListOf<ToolDiffLine>()
    for (line in lines) {
        if (out.size >= limit) break
        val kind = when {
            line.startsWith("@@") || line.startsWith("diff --git") ||
                line.startsWith("--- ") || line.startsWith("+++ ") -> ToolDiffLineKind.HEADER
            line.startsWith('+') -> ToolDiffLineKind.ADDED
            line.startsWith('-') -> ToolDiffLineKind.REMOVED
            else -> ToolDiffLineKind.CONTEXT
        }
        out += ToolDiffLine(kind = kind, text = line)
    }
    return out
}

private fun isMentionBoundaryChar(ch: Char): Boolean =
    ch.isWhitespace() || ch == '(' || ch == '[' || ch == '{' || ch == ',' || ch == '"' || ch == '\''

private fun normalizeRelativePath(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed.startsWith("./") && trimmed.length > 2) trimmed.substring(2) else trimmed
}

private fun collapseToSingleLine(raw: String): String =
    raw.replace(WHITESPACE_RUN_RE, " ").trim()

private fun findString(obj: LosslessJsonObject, key: String): String? =
    (obj.entries.firstOrNull { it.first == key }?.second as? LosslessJsonString)?.value

private fun findFirstString(obj: LosslessJsonObject, keys: List<String>): String? {
    for (key in keys) {
        val found = findString(obj, key)?.trim()
        if (!found.isNullOrEmpty()) return found
    }
    return null
}

private fun fallbackFirstString(obj: LosslessJsonObject, toolName: String): String? {
    if (toolName.isBlank()) return null
    val first = obj.entries.firstOrNull { (_, v) -> v is LosslessJsonString && v.value.isNotBlank() }
        ?: return null
    val value = collapseToSingleLine((first.second as LosslessJsonString).value)
    return if (value.length > 96) value.take(95) + "…" else value
}

/**
 * Formats a concise, whisper-quiet single-line summary for a collapsed tool call
 * (e.g. `Read DesktopTopChrome.kt`, `Ran ./gradlew test`, `Edited BothyState.kt`).
 */
fun formatToolCallCollapsedLabel(
    toolName: String,
    summary: ToolCallSummary,
    isRunning: Boolean,
    isZh: Boolean,
): String {
    val base = toolName.substringAfterLast("__").trim().lowercase()
    val shortFile = summary.filePath?.let(::shortToolDisplayPath)
    val shortCmd = summary.command?.let { truncateSingleLine(it, 64) }
    val shortFallback = summary.displayText?.let { truncateSingleLine(it, 64) }
    val verb = resolveToolVerb(base, isRunning, isZh)
    val target = when {
        verb == null -> shortFallback
        isCommandTool(base) -> shortCmd ?: shortFallback
        isFileTool(base) -> shortFile ?: shortFallback
        else -> shortFallback ?: shortFile
    }
    if (verb == null) {
        val cleanName = toolName.substringAfterLast("__").ifBlank { "tool" }
        return if (target.isNullOrEmpty()) cleanName else "$cleanName · $target"
    }
    return if (target.isNullOrEmpty()) verb else "$verb $target"
}

/** Formats a positive token context window compactly (e.g. `128_000 -> "128k"`, `1_000_000 -> "1M"`). */
fun formatModelContextShort(contextWindow: Int?): String? {
    if (contextWindow == null || contextWindow <= 0) return null
    return when {
        contextWindow >= 1_000_000 -> {
            val tenths = (contextWindow + 50_000) / 100_000
            if (tenths % 10 == 0) "${tenths / 10}M" else "${tenths / 10}.${tenths % 10}M"
        }
        contextWindow >= 1_000 -> "${(contextWindow + 500) / 1_000}k"
        else -> contextWindow.toString()
    }
}

private fun resolveToolVerb(base: String, running: Boolean, isZh: Boolean): String? = when (base) {
    "read_file", "read", "view_file", "view_file_outline", "view_code_item", "cat" ->
        if (isZh) (if (running) "正在读取" else "读取") else (if (running) "Reading" else "Read")
    "edit_file", "replace_file_content", "multi_replace_file_content", "patch", "apply_patch", "edit" ->
        if (isZh) (if (running) "正在编辑" else "编辑") else (if (running) "Editing" else "Edited")
    "write_file", "write_to_file", "create_file", "write" ->
        if (isZh) (if (running) "正在写入" else "写入") else (if (running) "Writing" else "Wrote")
    "exec_command", "run_command", "bash", "shell", "terminal", "execute_command" ->
        if (isZh) (if (running) "正在运行" else "运行") else (if (running) "Running" else "Ran")
    "search", "grep", "grep_search", "find_by_name", "glob", "list_dir", "find_files" ->
        if (isZh) (if (running) "正在搜索" else "搜索") else (if (running) "Searching" else "Searched")
    else -> null
}

private fun isCommandTool(base: String): Boolean =
    base in setOf("exec_command", "run_command", "bash", "shell", "terminal", "execute_command")

private fun isFileTool(base: String): Boolean =
    base in setOf(
        "read_file", "read", "view_file", "view_file_outline", "view_code_item", "cat",
        "edit_file", "replace_file_content", "multi_replace_file_content", "patch", "apply_patch", "edit",
        "write_file", "write_to_file", "create_file", "write",
    )

private fun shortToolDisplayPath(path: String): String {
    val clean = path.trim().trimEnd('/', '\\')
    val idx = maxOf(clean.lastIndexOf('/'), clean.lastIndexOf('\\'))
    return if (idx in 0 until clean.lastIndex) clean.substring(idx + 1) else clean
}

private fun truncateSingleLine(text: String, maxChars: Int): String =
    if (text.length <= maxChars) text else text.take(maxChars - 1) + "…"
