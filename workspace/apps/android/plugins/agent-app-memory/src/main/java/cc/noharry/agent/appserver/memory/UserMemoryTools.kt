package cc.noharry.agent.appserver.memory

import android.content.Context
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemorySource
import cc.noharry.agent.appserver.protocol.UserMemory
import cc.noharry.agent.session.ContextContribution
import cc.noharry.agent.session.ContextContributionRequest
import cc.noharry.agent.session.ContextContributor
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCallTrace
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolPrefetchProvider
import cc.noharry.agent.spi.ToolPrefetchRequest
import cc.noharry.agent.spi.ToolPrefetchTrace
import cc.noharry.agent.spi.ToolProvider
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal class UserMemoryToolProvider(
    private val enabled: () -> Boolean,
    private val memoryPage: String? = UserMemoryStore.page,
    private val write: (change: (UserMemoryBook) -> MemoryWrite) -> MemoryWrite,
) : ToolProvider, ToolPrefetchProvider, ToolCatalogCacheIdentity {
    constructor(context: Context, page: String? = UserMemoryStore.page) : this(
        enabled = { userMemoryEnabled(context.applicationContext ?: context) },
        memoryPage = page,
        write = { change -> UserMemoryStore.write(context.applicationContext ?: context, change) },
    )

    override val providerId: String = USER_MEMORY_SERVER_ID
    override val displayName: String get() = memoryText("记忆", "Memory")
    override val catalogCacheIdentity: String get() = "app-server:$USER_MEMORY_SERVER_ID:v3:${memoryText("zh", "en")}"
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
    override val remotePrefetchEnabled: Boolean get() = false

    override suspend fun listTools(): List<ToolDescriptor> =
        if (!enabled()) emptyList()
        else listOf(
            ToolDescriptor(
                name = USER_MEMORY_TOOL,
                title = memoryText("记住用户的事", "Remember things about the user"),
                description = userMemoryDescription(memoryPage),
                inputSchemaJson = userMemorySchema(),
                effectKind = "READ_ONLY",
            ),
        )

    override fun localToolNames(request: ToolPrefetchRequest): List<String> =
        if (enabled() && matchesMemoryCue(request.input)) listOf(USER_MEMORY_TOOL) else emptyList()

    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> = emptyList()

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != USER_MEMORY_TOOL) return failure("UNKNOWN_TOOL", "Unknown memory tool: $toolName", validation = false)
        if (!enabled()) return failure("MEMORY_DISABLED", memoryText("记忆已经关了：这次什么也没记", "Memory is switched off"), validation = true)
        val arguments = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return failure("ARGUMENT_INVALID", "Arguments must be a JSON object.", validation = false)
        fun string(name: String) = (arguments[name] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }
        val category = MemoryCategory.byId(string("category"))
        val content = string("content")
        val id = string("id")
        val said = string("said")
        val action = string("action")
        val result = when {
            action == "remember" && category != null && content != null ->
                write { it.remember(category, content, MemorySource.SAID, said) }
            action == "update" && id != null && content != null ->
                write { it.update(id, content, category, MemorySource.SAID, said) }
            action == "forget" && id != null -> write { it.forget(id) }
            else -> MemoryWrite.Refused(
                action?.let(::missingArguments) ?: memoryText("action 只能是 remember、update 或 forget", "action must be remember, update or forget"),
                MemoryRefusal.Arguments,
            )
        }
        return outcome(result)
    }

    private fun outcome(result: MemoryWrite): ToolCallResult = when (result) {
        is MemoryWrite.Saved ->
            success(result.memory, if (result.created) memoryText("已记住", "Remembered") else memoryText("已更新或已经记着了", "Updated, or already remembered"))
        is MemoryWrite.Removed -> success(result.memory, memoryText("已忘掉", "Forgotten"))
        is MemoryWrite.Refused -> failure("NOT_SAVED", result.reason, validation = true)
    }

    private fun success(memory: UserMemory, done: String): ToolCallResult = ToolCallResult(
        success = true,
        resultJson = buildJsonObject {
            put("ok", true)
            put("id", memory.id)
            put("category", memory.category.id)
            put("content", memory.content)
            val where = memoryPage?.let { memoryText("；用户可以在 $it 查看和修改", "; the user can see and change it on $it") }.orEmpty()
            put("message", memoryText("$done。用一句话告诉用户，复述记下或忘掉的内容$where。", "$done. Tell the user in one sentence, restating what was remembered or forgotten$where."))
        }.toString(),
        trace = ToolCallTrace(validationOk = true, validationCode = "OK"),
    )

    private fun failure(code: String, message: String, validation: Boolean): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
        }.toString(),
        trace = ToolCallTrace(validationOk = validation, validationCode = code, validationMessage = message.takeIf { !validation }),
    )
}

internal class UserMemoryContextContributor(
    private val memories: () -> List<UserMemory>,
) : ContextContributor {
    constructor(context: Context) : this({ UserMemoryStore.inUse(context.applicationContext ?: context) })

    override suspend fun contribute(request: ContextContributionRequest): ContextContribution? {
        val all = memories()
        if (all.isEmpty()) return null
        val text = memoryProfileText(all).take(request.maxChars)
        if (text.isBlank()) return null
        return ContextContribution(namespace = USER_MEMORY_SERVER_ID, systemBlocks = listOf(text))
    }
}

internal const val USER_MEMORY_TOOL = "user_memory"
internal const val USER_MEMORY_SERVER_ID = "memory"

private val MEMORY_CUES_ZH = listOf(
    "记住", "记一下", "记下", "别忘", "忘掉", "忘了吧", "别记", "不用记", "记得我", "记得什么", "叫我", "我叫", "称呼",
    "我家", "我住", "我公司", "我单位", "我喜欢", "我爱听", "我不喜欢", "我一般", "我习惯", "我平时", "我老婆", "我老公",
    "我媳妇", "我儿子", "我女儿", "我妈", "我爸", "我生日",
)
private val MEMORY_CUES_EN = listOf(
    "remember", "forget", "call me", "my name is", "my home", "i live", "my office", "i work at", "i like", "i love",
    "i don't like", "i usually", "i always", "my wife", "my husband", "my son", "my daughter", "my mom", "my dad",
    "my birthday",
)

internal fun matchesMemoryCue(input: String): Boolean {
    val lower = input.lowercase()
    return MEMORY_CUES_ZH.any { it in input } || MEMORY_CUES_EN.any { it in lower }
}

private fun missingArguments(action: String): String? = when (action) {
    "remember" -> memoryText("remember 需要 category 和 content", "remember needs category and content")
    "update" -> memoryText("update 需要 id 和 content", "update needs id and content")
    "forget" -> memoryText("forget 需要 id", "forget needs id")
    else -> null
}

private fun userMemoryDescription(memoryPage: String?) = memoryText(
    "记住/修改/忘掉关于用户本人的长期信息（用户画像${memoryPage?.let { "，$it" }.orEmpty()}）。" +
        "只记用户亲口说且以后有用的偏好、称呼、地点和家人；不记密码、验证码、证件号或银行卡号。",
    "Remember, change or forget lasting facts about the user${memoryPage?.let { " ($it)" }.orEmpty()}. " +
        "Keep only user-stated preferences, name, places and family; never keep passwords, codes, IDs or card numbers.",
)

private fun userMemorySchema(): String =
    """{"type":"object","properties":{""" +
        """"action":{"type":"string","enum":["remember","update","forget"]},""" +
        """"category":{"type":"string","enum":["identity","places","home","media","travel","people","other"]},""" +
        """"content":{"type":"string","minLength":1,"maxLength":100},""" +
        """"id":{"type":"string"},""" +
        """"said":{"type":"string","maxLength":200}},""" +
        """"required":["action"],"additionalProperties":false}"""
