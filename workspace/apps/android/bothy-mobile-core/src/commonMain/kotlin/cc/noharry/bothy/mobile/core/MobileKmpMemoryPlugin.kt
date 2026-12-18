package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.DoneResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryLessons
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.MemoryWriteResult
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryContextContributor
import cc.noharry.agent.kit.memory.MemoryNote
import kotlin.time.Clock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Pure-KMP persistent Markdown memory plugin powered by `:agent-kit` [MarkdownMemoryStore].
 *
 * Used directly on iOS (where Android `agent-app-memory` is unavailable) to provide real durable
 * memory storage, context contribution, and canonical `memory/...` extension routes.
 */
class MobileKmpMemoryPlugin(
    profileRoot: String,
    private val nowMillis: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : AppServerPlugin {
    override val pluginId: String = "memory"

    private val store = MarkdownMemoryStore(profileRoot)
    private val mutex = Mutex()
    private var enabled: Boolean = true
    private var nextSeq: Long = 1L

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addFeatureFlag(ServerFeatures.MEMORY)
        registrar.addContextContributor(MemoryContextContributor(store))
        buildRoutes().forEach(registrar::addExtensionRoute)
    }

    suspend fun readView(): MemoryView = mutex.withLock {
        val items = store.listTopics().map(::noteToUserMemory)
        MemoryView(memories = items, enabled = enabled)
    }

    suspend fun clearAll(): Boolean = mutex.withLock {
        val topics = store.listTopics()
        topics.forEach { note -> store.writeTopic(note.copy(body = "", tags = listOf(TAG_DELETED))) }
        true
    }

    private fun buildRoutes(): List<ExtensionRoute> = listOf(
        route(MEMORY_READ_METHOD) { _ ->
            ProtocolJson.encodeToJsonElement(MemoryView.serializer(), readView())
        },
        route(MemoryRequests.SET_ENABLED.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), raw ?: JsonObject(emptyMap()))
            mutex.withLock { enabled = p.on }
            ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
        },
        route(MemoryRequests.WRITE.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(MemoryWriteParams.serializer(), raw ?: JsonObject(emptyMap()))
            val res = handleWrite(p)
            ProtocolJson.encodeToJsonElement(MemoryWriteResult.serializer(), res)
        },
        route(MemoryRequests.DELETE.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(IdParams.serializer(), raw ?: JsonObject(emptyMap()))
            handleDelete(p.id)
            ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
        },
        route(MemoryRequests.CLEAR.name) { _ ->
            ProtocolJson.encodeToJsonElement(DoneResult.serializer(), DoneResult(clearAll()))
        },
        route(MemoryRequests.LESSONS.name) { _ ->
            ProtocolJson.encodeToJsonElement(MemoryLessons.serializer(), MemoryLessons())
        },
    )

    private suspend fun handleWrite(params: MemoryWriteParams): MemoryWriteResult = mutex.withLock {
        val trimmed = params.content.trim()
        if (trimmed.isEmpty()) {
            return@withLock MemoryWriteResult(saved = false, refusal = text("Memory content cannot be empty."))
        }
        val now = nowMillis()
        val slug = params.id?.takeIf { it.isNotBlank() } ?: "mem-${now}-${nextSeq++}"
        val existing = store.readTopic(slug)
        val note = MemoryNote(
            slug = slug,
            title = params.category.id,
            body = trimmed,
            tags = listOf(params.category.id, SOURCE_PREFIX + MemorySource.TYPED.id),
            updatedAtEpochMillis = now,
        )
        store.writeTopic(note)
        MemoryWriteResult(saved = true, created = existing == null)
    }

    private suspend fun handleDelete(id: String) = mutex.withLock {
        val existing = store.readTopic(id) ?: return@withLock
        store.writeTopic(existing.copy(body = "", tags = listOf(TAG_DELETED), updatedAtEpochMillis = nowMillis()))
    }

    private fun noteToUserMemory(note: MemoryNote): UserMemory? {
        if (TAG_DELETED in note.tags || note.body.isBlank()) return null
        val category = MemoryCategory.byId(note.title) ?: MemoryCategory.OTHER
        val source = note.tags.firstOrNull { it.startsWith(SOURCE_PREFIX) }
            ?.removePrefix(SOURCE_PREFIX)
            ?.let(MemorySource::byId)
            ?: MemorySource.TYPED
        return UserMemory(
            id = note.slug,
            category = category,
            content = note.body.trim(),
            source = source,
            said = null,
            createdAtMillis = note.updatedAtEpochMillis,
            updatedAtMillis = note.updatedAtEpochMillis,
        )
    }

    private fun List<MemoryNote>.map(transform: (MemoryNote) -> UserMemory?): List<UserMemory> = mapNotNull(transform)

    private fun route(method: String, block: suspend (JsonElement?) -> JsonElement): ExtensionRoute =
        ExtensionRoute(method = method, ownerId = pluginId, requiresInteractive = false, handler = ExtensionRpcHandler { raw, _ -> block(raw) })

    companion object {
        const val MEMORY_READ_METHOD: String = "memory/read"
        private const val SOURCE_PREFIX = "src:"
        private const val TAG_DELETED = "_deleted"
    }
}
