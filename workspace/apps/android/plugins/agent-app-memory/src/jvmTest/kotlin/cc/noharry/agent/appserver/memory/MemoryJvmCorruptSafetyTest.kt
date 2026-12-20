package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryNote
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class MemoryJvmCorruptSafetyTest {
    @Test
    fun persistsAcrossRestartAndQuarantinesCorruptDiskBook() = runBlocking {
        val dir = Files.createTempDirectory("agent-app-memory-jvm-safe").toFile()
        try {
            val first = KmpMemoryBackend(dir.absolutePath, now = { 1_000L })
            assertTrue(first.writeTyped(MemoryWriteParams(MemoryCategory.IDENTITY, "Prefers tea")).saved)

            val second = KmpMemoryBackend(dir.absolutePath, now = { 2_000L })
            assertEquals(listOf("Prefers tea"), second.readView().memories.map { it.content })

            val rawStore = MarkdownMemoryStore(dir.absolutePath)
            rawStore.writeTopic(MemoryNote(KmpMemoryBackend.BOOK_TOPIC_SLUG, "User Memory Book", updatedAtEpochMillis = 3_000L, body = "{corrupt-disk-book"))
            val recovered = KmpMemoryBackend(dir.absolutePath, now = { 4_000L })
            assertTrue(recovered.readView().memories.isEmpty())
            val backup = rawStore.listTopics().firstOrNull { it.slug.startsWith(KmpMemoryBackend.CORRUPT_BACKUP_PREFIX) }
            assertNotNull(backup)
            assertEquals("{corrupt-disk-book", backup.body)
            assertTrue(recovered.writeTyped(MemoryWriteParams(MemoryCategory.HOME, "22C cabin")).saved)

            val third = KmpMemoryBackend(dir.absolutePath, now = { 5_000L })
            assertEquals(listOf("22C cabin"), third.readView().memories.map { it.content })
        } finally {
            dir.deleteRecursively()
        }
    }
}
