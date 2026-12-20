@file:JvmName("ImageModelConfigKt")
@file:JvmMultifileClass

package cc.noharry.agent.appserver.image

import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.GeneratedImageResult
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.ImageModelProblem
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.jvm.JvmMultifileClass
import kotlin.jvm.JvmName
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

val ImageModelProblem.code: FindingCode
    get() = when (this) {
        ImageModelProblem.BASE_URL_SCHEME -> FindingCode.IMAGE_PROBLEM_BASE_URL_SCHEME
        ImageModelProblem.BASE_URL_PARTS -> FindingCode.IMAGE_PROBLEM_BASE_URL_PARTS
        ImageModelProblem.MODEL_WHITESPACE -> FindingCode.IMAGE_PROBLEM_MODEL_WHITESPACE
        ImageModelProblem.NO_MODEL -> FindingCode.IMAGE_PROBLEM_NO_MODEL
        ImageModelProblem.SIZE -> FindingCode.IMAGE_PROBLEM_SIZE
        ImageModelProblem.TIMEOUT -> FindingCode.IMAGE_PROBLEM_TIMEOUT
        ImageModelProblem.NO_KEY -> FindingCode.IMAGE_PROBLEM_NO_KEY
        ImageModelProblem.KEY_WHITESPACE -> FindingCode.IMAGE_PROBLEM_KEY_WHITESPACE
        ImageModelProblem.KEY_NOT_REMOVED -> FindingCode.IMAGE_PROBLEM_KEY_NOT_REMOVED
        ImageModelProblem.NOT_SAVED -> FindingCode.IMAGE_PROBLEM_NOT_SAVED
        ImageModelProblem.KEY_NOT_SAVED -> FindingCode.IMAGE_PROBLEM_KEY_NOT_SAVED
    }

internal const val EMBEDDED_ENABLED = "IMAGE_MODEL_ENABLED"
internal const val EMBEDDED_BASE_URL = "IMAGE_MODEL_BASE_URL"
internal const val EMBEDDED_MODEL = "IMAGE_MODEL_NAME"
internal const val EMBEDDED_API_KEY = "IMAGE_MODEL_API_KEY"
internal const val EMBEDDED_SIZE = "IMAGE_MODEL_SIZE"

val IMAGE_MODEL_EMBEDDED_KEYS = setOf(EMBEDDED_ENABLED, EMBEDDED_BASE_URL, EMBEDDED_MODEL, EMBEDDED_API_KEY, EMBEDDED_SIZE)

internal sealed interface ImageResult {
    data class Success(val image: GeneratedImageResult) : ImageResult
    data class Failure(val message: String, val elapsedMillis: Long) : ImageResult
}

/** What an images/generations response carried for its first image. */
internal sealed interface ImagePayload {
    class Inline(val bytes: ByteArray) : ImagePayload
    data class Remote(val url: String) : ImagePayload
}

internal fun imageRequestBody(config: ImageModelConfig, prompt: String): JsonObject = buildJsonObject {
    put("model", config.model)
    put("prompt", prompt)
    put("n", 1)
    if (config.size.isNotBlank()) put("size", config.size)
}

/** The first image of an images/generations response: inline base64 wins over a URL. */
@OptIn(ExperimentalEncodingApi::class)
internal fun parseImagePayload(response: JsonObject): ImagePayload? {
    val first = response["data"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
    first["b64_json"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { encoded ->
        val cleaned = encoded.substringAfter("base64,").filterNot(Char::isWhitespace)
        return ImagePayload.Inline(Base64.decode(cleaned))
    }
    return first["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        ?.let(ImagePayload::Remote)
}

internal fun revisedPrompt(response: JsonObject): String? =
    response["data"]?.jsonArray?.firstOrNull()?.jsonObject?.get("revised_prompt")?.jsonPrimitive?.contentOrNull

internal suspend fun recordGeneratedPicture(
    bridge: PluginRuntimeBridge?,
    sessionId: String,
    prompt: String,
    result: GeneratedImageResult,
) {
    val runtimeBridge = bridge ?: return
    if (sessionId.isBlank()) return
    val payload = buildJsonObject {
        put("reference", result.reference)
        put("prompt", prompt)
        put("width", result.width)
        put("height", result.height)
        put("bytes", result.bytes)
    }.toString()
    runCatching {
        runtimeBridge.contributeExtension(
            sessionId = SessionId(sessionId),
            contribution = ExtensionContribution(
                operationId = "images-${randomImageUuid()}",
                streamId = sessionId,
                events = listOf(ExtensionEventRecord(namespace = IMAGES_PLUGIN_ID, eventType = "picture_generated", payloadJson = payload)),
            ),
        )
    }
}

internal fun screenFileName(prefix: String, nowMillis: Long = Clock.System.now().toEpochMilliseconds()): String =
    "$prefix-$nowMillis-${randomImageUuid().replace("-", "").take(8)}"

internal fun imageExtension(bytes: ByteArray): String = when {
    bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
    bytes.size >= 12 && bytes[0] == 0x52.toByte() && bytes[8] == 0x57.toByte() -> "webp"
    else -> "jpg"
}

internal fun imageMimeType(bytes: ByteArray): String = when (imageExtension(bytes)) {
    "png" -> "image/png"
    "webp" -> "image/webp"
    else -> "image/jpeg"
}

/** Pure-KMP PNG/JPEG/WebP pixel dimension decoder (no platform Bitmap dependency). */
internal fun decodeImageDimensions(bytes: ByteArray): Pair<Int, Int>? = when (imageExtension(bytes)) {
    "png" -> decodePngDimensions(bytes)
    "webp" -> decodeWebpDimensions(bytes)
    else -> decodeJpegDimensions(bytes)
}

private fun decodePngDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 24) return null
    val w = readBe32(bytes, 16)
    val h = readBe32(bytes, 20)
    return (w to h).takeIf { w > 0 && h > 0 }
}

private fun decodeJpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return null
    var offset = 2
    while (offset + 4 <= bytes.size) {
        if (bytes[offset] != 0xFF.toByte()) return null
        while (offset < bytes.size && bytes[offset] == 0xFF.toByte()) offset++
        if (offset >= bytes.size) return null
        val marker = bytes[offset++].toInt() and 0xFF
        if (marker == 0xD9 || marker == 0xDA) return null
        if (offset + 2 > bytes.size) return null
        val segmentLen = readBe16(bytes, offset)
        if (segmentLen < 2 || offset + segmentLen > bytes.size) return null
        if (marker in JPEG_SOF_MARKERS && segmentLen >= 7) {
            val h = readBe16(bytes, offset + 3)
            val w = readBe16(bytes, offset + 5)
            return (w to h).takeIf { w > 0 && h > 0 }
        }
        offset += segmentLen
    }
    return null
}

private fun decodeWebpDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 30) return null
    val chunk = bytes.decodeToString(12, 16)
    return when (chunk) {
        "VP8 " -> {
            val w = readLe16(bytes, 26) and 0x3FFF
            val h = readLe16(bytes, 28) and 0x3FFF
            (w to h).takeIf { w > 0 && h > 0 }
        }
        "VP8L" -> {
            val bits = readLe32(bytes, 21)
            val w = (bits and 0x3FFF) + 1
            val h = ((bits ushr 14) and 0x3FFF) + 1
            (w to h).takeIf { w > 0 && h > 0 }
        }
        "VP8X" -> {
            val w = readLe24(bytes, 24) + 1
            val h = readLe24(bytes, 27) + 1
            (w to h).takeIf { w > 0 && h > 0 }
        }
        else -> null
    }
}

private fun readBe16(b: ByteArray, o: Int): Int = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)
private fun readBe32(b: ByteArray, o: Int): Int = (readBe16(b, o) shl 16) or readBe16(b, o + 2)
private fun readLe16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
private fun readLe24(b: ByteArray, o: Int): Int = readLe16(b, o) or ((b[o + 2].toInt() and 0xFF) shl 16)
private fun readLe32(b: ByteArray, o: Int): Int = readLe16(b, o) or (readLe16(b, o + 2) shl 16)

private val JPEG_SOF_MARKERS = setOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)
internal const val IMAGE_TEST_SESSION = "image-model-test"
internal const val TEST_IMAGES_KEPT = 3
internal const val IMAGES_PLUGIN_ID = "images"
