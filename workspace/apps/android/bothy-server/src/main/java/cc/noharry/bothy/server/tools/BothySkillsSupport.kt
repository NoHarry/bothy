package cc.noharry.bothy.server.tools

import android.content.Context
import androidx.annotation.StringRes
import cc.noharry.agent.appserver.protocol.DEFAULT_SUBAGENT_LOOKUPS
import cc.noharry.agent.appserver.protocol.RuntimeSkillView
import cc.noharry.agent.appserver.protocol.SubagentKindView
import cc.noharry.agent.appserver.protocol.SubagentSettingsView
import cc.noharry.agent.appserver.protocol.SubagentToolKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

internal typealias SubagentToolGroup = SubagentToolKind

internal val DEFAULT_SUBAGENT_TOOLS: Set<SubagentToolGroup> = setOf(
    SubagentToolGroup.SEARCH,
    SubagentToolGroup.FETCH,
    SubagentToolGroup.READ,
    SubagentToolGroup.TODO,
    SubagentToolGroup.SERVICES,
)

internal data class RuntimeSkill(
    val id: String,
    val label: String,
    val description: String,
    val assetPath: String,
    val enabled: Boolean = true,
    val preload: Boolean = false,
    val systemPrompt: Boolean = false,
    val manifestPath: String? = null,
    val mainAgentOnly: Boolean = false,
    val requiresSection: String? = null,
    val requiresToolServer: String? = null,
    val custom: Boolean = false,
) {
    fun toView(): RuntimeSkillView = RuntimeSkillView(id, label, description, enabled, custom)
}

internal data class SubagentKind(
    val id: String,
    @StringRes val labelRes: Int,
    val description: String,
    val assetPath: String,
    val maxLookups: Int = DEFAULT_SUBAGENT_LOOKUPS,
    val searchApi: Boolean? = null,
    val enabled: Boolean = true,
    val tools: Set<SubagentToolGroup> = DEFAULT_SUBAGENT_TOOLS,
    val requiresWebLookup: Boolean = false,
    val reportClosing: String = "",
) {
    fun toView(context: Context): SubagentKindView = SubagentKindView(
        id = id,
        label = context.getString(labelRes),
        description = description,
        maxLookups = maxLookups,
        searchApi = searchApi,
        enabled = enabled,
        tools = tools,
        requiresWebLookup = requiresWebLookup,
        defaultTools = tools,
        defaultLookups = maxLookups,
    )
}

@Serializable
internal data class SubagentSettings(
    val allowDeviceControl: Boolean = false,
    val model: String = "",
    val enabled: Boolean = true,
    val searchApi: Boolean = false,
) {
    fun toView(): SubagentSettingsView = SubagentSettingsView(allowDeviceControl, model, enabled, searchApi)
}

@Serializable
private data class SavedKindOverride(
    val enabled: Boolean = true,
    val tools: Set<SubagentToolGroup> = emptySet(),
    val maxLookups: Int = DEFAULT_SUBAGENT_LOOKUPS,
)

private const val SUBAGENT_PREFS = "app_server_subagents"
private const val KEY_SETTINGS = "settings_json"
private const val KEY_KINDS = "kinds_json"
private val subagentJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun loadSubagentSettings(context: Context): SubagentSettings {
    val prefs = (context.applicationContext ?: context).getSharedPreferences(SUBAGENT_PREFS, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_SETTINGS, null)
    if (raw != null) {
        return runCatching { subagentJson.decodeFromString(SubagentSettings.serializer(), raw) }.getOrDefault(SubagentSettings())
    }
    return SubagentSettings(
        allowDeviceControl = prefs.getBoolean("allow_device_control", false),
        model = prefs.getString("model", "").orEmpty(),
        enabled = prefs.getBoolean("enabled", true),
        searchApi = prefs.getBoolean("search_api", false),
    )
}

internal fun saveSubagentSettings(context: Context, settings: SubagentSettings) {
    val encoded = subagentJson.encodeToString(SubagentSettings.serializer(), settings)
    (context.applicationContext ?: context).getSharedPreferences(SUBAGENT_PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_SETTINGS, encoded).apply()
}

internal fun loadSubagentKinds(context: Context, defaults: List<SubagentKind> = BOTHY_SUBAGENT_KINDS): List<SubagentKind> {
    val raw = (context.applicationContext ?: context).getSharedPreferences(SUBAGENT_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_KINDS, null) ?: return defaults
    val saved = runCatching {
        subagentJson.decodeFromString(MapSerializer(String.serializer(), SavedKindOverride.serializer()), raw)
    }.getOrDefault(emptyMap())
    return defaults.map { kind ->
        val over = saved[kind.id] ?: return@map kind
        kind.copy(
            enabled = over.enabled,
            tools = over.tools.ifEmpty { kind.tools },
            maxLookups = over.maxLookups.coerceAtLeast(1),
        )
    }
}

internal fun saveSubagentKind(
    context: Context,
    id: String,
    enabled: Boolean? = null,
    tools: Set<SubagentToolGroup>? = null,
    maxLookups: Int? = null,
) {
    val prefs = (context.applicationContext ?: context).getSharedPreferences(SUBAGENT_PREFS, Context.MODE_PRIVATE)
    val current = prefs.getString(KEY_KINDS, null)?.let { raw ->
        runCatching { subagentJson.decodeFromString(MapSerializer(String.serializer(), SavedKindOverride.serializer()), raw) }.getOrNull()
    }.orEmpty().toMutableMap()
    val base = BOTHY_SUBAGENT_KINDS.firstOrNull { it.id == id }
    val prior = current[id] ?: SavedKindOverride(base?.enabled ?: true, base?.tools.orEmpty(), base?.maxLookups ?: DEFAULT_SUBAGENT_LOOKUPS)
    current[id] = prior.copy(
        enabled = enabled ?: prior.enabled,
        tools = tools ?: prior.tools,
        maxLookups = maxLookups ?: prior.maxLookups,
    )
    prefs.edit().putString(KEY_KINDS, subagentJson.encodeToString(MapSerializer(String.serializer(), SavedKindOverride.serializer()), current)).apply()
}

/** Whether [toolName] places an order, pays, books, or submits an irreversible financial transaction. */
internal fun isTransaction(toolName: String): Boolean {
    val lower = toolName.substringAfterLast("__").lowercase()
    return TRANSACTION_KEYWORDS.any { lower.contains(it) } && PREVIEW_KEYWORDS.none { lower.contains(it) }
}

/** Whether [toolName] belongs to a remote/external service MCP provider. */
internal fun isServiceTool(toolName: String): Boolean =
    toolName.startsWith("mcp__") &&
        !toolName.startsWith("mcp__tools_json__") &&
        !toolName.startsWith("mcp__app_ui__")

/** Captures the latest prompt metadata for diagnostics and tool catalog checks. */
internal object LastPrompt {
    @Volatile
    var text: String = ""
}

/** Keeps `<!-- sec -->...<!-- /sec -->` when `sec in active` and `<!-- no-sec -->...<!-- /no-sec -->` when not. */
internal fun String.withSections(active: Set<String>): String {
    var out = replace("\r\n", "\n")
    out = SECTION_BLOCK_RE.replace(out) { m ->
        val negated = m.groupValues[1].isNotEmpty()
        val name = m.groupValues[2]
        val body = m.groupValues[3]
        val keep = if (negated) name !in active else name in active
        if (keep) body.trim('\n') else ""
    }
    return out.replace(Regex("\n{3,}"), "\n\n").trim()
}

private val SECTION_BLOCK_RE = Regex("<!--\\s*(no-|)([a-zA-Z0-9_:-]+)\\s*-->([\\s\\S]*?)<!--\\s*/\\1\\2\\s*-->")

private val TRANSACTION_KEYWORDS = listOf("create_order", "createorder", "place_order", "placeorder", "pay", "checkout", "purchase", "book_ride", "submit_order")
private val PREVIEW_KEYWORDS = listOf("preview", "estimate", "quote", "check", "query", "list", "get", "search")
