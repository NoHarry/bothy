package cc.noharry.agent.appserver.memory

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class MemoryStoreLifecycleTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        UserMemoryStore.stop()
        UserMemoryStore.deleteBook(app)
    }

    @Test
    fun stoppedStoreRefusesWritesAndReopensCleanly() {
        UserMemoryStore.stop()
        val refused = UserMemoryStore.write(app) { it.remember(MemoryCategory.IDENTITY, "Call me Sam", MemorySource.TYPED) }
        assertTrue(refused is MemoryWrite.Refused && refused.why == MemoryRefusal.Off)

        UserMemoryStore.start(app, "Settings -> Memory")
        val saved = UserMemoryStore.write(app) { it.remember(MemoryCategory.IDENTITY, "Call me Sam", MemorySource.TYPED) }
        assertTrue(saved is MemoryWrite.Saved)
        assertEquals(1, UserMemoryStore.inUse(app).size)

        UserMemoryStore.stop()
        assertFalse(UserMemoryStore.running)
        assertTrue(UserMemoryStore.inUse(app).isEmpty())
        assertTrue(UserMemoryStore.deleteBook(app))
    }
}
