package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.protocol.DoneResult
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.MemoryLessons
import cc.noharry.agent.appserver.protocol.MemoryRequests
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.appserver.protocol.MemoryWriteResult
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryNote
import cc.noharry.agent.kit.memory.MemoryPort
import cc.noharry.agent.kit.memory.MemoryWriteResult as KitMemoryWriteResult
import kotlin.time.Clock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * Pure-KMP durable user-memory backend backed by `:agent-kit` [MarkdownMemoryStore] (`F_FULLFSYNC` / atomic writes
 * across Android, JVM, and iOS).
 *
 * Uses strict book decoding with corrupt-book quarantine and fail-closed write protection so unreadable book data is
 * never silently overwritten with an empty list.
 */
internal class KmpMemoryBackend(
    private val store: MemoryPort,
    private val memoryPage: String? = null,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    constructor(
        profileRoot: String,
        memoryPage: String? = null,
        now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    ) : this(MarkdownMemoryStore(profileRoot), memoryPage, now)

    private val mutex = Mutex()
    private val book = MemoryBookCore(memoryPage = memoryPage, now = now)
    private var loaded: Boolean = false
    private var enabledFlag: Boolean = true
    private var writeBlocked: Boolean = false

    fun isEnabledSnapshot(): Boolean = enabledFlag

    suspend fun ensureLoaded() = mutex.withLock {
        loadLocked()
    }

    suspend fun readView(): MemoryView = mutex.withLock {
        loadLocked()
        MemoryView(enabled = enabledFlag, memories = book.all())
    }

    suspend fun inUse(): List<UserMemory> = mutex.withLock {
        loadLocked()
        if (enabledFlag) memoriesInUse(book.all()) else emptyList()
    }

    suspend fun setEnabled(on: Boolean) = mutex.withLock {
        loadLocked()
        enabledFlag = on
        persistEnabledLocked(on)
    }

    suspend fun write(change: (MemoryBookOps) -> MemoryWrite): MemoryWrite = mutex.withLock {
        loadLocked()
        if (writeBlocked) return@withLock storageFailureRefusal()
        val previous = book.all()
        val outcome = change(book)
        if (outcome is MemoryWrite.Saved || outcome is MemoryWrite.Removed) {
            if (!persistBookSafelyLocked(book.all())) {
                book.resetLoaded(previous)
                return@withLock storageFailureRefusal()
            }
        }
        outcome
    }

    suspend fun writeTyped(params: MemoryWriteParams): MemoryWriteResult {
        val result = write { target ->
            val id = params.id?.takeIf { it.isNotBlank() }
            if (id == null) target.remember(params.category, params.content, MemorySource.TYPED)
            else target.update(id, params.content, params.category, MemorySource.TYPED)
        }
        return when (result) {
            is MemoryWrite.Saved -> MemoryWriteResult(saved = true, created = result.created)
            is MemoryWrite.Removed -> MemoryWriteResult(saved = true)
            is MemoryWrite.Refused -> MemoryWriteResult(saved = false, refusal = refusal(result))
        }
    }

    suspend fun clearAll(): Boolean = mutex.withLock {
        loadLocked()
        if (writeBlocked) return@withLock false
        val previous = book.all()
        book.clear()
        if (!persistBookSafelyLocked(emptyList())) {
            book.resetLoaded(previous)
            return@withLock false
        }
        true
    }

    suspend fun resetInMemory() = mutex.withLock {
        loaded = false
        enabledFlag = true
        writeBlocked = false
        book.resetLoaded(emptyList())
    }

    private suspend fun loadLocked() {
        if (loaded) return
        val existingState = readExistingBookLocked()
        if (existingState == null) {
            writeBlocked = true
            book.resetLoaded(emptyList())
            loaded = true
            return
        }
        if (existingState.quarantinedCorrupt && !persistBookSafelyLocked(emptyList())) {
            writeBlocked = true
            book.resetLoaded(emptyList())
            loaded = true
            return
        }
        book.resetLoaded(existingState.items)
        val settingsNote = runCatching { store.readTopic(SETTINGS_TOPIC_SLUG) }.getOrNull()
        enabledFlag = settingsNote?.body?.trim() != "enabled=false"
        loaded = true
    }

    private suspend fun readExistingBookLocked(): LoadedBookState? {
        val bookNote = runCatching { store.readTopic(BOOK_TOPIC_SLUG) }.getOrElse { return null }
        val rawBody = bookNote?.body?.takeIf { it.isNotBlank() } ?: return LoadedBookState(emptyList(), quarantinedCorrupt = false)
        val decoded = decodeMemoriesStrict(rawBody)
        if (decoded != null) return LoadedBookState(decoded, quarantinedCorrupt = false)
        val quarantined = quarantineCorruptBookLocked(rawBody)
        return if (quarantined) LoadedBookState(emptyList(), quarantinedCorrupt = true) else null
    }

    private suspend fun quarantineCorruptBookLocked(rawBody: String): Boolean {
        val backupSlug = "$CORRUPT_BACKUP_PREFIX${now()}-${randomMemoryHex(4)}"
        val writeRes = runCatching {
            store.writeTopic(
                MemoryNote(
                    slug = backupSlug,
                    title = "Corrupt User Memory Backup",
                    tags = listOf(TAG_CORRUPT_BACKUP),
                    updatedAtEpochMillis = now(),
                    body = rawBody,
                ),
            )
        }.getOrNull() ?: return false
        if (writeRes is KitMemoryWriteResult.RejectedSecret) return false
        val verified = runCatching { store.readTopic(backupSlug) }.getOrNull()
        return verified != null && verified.body.isNotBlank()
    }

    private suspend fun persistBookSafelyLocked(items: List<UserMemory>): Boolean {
        val result = runCatching {
            store.writeTopic(
                MemoryNote(
                    slug = BOOK_TOPIC_SLUG,
                    title = "User Memory Book",
                    tags = listOf("user-memory", "v1"),
                    updatedAtEpochMillis = now(),
                    body = encodeMemories(items),
                ),
            )
        }.getOrNull() ?: return false
        return result !is KitMemoryWriteResult.RejectedSecret
    }

    private suspend fun persistEnabledLocked(on: Boolean) {
        store.writeTopic(
            MemoryNote(
                slug = SETTINGS_TOPIC_SLUG,
                title = "User Memory Settings",
                tags = listOf("user-memory-settings"),
                updatedAtEpochMillis = now(),
                body = "enabled=$on",
            ),
        )
    }

    private fun storageFailureRefusal(): MemoryWrite.Refused =
        MemoryWrite.Refused(memoryText("没存上：设备存储出错了", "Not saved: the device storage failed"), MemoryRefusal.NotSaved)

    private data class LoadedBookState(val items: List<UserMemory>, val quarantinedCorrupt: Boolean)

    internal companion object {
        const val BOOK_TOPIC_SLUG = "bothy-user-memory-book"
        const val SETTINGS_TOPIC_SLUG = "bothy-user-memory-settings"
        const val CORRUPT_BACKUP_PREFIX = "bothy-user-memory-corrupt-"
        const val TAG_CORRUPT_BACKUP = "user-memory-corrupt-backup"
    }
}

internal suspend fun registerKmpMemoryPlugin(
    pluginId: String,
    backend: KmpMemoryBackend,
    page: String?,
    registrar: PluginRegistrar,
) {
    backend.ensureLoaded()
    registrar.addFeatureFlag(ServerFeatures.MEMORY)
    registrar.addToolProvider(
        UserMemoryToolProvider(
            enabled = backend::isEnabledSnapshot,
            memoryPage = page,
            write = { change -> backend.write(change) },
        ),
    )
    registrar.addContextContributor(UserMemoryContextContributor { backend.inUse() })
    kmpMemoryExtensionRoutes(backend, pluginId).forEach(registrar::addExtensionRoute)
}

internal fun kmpMemoryExtensionRoutes(backend: KmpMemoryBackend, ownerId: String = MEMORY_PLUGIN_ID): List<ExtensionRoute> = listOf(
    ExtensionRoute(MEMORY_READ_ROUTE, ownerId) { _, _ ->
        ProtocolJson.encodeToJsonElement(MemoryView.serializer(), backend.readView())
    },
    ExtensionRoute(MemoryRequests.SET_ENABLED.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(FlagParams.serializer(), raw ?: JsonObject(emptyMap()))
        backend.setEnabled(params.on)
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    ExtensionRoute(MemoryRequests.WRITE.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(MemoryWriteParams.serializer(), raw ?: JsonObject(emptyMap()))
        ProtocolJson.encodeToJsonElement(MemoryWriteResult.serializer(), backend.writeTyped(params))
    },
    ExtensionRoute(MemoryRequests.DELETE.name, ownerId) { raw, _ ->
        val params = ProtocolJson.decodeFromJsonElement(IdParams.serializer(), raw ?: JsonObject(emptyMap()))
        backend.write { it.forget(params.id) }
        ProtocolJson.encodeToJsonElement(Empty.serializer(), Empty)
    },
    ExtensionRoute(MemoryRequests.CLEAR.name, ownerId) { _, _ ->
        ProtocolJson.encodeToJsonElement(DoneResult.serializer(), DoneResult(backend.clearAll()))
    },
    ExtensionRoute(MemoryRequests.LESSONS.name, ownerId) { _, _ ->
        ProtocolJson.encodeToJsonElement(MemoryLessons.serializer(), MemoryLessons())
    },
)
