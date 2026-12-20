@file:JvmName("UserMemoryKt")
@file:JvmMultifileClass

package cc.noharry.agent.appserver.memory

import cc.noharry.agent.appserver.protocol.MAX_MEMORIES
import cc.noharry.agent.appserver.protocol.MAX_MEMORY_CHARS
import cc.noharry.agent.appserver.protocol.MAX_PER_CATEGORY
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.UserMemory
import kotlin.jvm.JvmMultifileClass
import kotlin.jvm.JvmName
import kotlin.time.Clock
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

internal interface MemoryBookOps {
    fun all(): List<UserMemory>
    fun remember(category: MemoryCategory, content: String, source: MemorySource, said: String? = null): MemoryWrite
    fun update(id: String, content: String, category: MemoryCategory?, source: MemorySource, said: String? = null): MemoryWrite
    fun forget(id: String): MemoryWrite
    fun clear(): Boolean
}

internal class MemoryBookCore(
    initial: List<UserMemory> = emptyList(),
    private val memoryPage: String? = null,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val persist: (List<UserMemory>) -> MemoryWrite.Refused? = { null },
) : MemoryBookOps {
    private val lock = MemoryReentrantLock()
    private var memories: List<UserMemory> = initial

    override fun all(): List<UserMemory> = lock.withLock { memories }

    internal fun resetLoaded(items: List<UserMemory>) = lock.withLock {
        memories = items
    }

    override fun remember(category: MemoryCategory, content: String, source: MemorySource, said: String?): MemoryWrite = lock.withLock {
        val text = collapseSingleLine(content)
        memoryContentRefusal(text)?.let { return@withLock it }
        memories.firstOrNull { it.category == category && sameWords(it.content, text) }?.let { return@withLock MemoryWrite.Saved(it, created = false) }
        if (memories.size >= MAX_MEMORIES) return@withLock MemoryWrite.Refused(memoryFullReason(memoryPage), MemoryRefusal.Full)
        if (memories.count { it.category == category } >= MAX_PER_CATEGORY) return@withLock categoryFull(category)
        val stamp = now()
        val memory = UserMemory(newMemoryId(memories), category, text, source, keptWords(said), stamp, stamp)
        val next = memories + memory
        persist(next) ?: run {
            memories = next
            MemoryWrite.Saved(memory, created = true)
        }
    }

    override fun update(id: String, content: String, category: MemoryCategory?, source: MemorySource, said: String?): MemoryWrite = lock.withLock {
        val old = memories.firstOrNull { it.id == id } ?: return@withLock missingMemory(id)
        val text = collapseSingleLine(content)
        memoryContentRefusal(text)?.let { return@withLock it }
        val kind = category ?: old.category
        if (kind != old.category && memories.count { it.category == kind } >= MAX_PER_CATEGORY) return@withLock categoryFull(kind)
        val memory = old.copy(
            category = kind,
            content = text,
            source = source,
            said = if (source == MemorySource.SAID) keptWords(said) ?: old.said else old.said,
            updatedAtMillis = now(),
        )
        val next = memories.map { if (it.id == id) memory else it }
        persist(next) ?: run {
            memories = next
            MemoryWrite.Saved(memory, created = false)
        }
    }

    override fun forget(id: String): MemoryWrite = lock.withLock {
        val old = memories.firstOrNull { it.id == id } ?: return@withLock missingMemory(id)
        val next = memories.filterNot { it.id == id }
        persist(next) ?: run {
            memories = next
            MemoryWrite.Removed(old)
        }
    }

    override fun clear(): Boolean = lock.withLock {
        val refusal = persist(emptyList())
        if (refusal == null) {
            memories = emptyList()
            true
        } else {
            false
        }
    }
}

internal fun missingMemory(id: String) = MemoryWrite.Refused(memoryText("没有这条记忆（$id）", "No memory $id"), MemoryRefusal.Missing(id))

internal fun categoryFull(category: MemoryCategory) = MemoryWrite.Refused(
    memoryText(
        "「${category.forModel}」已经记了 $MAX_PER_CATEGORY 件事：先改掉或删掉一条旧的",
        "\"${category.forModel}\" already holds $MAX_PER_CATEGORY memories: change or delete an old one first",
    ),
    MemoryRefusal.CategoryFull(category),
)

internal fun keptWords(said: String?): String? =
    said?.let(::collapseSingleLine)?.takeIf { sensitiveIn(it) == null }?.take(MAX_SAID_CHARS)?.ifEmpty { null }

internal fun newMemoryId(existing: List<UserMemory>): String {
    while (true) {
        val id = "m" + randomMemoryHex(ID_HEX_CHARS)
        if (existing.none { it.id == id }) return id
    }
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

internal fun memoryFullReason(memoryPage: String?): String = memoryText(
    "已经记了 $MAX_MEMORIES 件事，记满了：" + (memoryPage?.let { "先在 $it 删掉一些" } ?: "先问用户要忘掉哪几条"),
    "$MAX_MEMORIES memories are kept, the most there can be: " +
        (memoryPage?.let { "delete some on $it first" } ?: "ask the user which to forget first"),
)

fun memoryProfileText(memories: List<UserMemory>): String {
    if (memories.isEmpty()) return ""
    val lines = memories.groupBy { it.category }.entries.sortedBy { it.key.ordinal }.map { (category, items) ->
        "- ${category.forModel}" + memoryText("：", ": ") + items.joinToString(memoryText("；", "; ")) { it.content }
    }
    return memoryText(
        "关于用户（用户亲口告诉你的，自然地用上，不要逐条念出来，也不要说是从记录里看到的）：",
        "About the user (what the user told you themself: use it naturally, don't read it out item by item, and don't say it came from a record):",
    ) + "\n" + lines.joinToString("\n")
}

internal fun collapseSingleLine(raw: String): String = raw.trim().replace(WHITESPACE_RUN, " ")

internal fun sameWords(a: String, b: String): Boolean = a.filterNot(::isSpaceOrPunctuation) == b.filterNot(::isSpaceOrPunctuation)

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
    return (root["memories"] as? JsonArray).orEmpty().mapNotNull(::decodeMemoryEntry)
}

/**
 * Strictly parses a serialized memory book, returning `null` if the payload is malformed,
 * lacks the `memories` array, or contains unreadable entries so corrupt books are never
 * silently treated as empty and overwritten.
 */
internal fun decodeMemoriesStrict(text: String): List<UserMemory>? {
    val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
    val array = root["memories"] as? JsonArray ?: return null
    val out = ArrayList<UserMemory>(array.size)
    for (element in array) {
        val decoded = decodeMemoryEntry(element) ?: return null
        out += decoded
    }
    return out
}

private fun decodeMemoryEntry(element: kotlinx.serialization.json.JsonElement): UserMemory? {
    val item = element as? JsonObject ?: return null
    fun string(name: String) = (item[name] as? JsonPrimitive)?.contentOrNull
    fun long(name: String) = (item[name] as? JsonPrimitive)?.longOrNull ?: 0L
    val id = string("id")?.takeIf(String::isNotBlank) ?: return null
    val category = MemoryCategory.byId(string("category")) ?: return null
    val content = string("content")?.takeIf(String::isNotBlank) ?: return null
    return UserMemory(id, category, content, MemorySource.byId(string("source")), string("said"), long("createdAt"), long("updatedAt"))
}

private val WHITESPACE_RUN = Regex("\\s+")
private val SECRET_WORDS = Regex(
    "(?:密码|口令|验证码|动态码|秘钥|密钥|私钥|password|passcode|passphrase|otp|verification\\s+code|api[\\s_-]?key|secret[\\s_-]?key|sk-[A-Za-z0-9]{10,})",
    RegexOption.IGNORE_CASE,
)
private val LONG_NUMBER_PATTERN = Regex("(?<!\\d)(?:\\d[\\s-]?){15,19}(?!\\d)|(?<!\\d)\\d{17}[\\dXx](?!\\d)")
private const val MAX_SAID_CHARS = 200
private const val ID_HEX_CHARS = 8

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
