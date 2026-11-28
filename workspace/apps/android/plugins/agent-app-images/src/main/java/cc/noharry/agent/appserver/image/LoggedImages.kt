package cc.noharry.agent.appserver.image

import android.graphics.BitmapFactory
import cc.noharry.agent.appserver.protocol.GeneratedImageResult
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import cc.noharry.agent.appserver.runtime.encodeSessionId
import cc.noharry.agent.appserver.runtime.imageExtension
import cc.noharry.agent.appserver.server.PluginFacts
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Production generations belong to the thread log; settings/debug generations keep their existing small file cache. */
internal suspend fun saveLoggedImage(facts: PluginFacts, id: String, prompt: String, bytes: ByteArray): GeneratedImageResult {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "the image could not be decoded" }
    val extension = imageExtension(bytes)
    val mediaType = if (extension == "jpg") "image/jpeg" else "image/$extension"
    val hash = facts.putBlob(id, bytes, mediaType)
    facts.append(id, "generated", buildJsonObject {
        put("sha256", hash); put("mediaType", mediaType); put("width", bounds.outWidth); put("height", bounds.outHeight); put("prompt", prompt)
    })
    return GeneratedImageResult("$GENERATED_IMAGES_DIR/${encodeSessionId(id)}/$hash.$extension", bounds.outWidth, bounds.outHeight,
        bytes.size.toLong(), elapsedMillis = 0L, revisedPrompt = null)
}
