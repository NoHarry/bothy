package cc.noharry.agent.appserver.image

import android.content.Context
import android.util.Base64
import cc.noharry.agent.appserver.protocol.PictureReadResult
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import cc.noharry.agent.appserver.protocol.view.SAVED_PICTURE
import java.io.File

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
