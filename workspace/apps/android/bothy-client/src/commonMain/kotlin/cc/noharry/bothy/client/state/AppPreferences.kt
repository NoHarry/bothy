package cc.noharry.bothy.client.state

import cc.noharry.bothy.client.transport.DEFAULT_TCP_HOST
import cc.noharry.bothy.client.transport.DEFAULT_TCP_PORT
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Theme appearance preference for the client UI. */
enum class AppThemeMode(val wire: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark"),
    ;

    companion object {
        fun fromWire(value: String?): AppThemeMode =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: SYSTEM
    }
}

/** Language preference for the client UI (`system`, `zh`, `en`). */
enum class AppLanguage(val wire: String, val languageCode: String?) {
    SYSTEM("system", null),
    ZH("zh", "zh"),
    EN("en", "en"),
    ;

    companion object {
        fun fromWire(value: String?): AppLanguage =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: SYSTEM
    }
}

/** Transport mode for connecting to embedded vs remote TCP Bothy servers. */
enum class TransportKind(val wire: String) {
    EMBEDDED("embedded"),
    TCP("tcp"),
    ;

    companion object {
        fun fromWire(value: String?): TransportKind =
            if (value.equals("tcp", ignoreCase = true)) TCP else EMBEDDED
    }
}

/** Per-model catalog entry persisted locally per provider (enabled toggle & capability metadata). */
@Serializable
data class ConfiguredModelMeta(
    val id: String,
    val enabled: Boolean = true,
    val contextWindow: Int? = null,
    val supportsImages: Boolean? = null,
    val supportsReasoning: Boolean? = null,
)

/** Immutable snapshot of client-only UI preferences (never stores secrets or conversation logs). */
data class AppPreferencesSnapshot(
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val transportKind: TransportKind = TransportKind.EMBEDDED,
    val tcpHost: String = DEFAULT_TCP_HOST,
    val tcpPort: Int = DEFAULT_TCP_PORT,
    val lastThreadId: String? = null,
    val lastModel: String? = null,
    val workspaces: List<String> = emptyList(),
    val activeWorkspace: String = "",
    val pinnedSessionIds: Set<String> = emptySet(),
    val providerModelCatalogs: Map<String, List<ConfiguredModelMeta>> = emptyMap(),
)

/** Minimal platform key-value backing store for [AppPreferences]. */
interface PreferencesStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getInt(key: String): Int?
    fun putInt(key: String, value: Int)
    fun remove(key: String)
}

/** In-memory [PreferencesStorage] for unit tests and uninitialized hosts. */
class InMemoryPreferencesStorage : PreferencesStorage {
    private val strings = mutableMapOf<String, String>()
    private val ints = mutableMapOf<String, Int>()

    override fun getString(key: String): String? = strings[key]
    override fun putString(key: String, value: String) {
        strings[key] = value
    }

    override fun getInt(key: String): Int? = ints[key]
    override fun putInt(key: String, value: Int) {
        ints[key] = value
    }

    override fun remove(key: String) {
        strings.remove(key)
        ints.remove(key)
    }
}

/** Creates the default platform-backed [PreferencesStorage] (SharedPreferences / NSUserDefaults / Java Preferences). */
expect fun createPlatformPreferencesStorage(): PreferencesStorage

/**
 * Persists UI-only preferences (`themeMode`, `language`, remote host/port, last selected thread/model).
 * Never stores conversation state, API keys, or server data.
 */
class AppPreferences(
    private val storage: PreferencesStorage = createPlatformPreferencesStorage(),
    initial: AppPreferencesSnapshot = AppPreferencesSnapshot(),
) {
    private val mutationMutex = Mutex()
    private val stateFlow = MutableStateFlow(initial)
    val state: StateFlow<AppPreferencesSnapshot> = stateFlow.asStateFlow()

    val current: AppPreferencesSnapshot get() = stateFlow.value
    val themeMode: AppThemeMode get() = current.themeMode
    val language: AppLanguage get() = current.language
    val transportKind: TransportKind get() = current.transportKind
    val tcpHost: String get() = current.tcpHost
    val tcpPort: Int get() = current.tcpPort
    val lastThreadId: String? get() = current.lastThreadId
    val lastModel: String? get() = current.lastModel
    val workspaces: List<String> get() = current.workspaces
    val activeWorkspace: String get() = current.activeWorkspace
    val pinnedSessionIds: Set<String> get() = current.pinnedSessionIds
    val providerModelCatalogs: Map<String, List<ConfiguredModelMeta>> get() = current.providerModelCatalogs

    /** Loads persisted preferences safely, falling back to defaults if platform storage fails. */
    fun load() {
        try {
            val savedHost = storage.getString(KEY_TCP_HOST)?.trim().takeUnless { it.isNullOrEmpty() }
                ?: DEFAULT_TCP_HOST
            val savedPort = storage.getInt(KEY_TCP_PORT)?.takeIf { it in 1..65535 } ?: DEFAULT_TCP_PORT
            val (loadedWorkspaces, loadedActive) = loadWorkspaces()
            stateFlow.value = AppPreferencesSnapshot(
                themeMode = AppThemeMode.fromWire(storage.getString(KEY_THEME)),
                language = AppLanguage.fromWire(storage.getString(KEY_LANGUAGE)),
                transportKind = TransportKind.fromWire(storage.getString(KEY_TRANSPORT)),
                tcpHost = savedHost,
                tcpPort = savedPort,
                lastThreadId = storage.getString(KEY_LAST_THREAD)?.takeIf { it.isNotBlank() },
                lastModel = storage.getString(KEY_LAST_MODEL)?.takeIf { it.isNotBlank() },
                workspaces = loadedWorkspaces,
                activeWorkspace = loadedActive,
                pinnedSessionIds = loadPinnedSessions(),
                providerModelCatalogs = loadProviderModelCatalogs(),
            )
        } catch (_: Throwable) {
            // Fall back safely to current defaults when platform preferences storage is unavailable.
        }
    }

    fun setThemeMode(mode: AppThemeMode) {
        if (current.themeMode == mode) return
        stateFlow.value = current.copy(themeMode = mode)
        runCatching { storage.putString(KEY_THEME, mode.wire) }
    }

    fun setLanguage(language: AppLanguage) {
        if (current.language == language) return
        stateFlow.value = current.copy(language = language)
        runCatching { storage.putString(KEY_LANGUAGE, language.wire) }
    }

    fun setTransportConfig(kind: TransportKind, host: String? = null, port: Int? = null) {
        val nextHost = host?.trim()?.takeIf { it.isNotEmpty() } ?: current.tcpHost
        val nextPort = port?.takeIf { it in 1..65535 } ?: current.tcpPort
        stateFlow.value = current.copy(transportKind = kind, tcpHost = nextHost, tcpPort = nextPort)
        runCatching {
            storage.putString(KEY_TRANSPORT, kind.wire)
            storage.putString(KEY_TCP_HOST, nextHost)
            storage.putInt(KEY_TCP_PORT, nextPort)
        }
    }

    fun setLastThreadId(threadId: String?) {
        val normalized = threadId?.trim()?.takeIf { it.isNotEmpty() }
        if (current.lastThreadId == normalized) return
        stateFlow.value = current.copy(lastThreadId = normalized)
        runCatching {
            if (normalized == null) storage.remove(KEY_LAST_THREAD) else storage.putString(KEY_LAST_THREAD, normalized)
        }
    }

    fun setLastModel(model: String?) {
        val normalized = model?.trim()?.takeIf { it.isNotEmpty() }
        if (current.lastModel == normalized) return
        stateFlow.value = current.copy(lastModel = normalized)
        runCatching {
            if (normalized == null) storage.remove(KEY_LAST_MODEL) else storage.putString(KEY_LAST_MODEL, normalized)
        }
    }

    /** Adds [path] to persisted workspaces (deduplicated, moved to front) and activates it if none is active. */
    suspend fun addWorkspace(path: String) {
        val normalized = normalizeWorkspacePath(path)
        if (normalized.isEmpty()) return
        mutationMutex.withLock {
            val nextWorkspaces = listOf(normalized) + current.workspaces.filterNot { it == normalized }
            val nextActive = current.activeWorkspace.ifEmpty { normalized }
            if (nextWorkspaces == current.workspaces && nextActive == current.activeWorkspace) return
            stateFlow.value = current.copy(workspaces = nextWorkspaces, activeWorkspace = nextActive)
            persistWorkspaces(nextWorkspaces, nextActive)
        }
    }

    /** Removes [path] from persisted workspaces, promoting the next workspace if [path] was active. */
    suspend fun removeWorkspace(path: String) {
        val normalized = normalizeWorkspacePath(path)
        if (normalized.isEmpty()) return
        mutationMutex.withLock {
            val nextWorkspaces = current.workspaces.filterNot { it == normalized }
            val nextActive = if (current.activeWorkspace == normalized) {
                nextWorkspaces.firstOrNull().orEmpty()
            } else {
                current.activeWorkspace
            }
            if (nextWorkspaces == current.workspaces && nextActive == current.activeWorkspace) return
            stateFlow.value = current.copy(workspaces = nextWorkspaces, activeWorkspace = nextActive)
            persistWorkspaces(nextWorkspaces, nextActive)
        }
    }

    /** Sets [path] as the active workspace, ensuring it is persisted in [workspaces]. */
    suspend fun setActiveWorkspace(path: String) {
        val normalized = normalizeWorkspacePath(path)
        if (normalized.isEmpty()) return
        mutationMutex.withLock {
            val nextWorkspaces = if (normalized in current.workspaces) {
                current.workspaces
            } else {
                listOf(normalized) + current.workspaces
            }
            if (current.activeWorkspace == normalized && nextWorkspaces == current.workspaces) return
            stateFlow.value = current.copy(workspaces = nextWorkspaces, activeWorkspace = normalized)
            persistWorkspaces(nextWorkspaces, normalized)
        }
    }

    /** Toggles whether [sessionId] is pinned in the local thread sidebar. */
    suspend fun togglePinnedSession(sessionId: String) {
        val normalized = sessionId.trim()
        if (normalized.isEmpty()) return
        mutationMutex.withLock {
            val nextPinned = LinkedHashSet(current.pinnedSessionIds)
            if (!nextPinned.remove(normalized)) nextPinned.add(normalized)
            stateFlow.value = current.copy(pinnedSessionIds = nextPinned)
            persistPinnedSessions(nextPinned)
        }
    }

    /** Replaces the persisted model catalog for [providerId] (removing the entry when [models] is empty). */
    suspend fun setProviderModelCatalog(providerId: String, models: List<ConfiguredModelMeta>) {
        val pid = providerId.trim()
        if (pid.isEmpty()) return
        val normalized = normalizeConfiguredModels(models)
        mutationMutex.withLock {
            val nextCatalogs = LinkedHashMap(current.providerModelCatalogs)
            if (normalized.isEmpty()) nextCatalogs.remove(pid) else nextCatalogs[pid] = normalized
            if (nextCatalogs == current.providerModelCatalogs) return
            stateFlow.value = current.copy(providerModelCatalogs = nextCatalogs)
            persistProviderModelCatalogs(nextCatalogs)
        }
    }

    /** Inserts or updates a single model metadata entry for [providerId], preserving list order. */
    suspend fun upsertProviderModel(providerId: String, meta: ConfiguredModelMeta) {
        val pid = providerId.trim()
        val normalized = normalizeConfiguredModel(meta) ?: return
        if (pid.isEmpty()) return
        mutationMutex.withLock {
            val existing = current.providerModelCatalogs[pid].orEmpty()
            val updated = if (existing.any { it.id == normalized.id }) {
                existing.map { if (it.id == normalized.id) normalized else it }
            } else {
                existing + normalized
            }
            val nextCatalogs = LinkedHashMap(current.providerModelCatalogs)
            nextCatalogs[pid] = updated
            if (nextCatalogs == current.providerModelCatalogs) return
            stateFlow.value = current.copy(providerModelCatalogs = nextCatalogs)
            persistProviderModelCatalogs(nextCatalogs)
        }
    }

    /** Toggles whether [modelId] is enabled for [providerId], adding it if not yet present. */
    suspend fun setProviderModelEnabled(providerId: String, modelId: String, enabled: Boolean) {
        val pid = providerId.trim()
        val mid = modelId.trim()
        if (pid.isEmpty() || mid.isEmpty()) return
        mutationMutex.withLock {
            val existing = current.providerModelCatalogs[pid].orEmpty()
            val updated = if (existing.any { it.id == mid }) {
                existing.map { if (it.id == mid) it.copy(enabled = enabled) else it }
            } else {
                existing + ConfiguredModelMeta(id = mid, enabled = enabled)
            }
            val nextCatalogs = LinkedHashMap(current.providerModelCatalogs)
            nextCatalogs[pid] = updated
            if (nextCatalogs == current.providerModelCatalogs) return
            stateFlow.value = current.copy(providerModelCatalogs = nextCatalogs)
            persistProviderModelCatalogs(nextCatalogs)
        }
    }

    /** Removes [modelId] from the persisted catalog for [providerId]. */
    suspend fun removeProviderModel(providerId: String, modelId: String) {
        val pid = providerId.trim()
        val mid = modelId.trim()
        if (pid.isEmpty() || mid.isEmpty()) return
        mutationMutex.withLock {
            val existing = current.providerModelCatalogs[pid] ?: return
            val nextList = existing.filterNot { it.id == mid }
            if (nextList.size == existing.size) return
            val nextCatalogs = LinkedHashMap(current.providerModelCatalogs)
            if (nextList.isEmpty()) nextCatalogs.remove(pid) else nextCatalogs[pid] = nextList
            stateFlow.value = current.copy(providerModelCatalogs = nextCatalogs)
            persistProviderModelCatalogs(nextCatalogs)
        }
    }

    private fun loadWorkspaces(): Pair<List<String>, String> {
        val saved = decodeStringList(storage.getString(KEY_WORKSPACES))
            .map(::normalizeWorkspacePath)
            .filter { it.isNotEmpty() }
            .distinct()
        val rawActive = normalizeWorkspacePath(storage.getString(KEY_ACTIVE_WORKSPACE).orEmpty())
        val workspaces = if (rawActive.isNotEmpty() && rawActive !in saved) {
            listOf(rawActive) + saved
        } else {
            saved
        }
        val active = rawActive.ifEmpty { workspaces.firstOrNull().orEmpty() }
        return workspaces to active
    }

    private fun loadPinnedSessions(): Set<String> =
        decodeStringList(storage.getString(KEY_PINNED_SESSIONS))
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toCollection(LinkedHashSet())

    private fun loadProviderModelCatalogs(): Map<String, List<ConfiguredModelMeta>> =
        decodeProviderModelCatalogs(storage.getString(KEY_PROVIDER_MODEL_CATALOGS))

    private fun persistWorkspaces(workspaces: List<String>, activeWorkspace: String) {
        runCatching {
            if (workspaces.isEmpty()) {
                storage.remove(KEY_WORKSPACES)
            } else {
                storage.putString(KEY_WORKSPACES, encodeStringList(workspaces))
            }
            if (activeWorkspace.isEmpty()) {
                storage.remove(KEY_ACTIVE_WORKSPACE)
            } else {
                storage.putString(KEY_ACTIVE_WORKSPACE, activeWorkspace)
            }
        }
    }

    private fun persistPinnedSessions(pinned: Set<String>) {
        runCatching {
            if (pinned.isEmpty()) {
                storage.remove(KEY_PINNED_SESSIONS)
            } else {
                storage.putString(KEY_PINNED_SESSIONS, encodeStringList(pinned.toList()))
            }
        }
    }

    private fun persistProviderModelCatalogs(catalogs: Map<String, List<ConfiguredModelMeta>>) {
        runCatching {
            if (catalogs.isEmpty()) {
                storage.remove(KEY_PROVIDER_MODEL_CATALOGS)
            } else {
                storage.putString(KEY_PROVIDER_MODEL_CATALOGS, encodeProviderModelCatalogs(catalogs))
            }
        }
    }

    companion object {
        const val KEY_THEME: String = "bothy.ui.themeMode"
        const val KEY_LANGUAGE: String = "bothy.ui.language"
        const val KEY_TRANSPORT: String = "bothy.debug.transport"
        const val KEY_TCP_HOST: String = "bothy.debug.tcpHost"
        const val KEY_TCP_PORT: String = "bothy.debug.tcpPort"
        const val KEY_LAST_THREAD: String = "bothy.ui.lastThreadId"
        const val KEY_LAST_MODEL: String = "bothy.ui.lastModel"
        const val KEY_WORKSPACES: String = "bothy.desktop.workspaces"
        const val KEY_ACTIVE_WORKSPACE: String = "bothy.desktop.activeWorkspace"
        const val KEY_PINNED_SESSIONS: String = "bothy.ui.pinnedSessionIds"
        const val KEY_PROVIDER_MODEL_CATALOGS: String = "bothy.models.providerCatalogs"
    }
}

private val STRING_LIST_SERIALIZER = ListSerializer(String.serializer())
private val CATALOG_JSON = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}
private val PROVIDER_MODEL_CATALOGS_SERIALIZER = MapSerializer(
    String.serializer(),
    ListSerializer(ConfiguredModelMeta.serializer()),
)

private fun encodeProviderModelCatalogs(catalogs: Map<String, List<ConfiguredModelMeta>>): String =
    CATALOG_JSON.encodeToString(PROVIDER_MODEL_CATALOGS_SERIALIZER, catalogs)

private fun decodeProviderModelCatalogs(raw: String?): Map<String, List<ConfiguredModelMeta>> {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return emptyMap()
    val decoded = runCatching { CATALOG_JSON.decodeFromString(PROVIDER_MODEL_CATALOGS_SERIALIZER, trimmed) }
        .getOrDefault(emptyMap())
    if (decoded.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, List<ConfiguredModelMeta>>()
    decoded.forEach { (rawProvider, models) ->
        val pid = rawProvider.trim()
        val normalized = normalizeConfiguredModels(models)
        if (pid.isNotEmpty() && normalized.isNotEmpty()) result[pid] = normalized
    }
    return result
}

private fun normalizeConfiguredModel(meta: ConfiguredModelMeta): ConfiguredModelMeta? {
    val id = meta.id.trim()
    if (id.isEmpty()) return null
    return meta.copy(id = id, contextWindow = meta.contextWindow?.takeIf { it > 0 })
}

private fun normalizeConfiguredModels(models: List<ConfiguredModelMeta>): List<ConfiguredModelMeta> {
    if (models.isEmpty()) return emptyList()
    val byId = LinkedHashMap<String, ConfiguredModelMeta>()
    models.forEach { raw ->
        val normalized = normalizeConfiguredModel(raw) ?: return@forEach
        byId[normalized.id] = normalized
    }
    return byId.values.toList()
}

private fun encodeStringList(values: List<String>): String =
    Json.encodeToString(STRING_LIST_SERIALIZER, values)

private fun decodeStringList(raw: String?): List<String> {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return emptyList()
    return runCatching { Json.decodeFromString(STRING_LIST_SERIALIZER, trimmed) }
        .getOrDefault(emptyList())
}

private fun normalizeWorkspacePath(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.length <= 1) return trimmed
    if (trimmed.length == 3 && trimmed[1] == ':' && (trimmed[2] == '\\' || trimmed[2] == '/')) return trimmed
    val stripped = trimmed.trimEnd('/', '\\')
    return stripped.ifEmpty { trimmed.take(1) }
}
