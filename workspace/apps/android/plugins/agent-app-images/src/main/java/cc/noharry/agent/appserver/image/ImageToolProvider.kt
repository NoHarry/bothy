package cc.noharry.agent.appserver.image
import android.content.Context
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.agent.appserver.protocol.view.IMAGE_GENERATE_TOOL
import cc.noharry.agent.appserver.runtime.modelText
import cc.noharry.agent.appserver.tools.SchemaValidation
import cc.noharry.agent.appserver.tools.validateInputSchema
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCallTrace
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.mcp.McpClientProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * `image_generate`: draws with the 生图模型 from Settings and saves the picture in app-private storage.
 * The result carries only a reference, never image bytes; the overlay shows the picture from
 * the reference. Mounted only while the image model is enabled and has a key. [shownOn] is where the host's screens
 * show it ([ImagesPlugin]), which the words name; null names nowhere. A picture goes on the [PictureBoard] only while
 * [board] says so: the plugin's say so while it runs, so a run that goes on after it stopped leaves nothing there.
 */
internal class ImageToolProvider(
    private val shownOn: String? = null,
    private val board: () -> Boolean = { true },
    private val generate: suspend (prompt: String, sessionId: String) -> ImageResult,
) : McpClientProvider, ToolCatalogCacheIdentity {
    constructor(context: Context, shownOn: String?, board: () -> Boolean, facts: cc.noharry.agent.appserver.server.PluginFacts) : this(shownOn, board, { prompt, sessionId ->
        val app = context.applicationContext
        ImageGenerator(app).generate(loadImageModelConfig(app), prompt, sessionId, save = { bytes ->
            saveLoggedImage(facts, sessionId, prompt, bytes)
        })
    })

    override val serverId: String = IMAGE_TOOL_SERVER_ID
    override val displayName: String get() = modelText("生图模型", "Image model")
    override val catalogCacheIdentity: String get() = "app-server:$IMAGE_TOOL_SERVER_ID:v2:${modelText("zh", "en")}"
    @OptIn(ExperimentalAgentRuntimeApi::class)
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> = listOf(
        ToolDescriptor(
            name = IMAGE_GENERATE_TOOL,
            title = modelText("生成图片", "Generate a picture"),
            description = imageGenerateDescription(shownOn),
            inputSchemaJson = imageGenerateSchema(),
        ),
    )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != IMAGE_GENERATE_TOOL) return failure("UNKNOWN_TOOL", "Unknown image tool: $toolName", validation = false)
        val invalid = validateInputSchema(imageGenerateSchema(), argumentsJson) as? SchemaValidation.Invalid
        if (invalid != null) return failure(invalid.code, invalid.message, validation = false)
        val prompt = Json.parseToJsonElement(argumentsJson).jsonObject["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (board()) PictureBoard.drawing(context.requestId, prompt)
        // Saved under the run's session, so deleting that session deletes the picture too.
        val result = try {
            generate(prompt, context.sessionId).also { outcome ->
                if (outcome is ImageResult.Success && board()) PictureBoard.drawn(context.requestId, outcome.image.reference, prompt)
            }
        } finally {
            PictureBoard.settle(context.requestId)
        }
        return when (result) {
            is ImageResult.Success -> ToolCallResult(
                success = true,
                resultJson = buildJsonObject {
                    put("ok", true)
                    putJsonObject("image") {
                        put("reference", result.image.reference)
                        put("width", result.image.width)
                        put("height", result.image.height)
                    }
                    put("elapsedMs", result.image.elapsedMillis)
                    put(
                        "message",
                        modelText(
                            "图片已生成，屏幕上正在显示。用一句话告诉用户画好了，不要描述文件路径。",
                            "The picture is ready and showing on the screen. Tell the user in one sentence that it is done; do not mention the file path.",
                        ),
                    )
                }.toString(),
                trace = ToolCallTrace(validationOk = true, validationCode = "OK"),
            )
            is ImageResult.Failure -> failure("IMAGE_GENERATION_FAILED", result.message, validation = true)
        }
    }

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

/**
 * Pictures the image tool is drawing or drew, by the run's request ID, for views that see only the A2A wire (text
 * only): an A2A task's run uses the task ID as its request ID, so client mode talking to this car's own server, and
 * its mirrors, find the picture of the task on screen. In-process only; bounded to the latest few. Emptied when the
 * plugin stops ([ImagesPlugin]); a run that still draws then leaves nothing on it ([ImageToolProvider]'s `board`).
 */
internal object PictureBoard {
    private val pictures = object : LinkedHashMap<String, GeneratedPicture>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GeneratedPicture>?): Boolean =
            size > MAX_BOARD_PICTURES
    }

    private val shown = MutableStateFlow<Map<String, GeneratedPicture>>(emptyMap())

    /** Every picture by request ID, for the A2A card; a new value after every change. */
    val all: StateFlow<Map<String, GeneratedPicture>> = shown.asStateFlow()

    @Synchronized fun drawing(requestId: String, prompt: String) {
        pictures[requestId] = GeneratedPicture(null, prompt)
        shown.value = LinkedHashMap(pictures)
    }

    @Synchronized fun drawn(requestId: String, reference: String, prompt: String) {
        pictures[requestId] = GeneratedPicture(reference, prompt)
        shown.value = LinkedHashMap(pictures)
    }

    /** A call that ended without a picture (failed or cancelled) leaves no frame behind; an earlier picture stays. */
    @Synchronized internal fun settle(requestId: String) {
        if (pictures[requestId]?.reference == null && pictures.remove(requestId) != null) shown.value = LinkedHashMap(pictures)
    }

    @Synchronized fun forTask(taskId: String): GeneratedPicture? = pictures[taskId]

    /** The plugin stopped: nothing is left on the board. */
    @Synchronized internal fun clear() {
        pictures.clear()
        shown.value = emptyMap()
    }

    private const val MAX_BOARD_PICTURES = 16
}

internal const val IMAGE_TOOL_SERVER_ID = "image_gen"
/** The tool's description; [shownOn], when the host has it, is where the picture appears. */
private fun imageGenerateDescription(shownOn: String?) = modelText(
    """
    生成图片 / 画图 / 生图 / 画一张 / 插画 / 壁纸 / 海报 / 头像（image generation, draw a picture）：
    按文字描述生成一张图片${shownOn?.let { "，并直接显示在$it" }.orEmpty()}。prompt 写清主体、场景、风格、光线和构图；
    用户用中文描述时直接用中文。生成需要 15–30 秒，每个请求只调用一次；完成后用一句话告诉用户画好了。
    """.trimIndent().replace("\n", ""),
    """
    Image generation (draw a picture, an illustration, a wallpaper, a poster, an avatar): makes one picture from a text
    description${shownOn?.let { " and shows it right away $it" }.orEmpty()}. In prompt, spell out the subject, scene, style, lighting and
    composition, in the user's own language. It takes 15–30 seconds, so call it once per request; when it is done, tell the user
    in one sentence.
    """.trimIndent().replace("\n", " "),
)
private fun imageGenerateSchema(): String =
    """{"type":"object","properties":{"prompt":{"type":"string","minLength":1,"maxLength":1000,""" +
        """"description":"${modelText("画面描述：主体、场景、风格、光线、构图", "what to draw: subject, scene, style, lighting, composition")}"}},""" +
        """"required":["prompt"],"additionalProperties":false}"""
