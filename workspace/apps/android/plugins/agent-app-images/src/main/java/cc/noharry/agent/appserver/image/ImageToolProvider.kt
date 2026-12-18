package cc.noharry.agent.appserver.image

import android.content.Context
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.agent.appserver.protocol.view.IMAGE_GENERATE_TOOL
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolCallTrace
import cc.noharry.agent.spi.ToolCatalogCacheIdentity
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal class ImageToolProvider(
    private val ready: () -> Boolean = { true },
    private val shownOn: String? = null,
    private val board: () -> Boolean = { true },
    private val generate: suspend (prompt: String, sessionId: String) -> ImageResult,
) : ToolProvider, ToolCatalogCacheIdentity {
    constructor(
        context: Context,
        shownOn: String?,
        board: () -> Boolean,
        bridge: PluginRuntimeBridge?,
    ) : this(
        ready = { loadImageModelConfig(context.applicationContext ?: context).ready },
        shownOn = shownOn,
        board = board,
        generate = { prompt, sessionId ->
            val app = context.applicationContext ?: context
            ImageGenerator(app).generate(loadImageModelConfig(app), prompt, sessionId).also { result ->
                if (result is ImageResult.Success) recordGeneratedPicture(bridge, sessionId, prompt, result.image)
            }
        },
    )

    override val providerId: String = IMAGE_TOOL_SERVER_ID
    override val displayName: String get() = imageText("生图模型", "Image model")
    override val catalogCacheIdentity: String get() = "app-server:$IMAGE_TOOL_SERVER_ID:v3:${imageText("zh", "en")}"
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()

    override suspend fun listTools(): List<ToolDescriptor> =
        if (!ready()) emptyList()
        else listOf(
            ToolDescriptor(
                name = IMAGE_GENERATE_TOOL,
                title = imageText("生成图片", "Generate a picture"),
                description = imageGenerateDescription(shownOn),
                inputSchemaJson = imageGenerateSchema(),
                effectKind = "MUTATING",
            ),
        )

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != IMAGE_GENERATE_TOOL) return failure("UNKNOWN_TOOL", "Unknown image tool: $toolName", validation = false)
        if (!ready()) return failure("IMAGE_MODEL_NOT_READY", "Image model is disabled or missing an API key.", validation = true)
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return failure("ARGUMENT_INVALID", "Arguments must be a JSON object.", validation = false)
        val prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (prompt.isEmpty() || prompt.length > 1000) return failure("ARGUMENT_INVALID", "prompt must be 1..1000 chars.", validation = false)
        if (board()) PictureBoard.drawing(context.requestId, prompt)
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
                    put("message", imageText("图片已生成，用一句话告诉用户即可。", "Picture ready; tell the user concisely."))
                }.toString(),
                trace = ToolCallTrace(validationOk = true, validationCode = "OK"),
            )
            is ImageResult.Failure -> failure("IMAGE_GENERATION_FAILED", result.message, validation = true)
        }
    }

    private fun failure(code: String, message: String, validation: Boolean): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        trace = ToolCallTrace(validationOk = validation, validationCode = code, validationMessage = message.takeIf { !validation }),
    )
}

internal object PictureBoard {
    private val pictures = object : LinkedHashMap<String, GeneratedPicture>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, GeneratedPicture>?): Boolean = size > MAX_BOARD_PICTURES
    }
    private val shown = MutableStateFlow<Map<String, GeneratedPicture>>(emptyMap())
    val all: StateFlow<Map<String, GeneratedPicture>> = shown.asStateFlow()

    @Synchronized fun drawing(requestId: String, prompt: String) {
        pictures[requestId] = GeneratedPicture(null, prompt)
        shown.value = LinkedHashMap(pictures)
    }

    @Synchronized fun drawn(requestId: String, reference: String, prompt: String) {
        pictures[requestId] = GeneratedPicture(reference, prompt)
        shown.value = LinkedHashMap(pictures)
    }

    @Synchronized internal fun settle(requestId: String) {
        if (pictures[requestId]?.reference == null && pictures.remove(requestId) != null) shown.value = LinkedHashMap(pictures)
    }

    @Synchronized internal fun clear() {
        pictures.clear()
        shown.value = emptyMap()
    }

    private const val MAX_BOARD_PICTURES = 16
}

internal const val IMAGE_TOOL_SERVER_ID = "image_gen"

private fun imageGenerateDescription(shownOn: String?) = imageText(
    "生成图片：按文字描述生成一张图片${shownOn?.let { "并显示在$it" }.orEmpty()}。",
    "Generate a picture from a text prompt${shownOn?.let { " and display it $it" }.orEmpty()}.",
)

private fun imageGenerateSchema(): String =
    """{"type":"object","properties":{"prompt":{"type":"string","minLength":1,"maxLength":1000}},"required":["prompt"],"additionalProperties":false}"""
