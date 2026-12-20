@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryWriteParams
import cc.noharry.agent.kit.memory.MarkdownMemoryStore
import cc.noharry.agent.kit.memory.MemoryNote
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

class MemoryIosCorruptSafetyTest {
    @Test
    fun persistsAcrossRestartAndQuarantinesCorruptIosBook() = runBlocking {
        val dir = "${NSTemporaryDirectory()}agent-app-memory-ios-safe-${NSUUID().UUIDString}"
        try {
            val first = KmpMemoryBackend(dir, now = { 1_000L })
            assertTrue(first.writeTyped(MemoryWriteParams(MemoryCategory.IDENTITY, "Prefers concise iOS replies")).saved)

            val second = KmpMemoryBackend(dir, now = { 2_000L })
            assertEquals(listOf("Prefers concise iOS replies"), second.readView().memories.map { it.content })

            val rawStore = MarkdownMemoryStore(dir)
            rawStore.writeTopic(MemoryNote(KmpMemoryBackend.BOOK_TOPIC_SLUG, "User Memory Book", updatedAtEpochMillis = 3_000L, body = "{corrupt-ios-book"))
            val recovered = KmpMemoryBackend(dir, now = { 4_000L })
            assertTrue(recovered.readView().memories.isEmpty())
            val backup = rawStore.listTopics().firstOrNull { it.slug.startsWith(KmpMemoryBackend.CORRUPT_BACKUP_PREFIX) }
            assertNotNull(backup)
            assertEquals("{corrupt-ios-book", backup.body)
            assertTrue(recovered.writeTyped(MemoryWriteParams(MemoryCategory.IDENTITY, "Call me Sam")).saved)

            val third = KmpMemoryBackend(dir, now = { 5_000L })
            assertEquals(listOf("Call me Sam"), third.readView().memories.map { it.content })
        } finally {
            NSFileManager.defaultManager.removeItemAtPath(dir, error = null)
        }
    }
}
