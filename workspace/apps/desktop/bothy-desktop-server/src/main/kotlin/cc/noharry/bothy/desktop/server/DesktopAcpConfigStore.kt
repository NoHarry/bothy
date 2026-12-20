package cc.noharry.bothy.desktop.server

import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentDto
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentSaveParams
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Resolved ACP external agent specification loaded from `~/.bothy/config.json` (`"acpAgents"`). */
internal data class ConfiguredAcpAgentSpec(
    val id: String,
    val label: String,
    val command: List<String>,
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val mode: String? = null,
    val enabled: Boolean = true,
) {
    override fun toString(): String = "ConfiguredAcpAgentSpec(id=$id, env=[REDACTED])"

    fun toPublicDto(): DesktopAcpAgentDto = DesktopAcpAgentDto(
        id = id,
        label = label.ifBlank { id },
        command = command,
        cwd = cwd,
        envKeys = env.keys.sorted(),
        mode = mode,
        enabled = enabled,
    )
}

/** Atomic JSON persistence for `~/.bothy/config.json`'s `"acpAgents"` section. */
internal object DesktopAcpConfigStore {
    private const val SECTION_KEY = "acpAgents"
    private val prettyJson = Json { prettyPrint = true }
    private val idSanitize = Regex("[^a-z0-9._-]+")

    fun listAgents(configFile: Path): List<ConfiguredAcpAgentSpec> {
        val root = runCatching { DesktopConfigLoader.readOptionalObject(configFile) }.getOrDefault(JsonObject(emptyMap()))
        val obj = root[SECTION_KEY] as? JsonObject ?: return emptyList()
        return obj.entries.mapNotNull { (rawId, el) -> parseAgentEntry(rawId, el as? JsonObject) }
    }

    fun findAgent(configFile: Path, id: String): ConfiguredAcpAgentSpec? =
        listAgents(configFile).firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    fun saveAgent(configFile: Path, params: DesktopAcpAgentSaveParams): ConfiguredAcpAgentSpec {
        val cleanId = sanitizeId(params.id.ifBlank { params.label })
        require(cleanId.isNotEmpty()) { "ACP agent id must contain alphanumeric characters." }
        val cleanCmd = params.command.map(String::trim).filter(String::isNotEmpty)
        require(cleanCmd.isNotEmpty()) { "ACP agent command must not be empty." }
        val existingRoot = runCatching { DesktopConfigLoader.readOptionalObject(configFile) }.getOrDefault(JsonObject(emptyMap()))
        val existingAgents = (existingRoot[SECTION_KEY] as? JsonObject).orEmpty()
        val prevSpec = parseAgentEntry(cleanId, existingAgents[cleanId] as? JsonObject)
        val mergedEnv = LinkedHashMap(prevSpec?.env.orEmpty()).apply {
            params.env.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) put(k.trim(), v.trim()) }
        }
        val spec = ConfiguredAcpAgentSpec(
            id = cleanId,
            label = params.label.trim().ifEmpty { cleanId },
            command = cleanCmd,
            cwd = params.cwd?.trim()?.takeIf { it.isNotEmpty() },
            env = mergedEnv,
            mode = params.mode?.trim()?.takeIf { it.isNotEmpty() },
            enabled = params.enabled,
        )
        val nextAgents = buildJsonObject {
            existingAgents.forEach { (k, v) -> if (!k.equals(cleanId, ignoreCase = true)) put(k, v) }
            put(cleanId, encodeAgentEntry(spec))
        }
        writeSectionAtomic(configFile, existingRoot, nextAgents)
        return spec
    }

    fun deleteAgent(configFile: Path, id: String): Boolean {
        val target = id.trim()
        if (target.isEmpty() || !Files.isRegularFile(configFile)) return false
        val existingRoot = DesktopConfigLoader.readOptionalObject(configFile)
        val existingAgents = (existingRoot[SECTION_KEY] as? JsonObject).orEmpty()
        if (existingAgents.keys.none { it.equals(target, ignoreCase = true) }) return false
        val nextAgents = buildJsonObject {
            existingAgents.forEach { (k, v) -> if (!k.equals(target, ignoreCase = true)) put(k, v) }
        }
        writeSectionAtomic(configFile, existingRoot, nextAgents)
        return true
    }

    fun serverCommandHint(workspaceRoot: Path): String =
        "bothy-desktop-server --acp --workspace ${workspaceRoot.toAbsolutePath()}"

    private fun parseAgentEntry(rawId: String, obj: JsonObject?): ConfiguredAcpAgentSpec? {
        if (obj == null) return null
        val id = rawId.trim().takeIf { it.isNotEmpty() } ?: return null
        val cmd = (obj["command"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .orEmpty()
        if (cmd.isEmpty()) return null
        val env = (obj["env"] as? JsonObject)
            ?.entries
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap(LinkedHashMap())
            .orEmpty()
        return ConfiguredAcpAgentSpec(
            id = id,
            label = (obj["label"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: id,
            command = cmd,
            cwd = (obj["cwd"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            env = env,
            mode = (obj["mode"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() },
            enabled = (obj["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true,
        )
    }

    private fun encodeAgentEntry(spec: ConfiguredAcpAgentSpec): JsonObject = buildJsonObject {
        put("label", spec.label)
        put("command", buildJsonArray { spec.command.forEach { add(JsonPrimitive(it)) } })
        spec.cwd?.let { put("cwd", it) }
        if (spec.env.isNotEmpty()) {
            putJsonObject("env") { spec.env.forEach { (k, v) -> put(k, v) } }
        }
        spec.mode?.let { put("mode", it) }
        put("enabled", spec.enabled)
    }

    private fun writeSectionAtomic(configFile: Path, existingRoot: JsonObject, nextAgents: JsonObject) {
        val merged = buildJsonObject {
            existingRoot.forEach { (k, v) -> if (k != SECTION_KEY) put(k, v) }
            if (nextAgents.isNotEmpty()) put(SECTION_KEY, nextAgents)
        }
        configFile.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        val tmp = configFile.resolveSibling(".tmp-${configFile.fileName}-${ProcessHandle.current().pid()}")
        Files.writeString(tmp, prettyJson.encodeToString(JsonObject.serializer(), merged) + "\n", StandardCharsets.UTF_8)
        runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp, configFile, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun sanitizeId(raw: String): String =
        raw.trim().lowercase().replace(idSanitize, "-").trim('-', '.')
}
