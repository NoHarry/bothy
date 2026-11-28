package cc.noharry.agent.appserver.memory

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MemoryStoreLifecycleTest {
    @Test fun anOldStartupCannotRestoreItsBookOrSwitchIntoANewLifecycle() {
        val app: Application = ApplicationProvider.getApplicationContext()
        val old = PausedMemoryContext(app, File(app.cacheDir, "old-memory"), enabled = false)
        val current = PausedMemoryContext(app, File(app.cacheDir, "current-memory"), enabled = true)
        UserMemoryStore.stop()
        try {
            UserMemoryStore.start(old, "old")
            old.awaitStartup()
            UserMemoryStore.stop()
            UserMemoryStore.start(current, "current")
            current.awaitStartup()
            old.finishStartup()
            assertTrue("A stale startup must not restore its switch", UserMemoryStore.enabled.value)
            assertTrue(UserMemoryStore.write(current) {
                it.remember(MemoryCategory.OTHER, "Current fixture", MemorySource.TYPED)
            } is MemoryWrite.Saved)
            assertTrue("The current book must be saved in the current directory", File(current.filesDir, "user-memory/memories.json").isFile)
            assertFalse(File(old.filesDir, "user-memory/memories.json").exists())
        } finally {
            old.finishStartup()
            current.finishStartup()
            UserMemoryStore.stop()
        }
    }
}

private class PausedMemoryContext(app: Application, private val directory: File, private val enabled: Boolean) : ContextWrapper(app) {
    private val entered = CountDownLatch(1)
    private val release = CountDownLatch(1)
    @Volatile private var worker: Thread? = null
    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = directory
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val preferences = super.getSharedPreferences("${directory.name}-$name", mode)
        preferences.edit().putBoolean("enabled", enabled).commit()
        if (Thread.currentThread().name == "user-memory") {
            worker = Thread.currentThread()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        return preferences
    }
    fun awaitStartup() { assertTrue(entered.await(5, TimeUnit.SECONDS)) }
    fun finishStartup() {
        release.countDown()
        worker?.join(5000)
        assertFalse("The initialization worker must finish", worker?.isAlive == true)
    }
}
