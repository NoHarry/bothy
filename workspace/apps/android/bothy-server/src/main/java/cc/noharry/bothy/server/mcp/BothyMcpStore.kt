package cc.noharry.bothy.server.mcp

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpSecretsView
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.mcp.McpClientMessages
import cc.noharry.bothy.server.R
import java.io.File
import java.net.URI
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal const val DEBUG_MCP_PROVIDER_TOOLS_JSON = "tools_json"

/** Localized MCP probe/connection error messages for Settings & Connectors screens. */
internal class ScreenMcpMessages(private val context: Context) : McpClientMessages {
    override fun unreachable(detail: String): String =
        context.getString(R.string.mcp_problem_unreachable_plain) + if (detail.isNotBlank()) ": $detail" else ""

    override fun timedOut(seconds: Long): String = "Timed out after ${seconds}s"

    fun isNetwork(problem: String): Boolean {
        val lower = problem.lowercase()
        return "timed out" in lower || "timeout" in lower || "unreachable" in lower || "connect" in lower || "host" in lower
    }
}

@Serializable
internal data class StoredMcpSecret(
    val token: String = "",
    val headers: String = "",
    val query: Map<String, String> = emptyMap(),
)

/** Stores MCP server credentials under `noBackupFilesDir`, isolated from server listings. */
internal object McpSecrets {
    private const val FILE_NAME = "bothy-mcp-secrets.json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(context: Context, id: String): StoredMcpSecret = readAll(context)[id] ?: StoredMcpSecret()

    fun view(context: Context, id: String): McpSecretsView {
        val s = load(context, id)
        val headerCount = parseHeaders(s.headers).size
        return McpSecretsView(
            token = s.token.isNotBlank(),
            headers = headerCount,
            query = s.query.isNotEmpty(),
        )
    }

    fun requestHeaders(context: Context, id: String): Map<String, String> {
        val s = load(context, id)
        val headers = LinkedHashMap<String, String>()
        headers.putAll(parseHeaders(s.headers))
        if (s.token.isNotBlank() && headers.keys.none { it.equals("Authorization", ignoreCase = true) }) {
            headers["Authorization"] = "Bearer ${s.token.trim()}"
        }
        return headers
    }

    fun requestQuery(context: Context, id: String): Map<String, String> = load(context, id).query

    private fun parseHeaders(raw: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                if (key.isNotEmpty()) out[key] = value
            }
        }
        return out
    }

    fun save(context: Context, id: String, secret: StoredMcpSecret) {
        val all = readAll(context).toMutableMap()
        if (secret.token.isBlank() && secret.headers.isBlank() && secret.query.isEmpty()) all.remove(id) else all[id] = secret
        writeAll(context, all)
    }

    fun remove(context: Context, id: String) {
        val all = readAll(context).toMutableMap().apply { remove(id) }
        writeAll(context, all)
    }

    private fun readAll(context: Context): Map<String, StoredMcpSecret> {
        val file = File((context.applicationContext ?: context).noBackupFilesDir, FILE_NAME)
        if (!file.isFile) return emptyMap()
        return runCatching { json.decodeFromString(MapSerializer(String.serializer(), StoredMcpSecret.serializer()), file.readText()) }
            .onFailure { Log.w("BothyMcpSecrets", "failed reading secrets: ${it.javaClass.simpleName}") }
            .getOrDefault(emptyMap())
    }

    private fun writeAll(context: Context, map: Map<String, StoredMcpSecret>) {
        val dir = (context.applicationContext ?: context).noBackupFilesDir.apply { mkdirs() }
        val target = File(dir, FILE_NAME)
        val tmp = File(dir, "$FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(MapSerializer(String.serializer(), StoredMcpSecret.serializer()), map))
        if (!tmp.renameTo(target)) {
            target.writeText(tmp.readText())
            tmp.delete()
        }
    }
}

private const val MCP_PREFS = "app_server_mcp_servers"
private const val MCP_PROVIDER_PREFS = "app_server_mcp_provider_config"
private const val KEY_SERVERS = "servers"
private val mcpJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun loadMcpServers(context: Context): List<McpServer> {
    val raw = (context.applicationContext ?: context).getSharedPreferences(MCP_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_SERVERS, null) ?: return emptyList()
    return runCatching { mcpJson.decodeFromString(ListSerializer(McpServer.serializer()), raw) }.getOrDefault(emptyList())
}

internal fun loadMcpProviders(context: Context): List<McpProviderState> {
    val app = context.applicationContext ?: context
    val flags = app.getSharedPreferences(MCP_PROVIDER_PREFS, Context.MODE_PRIVATE)
    val fixed = listOf(
        McpProviderState(
            id = DEBUG_MCP_PROVIDER_TOOLS_JSON,
            label = "Tools JSON",
            enabled = flags.getBoolean("mcp_provider_$DEBUG_MCP_PROVIDER_TOOLS_JSON", false),
        ),
        McpProviderState(
            id = cc.noharry.agent.device.appserver.DEVICE_MEDIA_TOOL_SERVER,
            label = "Device Media",
            enabled = flags.getBoolean("mcp_provider_${cc.noharry.agent.device.appserver.DEVICE_MEDIA_TOOL_SERVER}", true),
        ),
        McpProviderState(
            id = cc.noharry.agent.device.appserver.DEVICE_CALENDAR_TOOL_SERVER,
            label = "Device Calendar",
            enabled = flags.getBoolean("mcp_provider_${cc.noharry.agent.device.appserver.DEVICE_CALENDAR_TOOL_SERVER}", false),
        ),
        McpProviderState(
            id = cc.noharry.agent.device.appserver.DEVICE_NOTIFICATIONS_TOOL_SERVER,
            label = "Device Notifications",
            enabled = flags.getBoolean("mcp_provider_${cc.noharry.agent.device.appserver.DEVICE_NOTIFICATIONS_TOOL_SERVER}", false),
        ),
    )
    val dynamic = loadMcpServers(app).map { s -> McpProviderState(id = s.id, label = s.label, enabled = s.enabled, server = s) }
    return fixed + dynamic
}

internal fun saveMcpServer(context: Context, draft: McpServerDraft): String? {
    val url = draft.url.trim()
    val parsed = runCatching { URI(url) }.getOrNull()
    if (parsed == null || parsed.scheme !in setOf("http", "https") || parsed.host.isNullOrBlank()) {
        return "Invalid MCP server URL"
    }
    val app = context.applicationContext ?: context
    val existing = loadMcpServers(app).toMutableList()
    val id = draft.id?.takeIf { it.isNotBlank() }
        ?: draft.preferredId?.takeIf { pref -> pref.isNotBlank() && existing.none { it.id == pref } }
        ?: draft.label.trim().lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_').ifBlank { "mcp" }
    val legacyFile = File(app.noBackupFilesDir, "mcp-secrets/$id.json")
    val hasIncomingSecret = draft.token.isNotBlank() || draft.headers.isNotBlank() || draft.query.isNotEmpty()
    if (legacyFile.isFile && !hasIncomingSecret && !draft.clearSecrets) {
        return "Re-enter credentials to bind this legacy MCP server to its origin"
    }
    val prior = existing.firstOrNull { it.id == id }
    val next = McpServer(id = id, label = draft.label.ifBlank { id }, kind = McpServerKind.HTTP, enabled = prior?.enabled ?: true, url = url)
    existing.removeAll { it.id == id }
    existing.add(next)
    writeMcpServers(app, existing)
    updateMcpSecrets(app, id, draft)
    if (legacyFile.isFile) legacyFile.delete()
    return null
}

internal fun setMcpServerEnabled(context: Context, id: String, enabled: Boolean) {
    val app = context.applicationContext ?: context
    val servers = loadMcpServers(app)
    if (servers.any { it.id == id }) {
        writeMcpServers(app, servers.map { if (it.id == id) it.copy(enabled = enabled) else it })
    } else {
        app.getSharedPreferences(MCP_PROVIDER_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("mcp_provider_$id", enabled).apply()
    }
}

internal fun deleteMcpServer(context: Context, id: String) {
    writeMcpServers(context, loadMcpServers(context).filterNot { it.id == id })
    McpSecrets.remove(context, id)
}

private fun updateMcpSecrets(context: Context, id: String, draft: McpServerDraft) {
    val prev = if (draft.clearSecrets) StoredMcpSecret() else McpSecrets.load(context, id)
    val next = StoredMcpSecret(
        token = draft.token.trim().ifEmpty { prev.token },
        headers = draft.headers.trim().ifEmpty { prev.headers },
        query = if (draft.query.isNotEmpty()) draft.query else prev.query,
    )
    McpSecrets.save(context, id, next)
}

private fun writeMcpServers(context: Context, servers: List<McpServer>) {
    val encoded = mcpJson.encodeToString(ListSerializer(McpServer.serializer()), servers)
    (context.applicationContext ?: context).getSharedPreferences(MCP_PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_SERVERS, encoded).apply()
}
