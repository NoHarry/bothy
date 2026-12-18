package cc.noharry.agent.appserver.memory

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.MAX_MEMORIES
import cc.noharry.agent.appserver.protocol.MAX_MEMORY_CHARS
import cc.noharry.agent.appserver.protocol.MAX_PER_CATEGORY
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.UserMemory
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal sealed interface MemoryWrite {
    data class Saved(val memory: UserMemory, val created: Boolean) : MemoryWrite
    data class Removed(val memory: UserMemory) : MemoryWrite
    data class Refused(val reason: String, val why: MemoryRefusal) : MemoryWrite
}

internal sealed interface MemoryRefusal {
    data object Empty : MemoryRefusal
    data object TooLong : MemoryRefusal
    data object Secret : MemoryRefusal
    data object LongNumber : MemoryRefusal
    data object Full : MemoryRefusal
    data class CategoryFull(val category: MemoryCategory) : MemoryRefusal
    data class Missing(val id: String) : MemoryRefusal
    data object NotSaved : MemoryRefusal
    data object Arguments : MemoryRefusal
    data object Off : MemoryRefusal
}

internal enum class SensitiveKind { SECRET, LONG_NUMBER }

internal class UserMemoryBook(
    private val file: File,
    private val memoryPage: String? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var memories: List<UserMemory> = load()

    @Synchronized fun all(): List<UserMemory> = memories

    @Synchronized
    fun remember(category: MemoryCategory, content: String, source: MemorySource, said: String? = null): MemoryWrite {
        val text = collapseSingleLine(content)
        memoryContentRefusal(text)?.let { return it }
        memories.firstOrNull { it.category == category && sameWords(it.content, text) }?.let { return MemoryWrite.Saved(it, created = false) }
        if (memories.size >= MAX_MEMORIES) return MemoryWrite.Refused(memoryFullReason(memoryPage), MemoryRefusal.Full)
        if (memories.count { it.category == category } >= MAX_PER_CATEGORY) return categoryFull(category)
        val stamp = now()
        val memory = UserMemory(newId(), category, text, source, keptWords(said), stamp, stamp)
        return save(memories + memory) ?: MemoryWrite.Saved(memory, created = true)
    }

    @Synchronized
    fun update(id: String, content: String, category: MemoryCategory?, source: MemorySource, said: String? = null): MemoryWrite {
        val old = memories.firstOrNull { it.id == id } ?: return missing(id)
        val text = collapseSingleLine(content)
        memoryContentRefusal(text)?.let { return it }
        val kind = category ?: old.category
        if (kind != old.category && memories.count { it.category == kind } >= MAX_PER_CATEGORY) return categoryFull(kind)
        val memory = old.copy(
            category = kind,
            content = text,
            source = source,
            said = if (source == MemorySource.SAID) keptWords(said) ?: old.said else old.said,
            updatedAtMillis = now(),
        )
        return save(memories.map { if (it.id == id) memory else it }) ?: MemoryWrite.Saved(memory, created = false)
    }

    @Synchronized
    fun forget(id: String): MemoryWrite {
        val old = memories.firstOrNull { it.id == id } ?: return missing(id)
        return save(memories.filterNot { it.id == id }) ?: MemoryWrite.Removed(old)
    }

    @Synchronized fun clear(): Boolean = save(emptyList()) == null

    private fun missing(id: String) = MemoryWrite.Refused(memoryText("没有这条记忆（$id）", "No memory $id"), MemoryRefusal.Missing(id))

    private fun categoryFull(category: MemoryCategory) = MemoryWrite.Refused(
        memoryText(
            "「${category.forModel}」已经记了 $MAX_PER_CATEGORY 件事：先改掉或删掉一条旧的",
            "\"${category.forModel}\" already holds $MAX_PER_CATEGORY memories: change or delete an old one first",
        ),
        MemoryRefusal.CategoryFull(category),
    )

    private fun keptWords(said: String?): String? =
        said?.let(::collapseSingleLine)?.takeIf { sensitiveIn(it) == null }?.take(MAX_SAID_CHARS)?.ifEmpty { null }

    private fun save(next: List<UserMemory>): MemoryWrite.Refused? = try {
        saveFileAtomically(file, encodeMemories(next))
        memories = next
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

    private fun newId(): String {
        while (true) {
            val id = "m" + UUID.randomUUID().toString().replace("-", "").take(ID_HEX_CHARS)
            if (memories.none { it.id == id }) return id
        }
    }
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

internal fun memoriesInUse(all: List<UserMemory>): List<UserMemory> {
    if (all.size <= MAX_MEMORIES) return all
    val kept = all.sortedByDescending { it.updatedAtMillis }.take(MAX_MEMORIES).mapTo(HashSet()) { it.id }
    return all.filter { it.id in kept }
}

internal fun memoryContentError(content: String): String? = memoryContentRefusal(content)?.reason

internal fun memoryContentRefusal(content: String): MemoryWrite.Refused? = when {
    content.isBlank() -> MemoryWrite.Refused(memoryText("内容是空的", "The content is empty"), MemoryRefusal.Empty)
    content.length > MAX_MEMORY_CHARS -> MemoryWrite.Refused(
        memoryText("太长了：一条记忆不超过 $MAX_MEMORY_CHARS 个字", "Too long: a memory is at most $MAX_MEMORY_CHARS characters"),
        MemoryRefusal.TooLong,
    )
    else -> when (sensitiveIn(content)) {
        SensitiveKind.SECRET -> MemoryWrite.Refused(memoryText("不记密码、验证码这类信息", "Passwords, codes and the like are not kept"), MemoryRefusal.Secret)
        SensitiveKind.LONG_NUMBER ->
            MemoryWrite.Refused(memoryText("不记身份证号、银行卡号这类长号码", "ID, card and other long numbers are not kept"), MemoryRefusal.LongNumber)
        null -> null
    }
}

internal fun sensitiveIn(text: String): SensitiveKind? = when {
    SECRET_WORDS.containsMatchIn(text) -> SensitiveKind.SECRET
    LONG_NUMBER_PATTERN.containsMatchIn(text) -> SensitiveKind.LONG_NUMBER
    else -> null
}

private fun memoryFullReason(memoryPage: String?): String = memoryText(
    "已经记了 $MAX_MEMORIES 件事，记满了：" + (memoryPage?.let { "先在 $it 删掉一些" } ?: "先问用户要忘掉哪几条"),
    "$MAX_MEMORIES memories are kept, the most there can be: " +
        (memoryPage?.let { "delete some on $it first" } ?: "ask the user which to forget first"),
)

fun memoryProfileText(memories: List<UserMemory>): String {
    if (memories.isEmpty()) return ""
    val lines = memories.groupBy { it.category }.toSortedMap().map { (category, items) ->
        "- ${category.forModel}" + memoryText("：", ": ") + items.joinToString(memoryText("；", "; ")) { it.content }
    }
    return memoryText(
        "关于用户（用户亲口告诉你的，自然地用上，不要逐条念出来，也不要说是从记录里看到的）：",
        "About the user (what the user told you themself: use it naturally, don't read it out item by item, and don't say it came from a record):",
    ) + "\n" + lines.joinToString("\n")
}

fun userMemoryEnabled(context: Context): Boolean =
    UserMemoryStore.running && (context.applicationContext ?: context).getSharedPreferences(MEMORY_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MEMORY_ENABLED, true)

internal fun setUserMemoryEnabled(context: Context, enabled: Boolean) {
    (context.applicationContext ?: context).getSharedPreferences(MEMORY_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MEMORY_ENABLED, enabled).apply()
    UserMemoryStore.switched(enabled)
}

internal fun memoryText(zh: String, en: String): String =
    if (Locale.getDefault().language.equals("zh", ignoreCase = true)) zh else en

private fun collapseSingleLine(raw: String): String = raw.trim().replace(WHITESPACE_RUN, " ")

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

private fun sameWords(a: String, b: String): Boolean = a.filterNot(::isSpaceOrPunctuation) == b.filterNot(::isSpaceOrPunctuation)

private fun isSpaceOrPunctuation(char: Char): Boolean = char.isWhitespace() || char in "，。、；：！？,.;:!?\"'“”‘’"

internal fun encodeMemories(memories: List<UserMemory>): String = buildJsonObject {
    put("version", 1)
    put("memories", buildJsonArray {
        memories.forEach { memory ->
            add(buildJsonObject {
                put("id", memory.id)
                put("category", memory.category.id)
                put("content", memory.content)
                put("source", memory.source.id)
                memory.said?.let { put("said", it) }
                put("createdAt", memory.createdAtMillis)
                put("updatedAt", memory.updatedAtMillis)
            })
        }
    })
}.toString()

internal fun decodeMemories(text: String): List<UserMemory> {
    val root = Json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
    return (root["memories"] as? JsonArray).orEmpty().mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        fun string(name: String) = (item[name] as? JsonPrimitive)?.contentOrNull
        fun long(name: String) = (item[name] as? JsonPrimitive)?.longOrNull ?: 0L
        val id = string("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val category = MemoryCategory.byId(string("category")) ?: return@mapNotNull null
        val content = string("content")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        UserMemory(id, category, content, MemorySource.byId(string("source")), string("said"), long("createdAt"), long("updatedAt"))
    }
}

private val WHITESPACE_RUN = Regex("\\s+")
private val SECRET_WORDS = Regex(
    "(?:密码|口令|验证码|动态码|秘钥|密钥|私钥|password|passcode|passphrase|otp|verification\\s+code|api[\\s_-]?key|secret[\\s_-]?key|sk-[A-Za-z0-9]{10,})",
    RegexOption.IGNORE_CASE,
)
private val LONG_NUMBER_PATTERN = Regex("(?<!\\d)(?:\\d[\\s-]?){15,19}(?!\\d)|(?<!\\d)\\d{17}[\\dXx](?!\\d)")
private const val MAX_SAID_CHARS = 200
private const val ID_HEX_CHARS = 8
private const val MEMORY_FILE = "user-memory/memories.json"
private const val MEMORY_PREFS = "app_server_user_memory"
private const val KEY_MEMORY_ENABLED = "enabled"
private const val TAG = "UserMemory"

internal val MemoryCategory.forModel: String
    get() = when (this) {
        MemoryCategory.IDENTITY -> memoryText("称呼与身份", "name and identity")
        MemoryCategory.PLACES -> memoryText("常去地点", "frequent places")
        MemoryCategory.HOME -> memoryText("设备与家居偏好", "device and home preferences")
        MemoryCategory.MEDIA -> memoryText("娱乐", "entertainment")
        MemoryCategory.TRAVEL -> memoryText("出行习惯", "travel habits")
        MemoryCategory.PEOPLE -> memoryText("家人朋友", "family and friends")
        MemoryCategory.OTHER -> memoryText("其他", "other")
    }
