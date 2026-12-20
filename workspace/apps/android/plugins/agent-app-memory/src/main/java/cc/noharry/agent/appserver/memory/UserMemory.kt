@file:JvmName("UserMemoryKt")
@file:JvmMultifileClass

package cc.noharry.agent.appserver.memory

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.UserMemory
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal class UserMemoryBook(
    private val file: File,
    private val memoryPage: String? = null,
    private val now: () -> Long = System::currentTimeMillis,
) : MemoryBookOps {
    private val core = MemoryBookCore(
        initial = load(),
        memoryPage = memoryPage,
        now = now,
        persist = ::save,
    )

    @Synchronized override fun all(): List<UserMemory> = core.all()

    @Synchronized
    override fun remember(category: MemoryCategory, content: String, source: MemorySource, said: String?): MemoryWrite =
        core.remember(category, content, source, said)

    @Synchronized
    override fun update(id: String, content: String, category: MemoryCategory?, source: MemorySource, said: String?): MemoryWrite =
        core.update(id, content, category, source, said)

    @Synchronized
    override fun forget(id: String): MemoryWrite = core.forget(id)

    @Synchronized override fun clear(): Boolean = core.clear()

    private fun save(next: List<UserMemory>): MemoryWrite.Refused? = try {
        saveFileAtomically(file, encodeMemories(next))
        null
    } catch (e: IOException) {
        Log.w(TAG, "memories not saved: ${e.javaClass.simpleName}")
        MemoryWrite.Refused(memoryText("没存上：设备存储出错了", "Not saved: the device storage failed"), MemoryRefusal.NotSaved)
    }

    private fun load(): List<UserMemory> =
        runCatching { if (file.isFile) decodeMemories(file.readText()) else emptyList() }
            .onFailure {
                Log.w(TAG, "memories unreadable, set aside: ${it.javaClass.simpleName}")
                setAsideUnreadable(file)
            }
            .getOrDefault(emptyList())
}

object UserMemoryStore {
    private val mutable = MutableStateFlow<List<UserMemory>>(emptyList())
    val memories: StateFlow<List<UserMemory>> = mutable

    private val switch = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = switch

    @Volatile private var book: UserMemoryBook? = null
    @Volatile var running: Boolean = false
        private set
    @Volatile internal var page: String? = null
        private set

    internal fun start(context: Context, page: String?) {
        val app = context.applicationContext ?: context
        synchronized(this) {
            this.page = page
            running = true
            switch.value = userMemoryEnabled(app)
            loaded(app)
        }
    }

    internal fun stop() {
        synchronized(this) {
            running = false
            book = null
            page = null
            mutable.value = emptyList()
            switch.value = true
        }
    }

    internal fun switched(enabled: Boolean) {
        switch.value = enabled
    }

    internal fun all(context: Context): List<UserMemory> = loaded(context)?.all().orEmpty()

    private fun loaded(context: Context): UserMemoryBook? = book ?: synchronized(this) {
        if (!running) return null
        val app = context.applicationContext ?: context
        book ?: UserMemoryBook(File(app.filesDir, MEMORY_FILE), page).also {
            book = it
            mutable.value = it.all()
        }
    }

    internal fun write(context: Context, change: (UserMemoryBook) -> MemoryWrite): MemoryWrite {
        val target = loaded(context) ?: return MemoryWrite.Refused(
            memoryText("记忆已经关了：这次什么也没记", "Memory is switched off: nothing was kept"),
            MemoryRefusal.Off,
        )
        return synchronized(target) { change(target).also { mutable.value = target.all() } }
    }

    internal fun deleteBook(context: Context): Boolean = synchronized(this) {
        if (running) return clear(context)
        val app = context.applicationContext ?: context
        val file = File(app.filesDir, MEMORY_FILE)
        !file.exists() || file.delete()
    }

    fun clear(context: Context): Boolean {
        val target = loaded(context) ?: return false
        return synchronized(target) { target.clear().also { mutable.value = target.all() } }
    }

    fun inUse(context: Context): List<UserMemory> =
        if (userMemoryEnabled(context)) loaded(context)?.all()?.let(::memoriesInUse).orEmpty() else emptyList()
}

fun userMemoryEnabled(context: Context): Boolean =
    UserMemoryStore.running && (context.applicationContext ?: context).getSharedPreferences(MEMORY_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MEMORY_ENABLED, true)

internal fun setUserMemoryEnabled(context: Context, enabled: Boolean) {
    (context.applicationContext ?: context).getSharedPreferences(MEMORY_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MEMORY_ENABLED, enabled).apply()
    UserMemoryStore.switched(enabled)
}

private fun saveFileAtomically(target: File, content: String) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.tmp")
    try {
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!tmp.renameTo(target)) throw IOException("Could not replace ${target.name}")
    } finally {
        tmp.delete()
    }
}

private fun setAsideUnreadable(file: File) {
    if (!file.exists()) return
    val backup = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
    if (!file.renameTo(backup)) file.delete()
}

private const val MEMORY_FILE = "user-memory/memories.json"
private const val MEMORY_PREFS = "app_server_user_memory"
private const val KEY_MEMORY_ENABLED = "enabled"
private const val TAG = "UserMemory"
