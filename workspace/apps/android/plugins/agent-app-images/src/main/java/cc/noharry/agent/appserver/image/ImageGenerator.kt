package cc.noharry.agent.appserver.image

import android.content.Context
import android.graphics.BitmapFactory
import cc.noharry.agent.appserver.protocol.GeneratedImageResult
import cc.noharry.agent.appserver.protocol.ImageModelConfig
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody

/**
 * Android OkHttp + BitmapFactory implementation calling an OpenAI-compatible image endpoint.
 */
internal class ImageGenerator(private val context: Context) {
    suspend fun generate(
        config: ImageModelConfig,
        prompt: String,
        sessionId: String,
        keep: Int = MAX_KEPT_IMAGES,
        save: (suspend (ByteArray) -> GeneratedImageResult)? = null,
    ): ImageResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        fun failure(message: String) = ImageResult.Failure(message, System.currentTimeMillis() - started)
        val key = loadImageModelKey(context)
        when {
            key.isEmpty() -> return@withContext failure("No API key is stored for the image model.")
            config.validationError() != null -> return@withContext failure(config.validationError().orEmpty())
            prompt.isBlank() -> return@withContext failure("The prompt is empty.")
        }
        val client = SHARED_CLIENT.newBuilder().callTimeout(config.timeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(config.timeoutMillis, TimeUnit.MILLISECONDS).build()
        try {
            val body = imageRequestBody(config, prompt).toString().toRequestBody(JSON_MEDIA_TYPE)
            val request = Request.Builder().url("${config.baseUrl.trimEnd('/')}/images/generations")
                .header("Authorization", "Bearer $key").post(body).build()
            val reply = client.newCall(request).await(MAX_RESPONSE_BYTES)
            val raw = reply.body.toString(Charsets.UTF_8)
            if (!reply.ok) return@withContext failure("HTTP ${reply.code}: ${raw.replace(key, "***").take(ERROR_BODY_CHARS)}")
            val response = Json.parseToJsonElement(raw).jsonObject
            val bytes = when (val payload = parseImagePayload(response)) {
                is ImagePayload.Inline -> payload.bytes
                is ImagePayload.Remote -> {
                    val image = client.newCall(Request.Builder().url(payload.url).build()).await(MAX_IMAGE_BYTES)
                    if (!image.ok) return@withContext failure("Image download failed: HTTP ${image.code}")
                    image.body
                }
                null -> return@withContext failure("The response carried no image: ${raw.take(ERROR_BODY_CHARS)}")
            }
            val saved = save?.invoke(bytes) ?: saveGeneratedImage(sessionPicturesDir(context, sessionId), bytes, keep)
            ImageResult.Success(saved.copy(revisedPrompt = revisedPrompt(response), elapsedMillis = System.currentTimeMillis() - started))
        } catch (error: IOException) {
            failure("Network error: ${error.message ?: error.javaClass.simpleName}")
        } catch (error: IllegalArgumentException) {
            failure("Unreadable response: ${error.message ?: error.javaClass.simpleName}")
        }
    }
}

private class HttpReply(val code: Int, val ok: Boolean, val body: ByteArray)

private suspend fun Call.await(maxBytes: Long): HttpReply = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

        override fun onResponse(call: Call, response: Response) {
            val reply = try {
                response.use { HttpReply(it.code, it.isSuccessful, it.body?.let { body -> readCapped(body, maxBytes) } ?: ByteArray(0)) }
            } catch (error: IOException) {
                continuation.resumeWithException(error)
                return
            }
            continuation.resume(reply)
        }
    })
}

private fun readCapped(body: ResponseBody, maxBytes: Long): ByteArray {
    if (body.contentLength() > maxBytes) throw IOException("response larger than ${maxBytes / MEGABYTE} MB")
    val out = ByteArrayOutputStream()
    body.byteStream().use { input ->
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) throw IOException("response larger than ${maxBytes / MEGABYTE} MB")
            out.write(buffer, 0, read)
        }
    }
    return out.toByteArray()
}

private fun saveGeneratedImage(directory: File, bytes: ByteArray, keep: Int): GeneratedImageResult {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "the image could not be decoded" }
    directory.mkdirs()
    val file = File(directory, "${screenFileName(IMAGE_NAME_PREFIX)}.${imageExtension(bytes)}")
    file.writeBytes(bytes)
    directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(keep)?.forEach { it.delete() }
    return GeneratedImageResult(
        reference = "$GENERATED_IMAGES_DIR/${directory.name}/${file.name}",
        width = bounds.outWidth,
        height = bounds.outHeight,
        bytes = bytes.size.toLong(),
        elapsedMillis = 0L,
        revisedPrompt = null,
    )
}

private const val IMAGE_NAME_PREFIX = "img"
private const val MAX_KEPT_IMAGES = 30
private const val MEGABYTE = 1_048_576L
private const val MAX_RESPONSE_BYTES = 32 * MEGABYTE
private const val MAX_IMAGE_BYTES = 24 * MEGABYTE
private const val BUFFER_BYTES = 64 * 1024
private val SHARED_CLIENT = OkHttpClient()
private const val ERROR_BODY_CHARS = 300
private val JSON_MEDIA_TYPE = "application/json".toMediaType()
