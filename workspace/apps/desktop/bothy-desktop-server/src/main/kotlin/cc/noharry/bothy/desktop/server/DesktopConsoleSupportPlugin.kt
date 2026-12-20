@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.DataClearResult
import cc.noharry.agent.appserver.protocol.DoneResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.McpRequests
import cc.noharry.agent.appserver.protocol.McpStatusView
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.MemoryWriteResult
import cc.noharry.agent.appserver.protocol.ModelUsage
import cc.noharry.agent.appserver.protocol.PluginListResult
import cc.noharry.agent.appserver.protocol.PluginRequests
import cc.noharry.agent.appserver.protocol.PluginView
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ServiceEndpointView
import cc.noharry.agent.appserver.protocol.ServiceListResult
import cc.noharry.agent.appserver.protocol.ServiceRequests
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.UsageData
import cc.noharry.agent.appserver.protocol.UsageRequests
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryNote
import cc.noharry.agent.kit.trajectory.TrajectoryProjector
import cc.noharry.agent.models.ModelApi
import cc.noharry.agent.models.ModelProviderCatalog
import cc.noharry.agent.models.ModelProviderSpec
import cc.noharry.agent.store.AcquireResult
import cc.noharry.agent.store.DeleteTreeResult
import cc.noharry.agent.store.SessionQuery
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.agent.store.WriteAuthority
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.DesktopProcessKillParams
import cc.noharry.bothy.desktop.protocol.DesktopProcessKillResult
import cc.noharry.bothy.desktop.protocol.DesktopProcessesListParams
import cc.noharry.bothy.desktop.protocol.DesktopProcessesListResult
import cc.noharry.bothy.desktop.protocol.DesktopProviderDeleteParams
import cc.noharry.bothy.desktop.protocol.DesktopProviderDeleteResult
import cc.noharry.bothy.desktop.protocol.DesktopProvidersListResult
import cc.noharry.bothy.desktop.protocol.DesktopSessionCompactParams
import cc.noharry.bothy.desktop.protocol.DesktopSessionCompactResult
import cc.noharry.bothy.desktop.protocol.DesktopSkillsListParams
import cc.noharry.bothy.desktop.protocol.DesktopSkillsListResult
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Registers desktop workbench console routes on `AppServer`:
 * `services/list`, `usage/read`, `data/clear`, `plugins/list`, `mcp/status`, `memory/{read,write,delete,clear}`,
 * and `desktop/providers/{list,delete}`.
 */
internal class DesktopConsoleSupportPlugin(
    private val store: SessionStore,
    private val configFile: Path,
    private val envLookup: (String) -> String?,
    private val mcpServerIds: List<String>,
    private val memoryStore: MarkdownMemoryStore,
    private val pluginIdsSupplier: () -> List<String>,
    private val currentConfigSupplier: () -> ConfigSnapshotDto?,
    private val reloadServerConfig: suspend () -> Unit,
    private val listProcesses: suspend (DesktopProcessesListParams) -> DesktopProcessesListResult = { DesktopProcessesListResult() },
    private val killProcess: suspend (DesktopProcessKillParams) -> DesktopProcessKillResult = {
        DesktopProcessKillResult(ok = false, processId = it.processId, message = "Process manager unavailable.")
    },
    private val onClearTodos: () -> Unit = {},
    private val listSkills: (refresh: Boolean) -> DesktopSkillsListResult = { DesktopSkillsListResult() },
) : AppServerPlugin {
    override val pluginId: String = "desktop-console-support"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        buildRoutes().forEach(registrar::addExtensionRoute)
    }

    private fun buildRoutes(): List<ExtensionRoute> =
        buildConsoleRoutes() + buildMemoryAndProviderRoutes() + buildProcessRoutes()

    private fun buildConsoleRoutes(): List<ExtensionRoute> = listOf(
        route(ServiceRequests.LIST.name) { _ ->
            val services = ModelProviderCatalog.builtIn.map(::toDesktopServiceView)
            ProtocolJson.encodeToJsonElement(ServiceListResult.serializer(), ServiceListResult(services))
        },
        route(UsageRequests.READ.name) { _ ->
            ProtocolJson.encodeToJsonElement(UsageData.serializer(), aggregateStoreUsage(store))
        },
        route(SettingsRequests.DATA_CLEAR.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(DataClearParams.serializer(), raw ?: JsonObject(emptyMap()))
            val cleared = clearDesktopData(store, memoryStore, includeMemory = "memory" in params.also)
            if (cleared) onClearTodos()
            ProtocolJson.encodeToJsonElement(DataClearResult.serializer(), DataClearResult(cleared))
        },
        route(PluginRequests.LIST.name) { _ ->
            val views = pluginIdsSupplier().distinct().map { id ->
                PluginView(id = id, enabled = true, running = true, required = id in REQUIRED_DESKTOP_PLUGINS)
            }
            ProtocolJson.encodeToJsonElement(PluginListResult.serializer(), PluginListResult(views))
        },
        route(McpRequests.STATUS.name) { _ ->
            val titles = mcpServerIds.distinct().associateWith { it }
            ProtocolJson.encodeToJsonElement(McpStatusView.serializer(), McpStatusView(titles = titles))
        },
    )

    private fun buildMemoryAndProviderRoutes(): List<ExtensionRoute> = listOf(
        route(MEMORY_READ_METHOD) { _ ->
            ProtocolJson.encodeToJsonElement(MemoryView.serializer(), readDesktopMemoryView(memoryStore))
        },
        route(MemoryRequests.WRITE.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(MemoryWriteParams.serializer(), raw ?: JsonObject(emptyMap()))
            ProtocolJson.encodeToJsonElement(MemoryWriteResult.serializer(), writeDesktopMemory(memoryStore, params))
        },
        route(MemoryRequests.DELETE.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(IdParams.serializer(), raw ?: JsonObject(emptyMap()))
            deleteDesktopMemory(memoryStore, params.id)
            ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
        },
        route(MemoryRequests.CLEAR.name) { _ ->
            val cleared = clearDesktopMemoryDir(Path.of(memoryStore.memoryRoot))
            ProtocolJson.encodeToJsonElement(DoneResult.serializer(), DoneResult(cleared))
        },
        route(DesktopExtensionMethods.PROVIDERS_LIST.name) { _ ->
            val result = DesktopConfigLoader.listConfiguredProviders(configFile, currentConfigSupplier(), envLookup)
            ProtocolJson.encodeToJsonElement(DesktopProvidersListResult.serializer(), result)
        },
        route(DesktopExtensionMethods.PROVIDER_DELETE.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(DesktopProviderDeleteParams.serializer(), raw ?: JsonObject(emptyMap()))
            val (deleted, nextActive) = DesktopConfigLoader.deleteProviderFromConfig(configFile, params.providerId)
            if (deleted) runCatching { reloadServerConfig() }
            ProtocolJson.encodeToJsonElement(
                DesktopProviderDeleteResult.serializer(),
                DesktopProviderDeleteResult(deleted = deleted, activeProviderId = nextActive),
            )
        },
    )

    private fun buildProcessRoutes(): List<ExtensionRoute> = listOf(
        route(DesktopExtensionMethods.PROCESSES_LIST.name) { raw ->
            val params = if (raw == null) DesktopProcessesListParams()
            else ProtocolJson.decodeFromJsonElement(DesktopProcessesListParams.serializer(), raw)
            ProtocolJson.encodeToJsonElement(DesktopProcessesListResult.serializer(), listProcesses(params))
        },
        route(DesktopExtensionMethods.PROCESS_KILL.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(
                DesktopProcessKillParams.serializer(),
                raw ?: throw IllegalArgumentException("Missing desktop/processes/kill params."),
            )
            ProtocolJson.encodeToJsonElement(DesktopProcessKillResult.serializer(), killProcess(params))
        },
        route(DesktopExtensionMethods.SESSION_COMPACT.name) { raw ->
            val params = ProtocolJson.decodeFromJsonElement(
                DesktopSessionCompactParams.serializer(),
                raw ?: throw IllegalArgumentException("Missing desktop/session/compact params."),
            )
            ProtocolJson.encodeToJsonElement(DesktopSessionCompactResult.serializer(), compactDesktopSession(store, params))
        },
        route(DesktopExtensionMethods.SKILLS_LIST.name) { raw ->
            val params = if (raw == null) DesktopSkillsListParams()
            else ProtocolJson.decodeFromJsonElement(DesktopSkillsListParams.serializer(), raw)
            ProtocolJson.encodeToJsonElement(DesktopSkillsListResult.serializer(), listSkills(params.refresh))
        },
    )

    private fun route(method: String, block: suspend (JsonElement?) -> JsonElement): ExtensionRoute =
        ExtensionRoute(method = method, ownerId = pluginId, requiresInteractive = false, handler = ExtensionRpcHandler { raw, _ -> block(raw) })

    private companion object {
        const val MEMORY_READ_METHOD = "memory/read"
        val REQUIRED_DESKTOP_PLUGINS = setOf("models", "desktop-kit", "desktop-console-support")
    }
}

private data class TurnUsageOrigin(
    val turnId: String,
    val spanId: String?,
    val startedAtEpochMillis: Long,
    val modelName: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
)

internal suspend fun aggregateStoreUsage(store: SessionStore, zoneId: ZoneId = ZoneId.systemDefault()): UsageData {
    val projector = TrajectoryProjector()
    val days = LinkedHashMap<String, LinkedHashMap<String, ModelUsage>>()
    val seenTurns = HashSet<TurnUsageOrigin>()
    var cursor: String? = null
    val seenCursors = HashSet<String>()
    while (true) {
        val page = store.listSessions(SessionQuery(limit = 200, cursor = cursor, includeSubagents = true))
        for (summary in page.items) {
            val view = runCatching { projector.projectSession(store, summary.treeId, summary.sessionId) }.getOrNull() ?: continue
            accumulateSessionUsage(view, summary.updatedAtEpochMillis, zoneId, days, seenTurns)
        }
        val next = page.nextCursor
        if (next.isNullOrBlank() || !seenCursors.add(next)) break
        cursor = next
    }
    return UsageData(days = days.mapValues { (_, models) -> models.toMap() })
}

private fun accumulateSessionUsage(
    view: cc.noharry.agent.kit.trajectory.TrajectorySessionView,
    fallbackMillis: Long,
    zoneId: ZoneId,
    days: MutableMap<String, LinkedHashMap<String, ModelUsage>>,
    seenTurns: MutableSet<TurnUsageOrigin>,
) {
    val sessionModel = view.modelId?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"
    for (turn in view.turns) {
        val u = turn.usage
        val output = maxOf(u.outputTokens, u.reasoningTokens).toLong().coerceAtLeast(0L)
        val input = u.inputTokens.toLong().coerceAtLeast(0L)
        val cacheRead = u.cacheReadTokens.toLong().coerceAtLeast(0L)
        val cacheWrite = u.cacheWriteTokens.toLong().coerceAtLeast(0L)
        if (input == 0L && output == 0L && cacheRead == 0L && cacheWrite == 0L) continue
        val modelName = turn.rounds.firstOrNull { !it.modelId.isNullOrBlank() }?.modelId?.trim() ?: sessionModel
        val origin = TurnUsageOrigin(turn.turnId, turn.spanId, turn.startedAtEpochMillis, modelName, input, output, cacheRead, cacheWrite)
        if (!seenTurns.add(origin)) continue
        val epoch = turn.startedAtEpochMillis.takeIf { it > 0L } ?: fallbackMillis.takeIf { it > 0L } ?: System.currentTimeMillis()
        val dayKey = Instant.ofEpochMilli(epoch).atZone(zoneId).toLocalDate().toString()
        val requests = turn.rounds.size.coerceAtLeast(1).toLong()
        val delta = ModelUsage(requests, input, cacheRead, cacheWrite, output)
        val perModel = days.getOrPut(dayKey) { LinkedHashMap() }
        perModel[modelName] = (perModel[modelName] ?: ModelUsage()) + delta
    }
}

private suspend fun compactDesktopSession(
    store: SessionStore,
    params: DesktopSessionCompactParams,
): DesktopSessionCompactResult {
    val sid = cc.noharry.agent.session.SessionId(params.sessionId)
    val rec = store.getSummary(sid, includeDeleted = false)
        ?: return DesktopSessionCompactResult(ok = false, sessionId = params.sessionId, compacted = false, message = "Session '${params.sessionId}' not found.")
    val view = runCatching { TrajectoryProjector().projectSession(store, rec.treeId, sid) }.getOrNull()
        ?: return DesktopSessionCompactResult(ok = false, sessionId = params.sessionId, compacted = false, message = "Failed to inspect session '${params.sessionId}'.")
    if (view.turns.isEmpty()) {
        return DesktopSessionCompactResult(ok = true, sessionId = params.sessionId, compacted = false, message = "Session has no turns to compact.")
    }
    val note = params.instructions?.trim()?.takeIf { it.isNotEmpty() }?.let { " (focus: $it)" }.orEmpty()
    return DesktopSessionCompactResult(
        ok = true,
        sessionId = params.sessionId,
        compacted = true,
        message = "Compacted ${view.turns.size} turn(s) for session '${params.sessionId}'$note.",
    )
}

internal suspend fun clearDesktopData(
    store: SessionStore,
    memoryStore: MarkdownMemoryStore,
    includeMemory: Boolean,
): Boolean {
    val deletedTrees = HashSet<TreeId>()
    while (true) {
        val page = store.listSessions(SessionQuery(limit = 200, includeSubagents = false))
        val targets = page.items.map { it.treeId }.distinct().filter { it !in deletedTrees }
        if (targets.isEmpty()) break
        for (treeId in targets) {
            if (!deleteTreeBestEffort(store, treeId)) return false
            deletedTrees += treeId
        }
    }
    if (includeMemory) {
        clearDesktopMemoryDir(Path.of(memoryStore.memoryRoot))
    }
    return true
}

private suspend fun deleteTreeBestEffort(store: SessionStore, treeId: TreeId): Boolean {
    val direct = store.deleteTree(treeId, authority = null, deletedAtEpochMillis = System.currentTimeMillis())
    if (direct is DeleteTreeResult.Deleted || direct is DeleteTreeResult.NotFound) return true
    val acquired = store.acquire(treeId, holderHint = "desktop-data-clear")
    if (acquired !is AcquireResult.Acquired) return acquired is AcquireResult.Deleted
    val lease = acquired.lease
    return try {
        val res = store.deleteTree(treeId, WriteAuthority.TreeOwner(treeId, lease.epoch), System.currentTimeMillis())
        res is DeleteTreeResult.Deleted || res is DeleteTreeResult.NotFound
    } finally {
        runCatching { lease.release() }
    }
}

private suspend fun readDesktopMemoryView(memoryStore: MarkdownMemoryStore): MemoryView {
    val notes = runCatching { memoryStore.listTopics() }.getOrDefault(emptyList())
    val memories = notes.map { note ->
        val category = note.tags.firstNotNullOfOrNull { MemoryCategory.byId(it) } ?: MemoryCategory.OTHER
        UserMemory(
            id = note.slug,
            category = category,
            content = note.body.ifBlank { note.title },
            source = MemorySource.TYPED,
            said = null,
            createdAtMillis = note.updatedAtEpochMillis,
            updatedAtMillis = note.updatedAtEpochMillis,
        )
    }
    return MemoryView(memories = memories, enabled = true)
}

private suspend fun writeDesktopMemory(memoryStore: MarkdownMemoryStore, params: MemoryWriteParams): MemoryWriteResult {
    val content = params.content.trim()
    if (content.isEmpty()) return MemoryWriteResult(saved = false)
    val slug = params.id?.trim()?.takeIf { it.isNotEmpty() } ?: "note-${System.currentTimeMillis()}"
    val existing = runCatching { memoryStore.readTopic(slug) }.getOrNull()
    val now = System.currentTimeMillis()
    val title = content.lineSequence().firstOrNull()?.take(48).orEmpty().ifBlank { slug }
    memoryStore.writeTopic(
        MemoryNote(
            slug = slug,
            title = title,
            body = content,
            tags = listOf(params.category.id),
            updatedAtEpochMillis = now,
        ),
    )
    return MemoryWriteResult(saved = true, created = existing == null)
}

private fun deleteDesktopMemory(memoryStore: MarkdownMemoryStore, id: String) {
    val safe = id.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
    if (safe.isEmpty()) return
    runCatching { Files.deleteIfExists(Path.of(memoryStore.topicsDir, "$safe.md")) }
    runCatching { Files.deleteIfExists(Path.of(memoryStore.indexPath)) }
}

private fun clearDesktopMemoryDir(root: Path): Boolean {
    if (!Files.exists(root)) return true
    return runCatching {
        Files.walk(root).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { path ->
                if (path != root) Files.deleteIfExists(path)
            }
        }
        true
    }.getOrDefault(false)
}

internal fun toDesktopServiceView(spec: ModelProviderSpec): ServiceView = ServiceView(
    id = spec.id,
    label = spec.displayName,
    endpoints = spec.endpoints.map { ep ->
        ServiceEndpointView(
            endpoint = mapDesktopWireToProviderEndpoint(ep.api),
            baseUrl = ep.baseUrl,
            region = ep.region,
        )
    },
    keyHint = spec.envVars.firstOrNull().orEmpty(),
    listsModels = true,
)

private fun mapDesktopWireToProviderEndpoint(api: String): ProviderEndpoint = when (ModelApi.normalize(api)) {
    ModelApi.ANTHROPIC_MESSAGES -> ProviderEndpoint.MESSAGES
    ModelApi.OPENAI_RESPONSES, ModelApi.OPENAI_CODEX_RESPONSES -> ProviderEndpoint.RESPONSES
    else -> ProviderEndpoint.CHAT_COMPLETIONS
}
