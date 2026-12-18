package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.protocol.view.SHOW_HTML_TOOL
import cc.noharry.agent.appserver.protocol.view.parseJsonObject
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
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class PageToolProvider(
    private val onScreen: () -> Boolean,
    private val cards: () -> Boolean = { false },
    private val save: (sessionId: String, html: String) -> String,
    private val onSaved: suspend (sessionId: String, reference: String, title: String, html: String) -> Unit = { _, _, _, _ -> },
) : ToolProvider, ToolPrefetchProvider, ToolCatalogCacheIdentity {
    constructor(
        context: Context,
        onScreen: () -> Boolean,
        cards: () -> Boolean,
        onSaved: suspend (sessionId: String, reference: String, title: String, html: String) -> Unit = { _, _, _, _ -> },
    ) : this(
        onScreen = onScreen,
        cards = cards,
        save = { sessionId, html -> saveDrawnPage(context.applicationContext ?: context, sessionId, html) },
        onSaved = onSaved,
    )

    override val providerId: String = PAGE_TOOL_SERVER_ID
    override val displayName: String get() = pageText("画界面", "Pages")
    override val catalogCacheIdentity: String get() = "app-server:$PAGE_TOOL_SERVER_ID:v5:${pageText("zh", "en")}${if (cards()) ":cards" else ""}"
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()
    override val remotePrefetchEnabled: Boolean get() = false

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = SHOW_HTML_TOOL,
            title = pageText("画界面", "Draw a page"),
            description = pageText(SHOW_HTML_DESCRIPTION, SHOW_HTML_DESCRIPTION_EN) + if (cards()) cardsNote() else "",
            inputSchemaJson = showHtmlSchema(),
            effectKind = "READ_ONLY",
        ),
    )

    override fun localToolNames(request: ToolPrefetchRequest): List<String> =
        if (onScreen()) listOf(SHOW_HTML_TOOL) else emptyList()

    override suspend fun prefetchTools(request: ToolPrefetchRequest, trace: ToolPrefetchTrace): List<String> = emptyList()

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != SHOW_HTML_TOOL) return failure("UNKNOWN_TOOL", "Unknown tool: $toolName")
        if (!onScreen()) return failure("PAGE_NOT_ON_SCREEN", "The conversation is not on screen, so nobody would see the page.")
        val args = parseJsonObject(argumentsJson) ?: return failure("ARGUMENT_INVALID", "Arguments must be an object.")
        val title = args["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val html = args["html"]?.jsonPrimitive?.contentOrNull.orEmpty()
        pageProblem(title, html)?.let { return failure("PAGE_INVALID", it) }
        val reference = try {
            withContext(Dispatchers.IO) { save(context.sessionId, html) }
        } catch (unsaved: IOException) {
            return failure("PAGE_NOT_SAVED", "The page could not be saved (${unsaved.message}).")
        }
        onSaved(context.sessionId, reference, title, html)
        return ToolCallResult(
            success = true,
            resultJson = buildJsonObject {
                put("ok", true)
                put("page", reference)
                put("title", title)
                put("message", pageText("已显示在对话里。用一两句话说明要点，不要复述页面内容。", "Shown in the conversation. Summarize in one or two sentences."))
            }.toString(),
            trace = ToolCallTrace(validationOk = true, validationCode = "OK"),
        )
    }

    private fun failure(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", "$message " + pageText("没有显示；改正后再试或直接用文字回答。", "Not shown: fix and retry, or answer in words."))
        }.toString(),
        trace = ToolCallTrace(validationOk = false, validationCode = code, validationMessage = message),
    )
}

internal fun pageProblem(title: String, html: String): String? {
    when {
        title.isBlank() -> return "title is required."
        html.isBlank() -> return "html is required."
        html.length > MAX_PAGE_CHARS -> return "The page has ${html.length} characters; keep it under $MAX_PAGE_CHARS."
    }
    val external = EXTERNAL_LOAD.find(html)?.value ?: return null
    return "The page loads from the network ($external…), but the screen is offline: inline all styles, scripts, and SVG."
}

private val EXTERNAL_LOAD = Regex("<(?:script|link|img|iframe)\\b[^>]{0,512}?\\b(?:src|href)\\s*=\\s*[\"']?(?:https?:)?//", RegexOption.IGNORE_CASE)
internal const val MAX_PAGE_CHARS = 200_000
internal const val PAGE_TOOL_SERVER_ID = "pages"

private val SHOW_HTML_DESCRIPTION =
    "画界面：把复杂对比、图表、行程、报告、清单或交互小工具画成离线 HTML 页面嵌入对话，样式与脚本全内联，禁用外部资源。"
private val SHOW_HTML_DESCRIPTION_EN =
    "Draw a page: render structured comparisons, charts, itineraries, checklists or interactive widgets as offline inline HTML without external network loads."

private fun cardsNote(): String = pageText(
    "不要用它代替 show_card 和 offer_*：直接操作控制仍用卡片工具。",
    " Do not use it in place of show_card and offer_* for direct controls.",
)

private fun showHtmlSchema(): String =
    """{"type":"object","additionalProperties":false,"required":["title","html"],"properties":{""" +
        """"title":{"type":"string","description":"${pageText("页面标题", "page title")}"},""" +
        """"html":{"type":"string","description":"${pageText("完整离线 HTML 页面", "complete offline HTML page")}"}}}"""
