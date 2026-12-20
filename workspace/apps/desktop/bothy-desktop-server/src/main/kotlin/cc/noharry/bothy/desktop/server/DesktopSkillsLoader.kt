@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.kit.skills.HostSkill
import cc.noharry.agent.kit.skills.SkillRegistry
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal data class DiscoveredDesktopSkill(
    val name: String,
    val rawDescription: String,
    val promptDescription: String,
    val scenes: List<String>,
    val scope: String,
    val displayPath: String,
    val realSkillDir: Path,
    val realSkillFile: Path,
    val skillMd: String,
) {
    fun toHostSkill(): HostSkill =
        HostSkill(name = name, description = promptDescription, scenes = scenes, skillMd = skillMd)

    fun toDto(): DesktopSkillItemDto =
        DesktopSkillItemDto(name = name, description = rawDescription, scope = scope, path = displayPath)
}

/**
 * Discovers `SKILL.md` definitions across workspace ancestor chain (`$CWD` up to Git repo root,
 * scanning `.bothy/skills`, `.claude/skills`, `.agents/skills` per level) and global user roots
 * (`<bothyHome>/skills`, `<userHome>/.claude/skills`, `<userHome>/.agents/skills`) with
 * controlled symlink support for symlinked skill directories.
 */
internal object DesktopSkillsLoader {
    internal const val MAX_SKILL_MD_BYTES = 64 * 1024
    private const val FRONTMATTER_MARKER = "---\n"
    private const val FRONTMATTER_END_MARKER = "\n---"
    private val SKILL_DIR_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val WORKSPACE_SKILL_ROOTS = listOf(".bothy/skills", ".claude/skills", ".agents/skills")

    fun buildRegistry(
        bothyHome: Path,
        pathGuard: WorkspacePathGuard,
        userHome: Path = DesktopConfigLoader.userHome(),
    ): SkillRegistry = SkillRegistry(hostSkills = discoverHostSkills(bothyHome, pathGuard, userHome))

    fun discoverHostSkills(
        bothyHome: Path,
        pathGuard: WorkspacePathGuard,
        userHome: Path = DesktopConfigLoader.userHome(),
    ): List<HostSkill> = discoverSkills(bothyHome, pathGuard, userHome).map { it.toHostSkill() }

    fun discoverSkills(
        bothyHome: Path,
        pathGuard: WorkspacePathGuard,
        userHome: Path = DesktopConfigLoader.userHome(),
    ): List<DiscoveredDesktopSkill> {
        val seenNames = LinkedHashSet<String>()
        val scannedRoots = LinkedHashSet<Path>()
        val result = mutableListOf<DiscoveredDesktopSkill>()
        val cwd = pathGuard.canonicalRoot
        for (dir in ancestorDirsCwdToGitRoot(cwd)) {
            val prefix = if (dir == cwd) "" else cwd.relativize(dir).toString().replace('\\', '/') + "/"
            for (relRoot in WORKSPACE_SKILL_ROOTS) {
                val rootDir = dir.resolve(relRoot).normalize()
                collectFromRoot(rootDir, "workspace", "$prefix$relRoot", scannedRoots, seenNames, result)
            }
        }
        val globalRoots = listOf(
            bothyHome.resolve("skills").normalize() to "~/.bothy/skills",
            userHome.resolve(".claude").resolve("skills").normalize() to "~/.claude/skills",
            userHome.resolve(".agents").resolve("skills").normalize() to "~/.agents/skills",
        )
        for ((rootDir, displayPrefix) in globalRoots) {
            collectFromRoot(rootDir, "global", displayPrefix, scannedRoots, seenNames, result)
        }
        return result
    }

    internal fun findGitRepoRoot(startDir: Path): Path? {
        var cur: Path? = runCatching { startDir.toRealPath().normalize() }
            .getOrElse { startDir.toAbsolutePath().normalize() }
        while (cur != null) {
            if (Files.exists(cur.resolve(".git"))) return cur
            cur = cur.parent
        }
        return null
    }

    internal fun ancestorDirsCwdToGitRoot(cwd: Path): List<Path> {
        val canonicalCwd = runCatching { cwd.toRealPath().normalize() }
            .getOrElse { cwd.toAbsolutePath().normalize() }
        val gitRoot = findGitRepoRoot(canonicalCwd) ?: return listOf(canonicalCwd)
        val out = mutableListOf<Path>()
        var cur: Path? = canonicalCwd
        while (cur != null) {
            out.add(cur)
            if (cur == gitRoot) break
            cur = cur.parent
        }
        return out
    }

    internal fun readValidatedSkillFile(realSkillDir: Path, candidateSkillFile: Path): Pair<Path, String>? = runCatching {
        if (!Files.isRegularFile(candidateSkillFile)) return@runCatching null
        val realSkillFile = candidateSkillFile.toRealPath().normalize()
        if (!Files.isRegularFile(realSkillFile)) return@runCatching null
        if (!realSkillFile.startsWith(realSkillDir)) return@runCatching null
        if (Files.size(realSkillFile) > MAX_SKILL_MD_BYTES) return@runCatching null
        realSkillFile to DesktopConfigLoader.readTextStripBom(realSkillFile)
    }.getOrNull()

    private fun collectFromRoot(
        skillsRootDir: Path,
        scope: String,
        displayPrefix: String,
        scannedRoots: MutableSet<Path>,
        seenNames: MutableSet<String>,
        out: MutableList<DiscoveredDesktopSkill>,
    ) {
        if (!Files.isDirectory(skillsRootDir)) return
        val realRoot = runCatching { skillsRootDir.toRealPath().normalize() }.getOrNull() ?: return
        if (!scannedRoots.add(realRoot)) return
        for (dirName in listChildDirNames(realRoot)) {
            val skill = loadSkillDir(realRoot.resolve(dirName), dirName, scope, "$displayPrefix/$dirName/SKILL.md")
                ?: continue
            if (seenNames.add(skill.name.lowercase())) out += skill
        }
    }

    private fun loadSkillDir(
        skillDirCandidate: Path,
        dirName: String,
        scope: String,
        displayPath: String,
    ): DiscoveredDesktopSkill? {
        val realSkillDir = runCatching { skillDirCandidate.toRealPath().normalize() }.getOrNull() ?: return null
        if (!Files.isDirectory(realSkillDir)) return null
        val (realSkillFile, rawText) = readValidatedSkillFile(realSkillDir, realSkillDir.resolve("SKILL.md"))
            ?: return null
        return parseSkill(dirName, rawText, scope, displayPath, realSkillDir, realSkillFile)
    }

    private fun listChildDirNames(root: Path): List<String> = runCatching {
        Files.list(root).use { stream ->
            stream
                .filter { Files.isDirectory(it) }
                .map { it.fileName?.toString().orEmpty() }
                .filter { SKILL_DIR_NAME_REGEX.matches(it) }
                .sorted()
                .toList()
        }
    }.getOrDefault(emptyList())

    private fun parseSkill(
        dirName: String,
        rawText: String,
        scope: String,
        displayPath: String,
        realSkillDir: Path,
        realSkillFile: Path,
    ): DiscoveredDesktopSkill? {
        val normalized = rawText.removePrefix("\uFEFF").replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return null
        val fm = parseFrontmatter(normalized)
        val name = fm["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: dirName
        val rawDesc = fm["description"]?.trim()?.takeIf { it.isNotEmpty() } ?: "Skill at $displayPath"
        val promptDesc = if (displayPath in rawDesc) rawDesc else "$rawDesc ($displayPath)"
        val scenes = parseScenes(fm["scenes"])
        return DiscoveredDesktopSkill(
            name = name,
            rawDescription = rawDesc,
            promptDescription = promptDesc,
            scenes = scenes,
            scope = scope,
            displayPath = displayPath,
            realSkillDir = realSkillDir,
            realSkillFile = realSkillFile,
            skillMd = normalized,
        )
    }

    private fun parseFrontmatter(markdown: String): Map<String, String> {
        if (!markdown.startsWith(FRONTMATTER_MARKER)) return emptyMap()
        val end = markdown.indexOf(FRONTMATTER_END_MARKER, startIndex = FRONTMATTER_MARKER.length)
        if (end <= 0) return emptyMap()
        return markdown.substring(FRONTMATTER_MARKER.length, end)
            .lineSequence()
            .filter { line -> line.isNotEmpty() && !line.first().isWhitespace() }
            .mapNotNull { line ->
                val sep = line.indexOf(':')
                if (sep < 0) return@mapNotNull null
                val key = line.substring(0, sep).trim()
                val value = line.substring(sep + 1).trim().unquote()
                key.takeIf { it.isNotBlank() }?.let { it to value }
            }
            .toMap()
    }

    private fun String.unquote(): String =
        if (length >= 2 && (first() == '"' || first() == '\'') && last() == first()) substring(1, length - 1) else trim('"')

    private fun parseScenes(raw: String?): List<String> =
        raw.orEmpty().trim('[', ']').split(',').map { it.trim().trim('"', '\'') }.filter { it.isNotBlank() }
}

/**
 * Session-scoped skill snapshot manager:
 * - Caches a frozen [SkillRegistry] per `sessionId` so repeated turns in the same session get a
 *   byte-identical `## Available Skills` prefix (100% Prompt Cache safe).
 * - Automatically discovers newly added/edited skills on disk for new sessions and on `refresh = true`.
 * - Reads live `SKILL.md` content from disk when `read_skill` is invoked.
 */
internal class DesktopSkillManager(
    private val bothyHome: Path,
    private val pathGuard: WorkspacePathGuard,
    private val userHome: Path = DesktopConfigLoader.userHome(),
) {
    private data class SessionSnapshot(
        val skills: List<DiscoveredDesktopSkill>,
        val registry: SkillRegistry,
    )

    internal sealed interface ReadOutcome {
        data class Found(val name: String, val content: String) : ReadOutcome
        data class NotFound(val available: List<String>) : ReadOutcome
    }

    private val sessionSnapshots = ConcurrentHashMap<String, SessionSnapshot>()
    @Volatile
    private var latestDiscovered: List<DiscoveredDesktopSkill> = discoverNow()

    fun currentRegistry(): SkillRegistry = SkillRegistry(hostSkills = latestDiscovered.map { it.toHostSkill() })

    fun listSkills(refresh: Boolean = false): List<DesktopSkillItemDto> {
        if (refresh) sessionSnapshots.clear()
        val fresh = discoverNow()
        latestDiscovered = fresh
        return fresh.map { it.toDto() }
    }

    fun asContextContributor(): ContextContributor = ContextContributor { request ->
        val snap = sessionSnapshots.computeIfAbsent(request.sessionId.value) { buildSnapshot() }
        snap.registry.asContextContributor(request.scene).contribute(request)
    }

    fun readSkillForSession(sessionId: String, name: String): ReadOutcome {
        val snapSkills = sessionSnapshots[sessionId]?.skills
        val fromSnap = snapSkills?.let { findByName(it, name) }
        if (fromSnap != null) {
            val live = readCurrentDiskContent(fromSnap)
            if (live != null) return ReadOutcome.Found(fromSnap.name, live)
        }
        val fresh = discoverNow().also { latestDiscovered = it }
        val fromFresh = findByName(fresh, name)
        if (fromFresh != null) {
            val live = readCurrentDiskContent(fromFresh) ?: fromFresh.skillMd
            return ReadOutcome.Found(fromFresh.name, live)
        }
        val available = (snapSkills ?: fresh).map { it.name }.distinct()
        return ReadOutcome.NotFound(available)
    }

    fun clearSessionTree(treeId: String) {
        if (treeId.isBlank()) return
        sessionSnapshots.remove(treeId)
        val prefix = "$treeId:"
        sessionSnapshots.keys.removeIf { it.startsWith(prefix) }
    }

    fun clearAll() {
        sessionSnapshots.clear()
    }

    private fun buildSnapshot(): SessionSnapshot {
        val discovered = discoverNow()
        latestDiscovered = discovered
        return SessionSnapshot(discovered, SkillRegistry(hostSkills = discovered.map { it.toHostSkill() }))
    }

    private fun discoverNow(): List<DiscoveredDesktopSkill> =
        DesktopSkillsLoader.discoverSkills(bothyHome, pathGuard, userHome)

    private fun findByName(list: List<DiscoveredDesktopSkill>, name: String): DiscoveredDesktopSkill? =
        list.firstOrNull { it.name == name } ?: list.firstOrNull { it.name.equals(name, ignoreCase = true) }

    private fun readCurrentDiskContent(skill: DiscoveredDesktopSkill): String? =
        DesktopSkillsLoader.readValidatedSkillFile(skill.realSkillDir, skill.realSkillFile)
            ?.second
            ?.removePrefix("\uFEFF")
            ?.replace("\r\n", "\n")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
}

/** Read-only `read_skill` tool loading live `SKILL.md` instructions via [DesktopSkillManager] or [SkillRegistry]. */
internal class DesktopSkillToolProvider private constructor(
    private val manager: DesktopSkillManager?,
    private val fallbackRegistry: SkillRegistry?,
) : ToolProvider {
    constructor(manager: DesktopSkillManager) : this(manager = manager, fallbackRegistry = null)
    constructor(registry: SkillRegistry) : this(manager = null, fallbackRegistry = registry)

    override val providerId: String = PROVIDER_ID
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(16)

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = when {
        manager != null -> listOf(DESCRIPTOR)
        fallbackRegistry != null && fallbackRegistry.catalog().skills.isNotEmpty() -> listOf(DESCRIPTOR)
        else -> emptyList()
    }

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != TOOL_READ_SKILL) return fail("UNKNOWN_TOOL", "Unknown skill tool '$toolName'.")
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return fail("INVALID_ARGUMENTS", "Arguments must be a JSON object.")
        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return fail("MISSING_NAME", "'name' is required.")
        return if (manager != null) {
            handleManagedRead(context.sessionId, name)
        } else {
            handleLegacyRegistryRead(name)
        }
    }

    private fun handleManagedRead(sessionId: String, name: String): ToolCallResult =
        when (val outcome = manager!!.readSkillForSession(sessionId, name)) {
            is DesktopSkillManager.ReadOutcome.Found -> okSkill(outcome.name, outcome.content)
            is DesktopSkillManager.ReadOutcome.NotFound -> notFound(name, outcome.available)
        }

    private suspend fun handleLegacyRegistryRead(name: String): ToolCallResult {
        val reg = fallbackRegistry ?: return notFound(name, emptyList())
        val content = reg.skillContent(name) ?: return notFound(name, reg.catalog().skills.map { it.name })
        return okSkill(name, content)
    }

    private fun okSkill(name: String, content: String): ToolCallResult = ToolCallResult(
        success = true,
        resultJson = buildJsonObject { put("ok", true); put("name", name); put("content", content) }.toString(),
        outcomeKind = ToolOutcomeKind.COMPLETED,
    )

    private fun notFound(name: String, available: List<String>): ToolCallResult {
        val json = buildJsonObject {
            put("ok", false)
            put("code", "SKILL_NOT_FOUND")
            put("message", "Unknown skill '$name'.")
            put("available", buildJsonArray { available.forEach { add(JsonPrimitive(it)) } })
        }.toString()
        return ToolCallResult(false, json, outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED)
    }

    private fun fail(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    companion object {
        const val PROVIDER_ID: String = "desktop_skills"
        const val TOOL_READ_SKILL: String = "read_skill"

        private val DESCRIPTOR = ToolDescriptor(
            name = TOOL_READ_SKILL,
            description = "Load the full SKILL.md instructions for an available skill by name (workspace, ancestor, and global ~/.bothy, ~/.claude, ~/.agents skills).",
            inputSchemaJson = """{"type":"object","properties":{"name":{"type":"string","minLength":1}},"required":["name"],"additionalProperties":false}""",
            effectKind = "READ_ONLY",
        )
    }
}
