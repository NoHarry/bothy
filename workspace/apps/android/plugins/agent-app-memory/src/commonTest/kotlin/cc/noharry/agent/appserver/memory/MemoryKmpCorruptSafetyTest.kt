package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.kit.memory.MemoryCandidate
import cc.noharry.agent.kit.memory.MemoryNote
import cc.noharry.agent.kit.memory.MemoryPort
import cc.noharry.agent.kit.memory.MemoryQuery
import cc.noharry.agent.kit.memory.MemoryWriteResult as KitMemoryWriteResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MemoryKmpCorruptSafetyTest {
    @Test
    fun corruptBookIsQuarantinedBeforeAllowingFreshWrites() = runTest {
        val port = FakeMemoryPort()
        val corruptRaw = "{not-valid-json-book"
        port.seed(MemoryNote(KmpMemoryBackend.BOOK_TOPIC_SLUG, "User Memory Book", updatedAtEpochMillis = 100L, body = corruptRaw))

        val recovered = KmpMemoryBackend(store = port, now = { 4_000L })
        assertTrue(recovered.readView().memories.isEmpty())
        val backup = port.notes.values.firstOrNull { it.slug.startsWith(KmpMemoryBackend.CORRUPT_BACKUP_PREFIX) }
        assertNotNull(backup)
        assertEquals(corruptRaw, backup.body)

        val saved = recovered.writeTyped(MemoryWriteParams(MemoryCategory.HOME, "Fresh entry after quarantine"))
        assertTrue(saved.saved)
        assertEquals(corruptRaw, port.notes[backup.slug]?.body)

        val reopened = KmpMemoryBackend(store = port, now = { 5_000L })
        assertEquals(listOf("Fresh entry after quarantine"), reopened.readView().memories.map { it.content })
    }

    @Test
    fun failsClosedWhenCorruptBookCannotBeQuarantinedOrReadFails() = runTest {
        val corruptRaw = """{"version":1,"memories":[{"id":"","category":"unknown"}]}"""
        val readOnlyPort = FakeMemoryPort(failWrites = true)
        readOnlyPort.seed(MemoryNote(KmpMemoryBackend.BOOK_TOPIC_SLUG, "User Memory Book", updatedAtEpochMillis = 100L, body = corruptRaw))

        val blocked = KmpMemoryBackend(store = readOnlyPort, now = { 5_000L })
        assertTrue(blocked.readView().memories.isEmpty())
        assertFalse(blocked.writeTyped(MemoryWriteParams(MemoryCategory.HOME, "Must not overwrite corrupt book")).saved)
        assertFalse(blocked.clearAll())
        assertEquals(corruptRaw, readOnlyPort.notes[KmpMemoryBackend.BOOK_TOPIC_SLUG]?.body)

        val unreadablePort = FakeMemoryPort(failReads = true)
        val unreadable = KmpMemoryBackend(store = unreadablePort, now = { 6_000L })
        assertTrue(unreadable.readView().memories.isEmpty())
        assertFalse(unreadable.writeTyped(MemoryWriteParams(MemoryCategory.IDENTITY, "Must not clobber")).saved)
        assertFalse(unreadable.clearAll())
    }

    @Test
    fun rollsBackInMemoryStateWhenPersistFailsMidSession() = runTest {
        val port = FakeMemoryPort()
        val backend = KmpMemoryBackend(store = port, now = { 1_000L })
        assertTrue(backend.writeTyped(MemoryWriteParams(MemoryCategory.IDENTITY, "Call me Sam")).saved)

        port.failWrites = true
        assertFalse(backend.writeTyped(MemoryWriteParams(MemoryCategory.HOME, "22C cabin")).saved)
        assertEquals(listOf("Call me Sam"), backend.readView().memories.map { it.content })
        assertFalse(backend.clearAll())
        assertEquals(listOf("Call me Sam"), backend.readView().memories.map { it.content })
    }

    private class FakeMemoryPort(
        var failWrites: Boolean = false,
        var failReads: Boolean = false,
    ) : MemoryPort {
        val notes = LinkedHashMap<String, MemoryNote>()

        fun seed(vararg items: MemoryNote) {
            items.forEach { notes[it.slug] = it }
        }

        override suspend fun readIndex(): String = ""
        override suspend fun readTopic(slug: String): MemoryNote? {
            if (failReads) throw IllegalStateException("disk read error")
            return notes[slug]
        }

        override suspend fun listTopics(): List<MemoryNote> = notes.values.toList()
        override suspend fun writeTopic(note: MemoryNote): KitMemoryWriteResult {
            if (failWrites) throw IllegalStateException("disk read-only")
            notes[note.slug] = note
            return KitMemoryWriteResult.Written(note.slug)
        }

        override suspend fun appendCandidate(candidate: MemoryCandidate): KitMemoryWriteResult = KitMemoryWriteResult.Written(candidate.id)
        override suspend fun listCandidates(): List<MemoryCandidate> = emptyList()
        override suspend fun deleteCandidate(id: String): Boolean = false
        override suspend fun search(query: MemoryQuery): List<MemoryNote> = emptyList()
    }
}
