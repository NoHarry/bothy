package cc.noharry.agent.appserver.image

import android.content.Context
import android.util.Base64
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.GeneratedImageResult
import cc.noharry.agent.appserver.protocol.PictureReadResult
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import cc.noharry.agent.appserver.protocol.view.SAVED_PICTURE
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
                operationId = "images-${UUID.randomUUID()}",
                streamId = sessionId,
                events = listOf(ExtensionEventRecord(namespace = ImagesPlugin.PLUGIN_ID, eventType = "picture_generated", payloadJson = payload)),
            ),
        )
    }
}

internal fun readStoredPicture(context: Context, reference: String): PictureReadResult {
    if (!SAVED_PICTURE.matches(reference)) return PictureReadResult()
    val app = context.applicationContext ?: context
    val root = File(app.filesDir, GENERATED_IMAGES_DIR).canonicalFile
    val file = File(app.filesDir, reference).canonicalFile
    if (file.parentFile?.parentFile != root || !file.isFile) return PictureReadResult()
    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return PictureReadResult()
    return PictureReadResult(
        base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
        mediaType = imageMimeType(bytes),
    )
}

internal fun deleteSessionPictures(context: Context, sessionId: String?): Boolean {
    val app = context.applicationContext ?: context
    val target = if (sessionId == null) File(app.filesDir, GENERATED_IMAGES_DIR) else sessionPicturesDir(app, sessionId)
    return !target.exists() || runCatching { target.deleteRecursively() }.getOrDefault(false)
}

internal fun sessionPicturesDir(context: Context, sessionId: String): File {
    val app = context.applicationContext ?: context
    val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sessionId.ifBlank { "unknown-session" }.toByteArray(Charsets.UTF_8))
    return File(File(app.filesDir, GENERATED_IMAGES_DIR), encoded)
}

internal fun screenFileName(prefix: String, nowMillis: Long = System.currentTimeMillis()): String =
    "$prefix-$nowMillis-${UUID.randomUUID().toString().replace("-", "").take(8)}"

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
