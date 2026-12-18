package cc.noharry.agent.appserver.a2a
import android.content.Context
import cc.noharry.agent.a2a.ExperimentalA2aClientApi
import cc.noharry.agent.a2a.RemoteAgentRef
import cc.noharry.agent.appserver.protocol.view.GENERATED_IMAGES_DIR
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** A picture a delegation report attached, saved where the screens find generated pictures. */
internal data class A2aReportPicture(val reference: String, val caption: String, val sha256: String? = null)

/**
 * The relay URL of a report picture: only a `/files/<task>/<n>.<ext>` path on the profile endpoint's own origin, so
 * a report can never make the device fetch anything else.
 */
internal fun reportPictureUrl(endpoint: URI, path: String): HttpUrl? {
    if (!REPORT_FILE_PATH.matches(path)) return null
    val origin = endpoint.toString().toHttpUrlOrNull() ?: return null
    return origin.newBuilder().encodedPath(path).query(null).fragment(null).build()
}

/** Downloads report pictures into host-log blobs, with the profile's access token. */
@OptIn(ExperimentalA2aClientApi::class)
internal suspend fun fetchReportPictures(
    context: Context,
    remote: RemoteAgentRef,
    pictures: List<Pair<String, String>>,
    client: OkHttpClient = REPORT_PICTURE_CLIENT,
    putBlob: suspend (ByteArray, String) -> String = { bytes, _ -> sha256Hex(bytes) },
): List<A2aReportPicture> = withContext(Dispatchers.IO) {
    if (pictures.isEmpty()) return@withContext emptyList()
    val token = A2aTokens.read(context, remote.id)
    pictures.take(MAX_REPORT_PICTURES).mapNotNull { (path, caption) ->
        val url = reportPictureUrl(remote.endpoint, path) ?: return@mapNotNull null
        val bytes = download(client, url, token) ?: return@mapNotNull null
        val extension = imageExtension(bytes)
        val mediaType = if (extension == "jpg") "image/jpeg" else "image/$extension"
        val sha = putBlob(bytes, mediaType)
        A2aReportPicture("$GENERATED_IMAGES_DIR/_host/$sha.$extension", caption, sha)
    }
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun download(client: OkHttpClient, url: HttpUrl, token: String): ByteArray? {
    val request = Request.Builder().url(url).apply { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }.build()
    return try {
        client.newCall(request).execute().use { response ->
            val body = response.body ?: return null
            val type = body.contentType()
            if (!response.isSuccessful || type?.type != "image" || body.contentLength() > MAX_REPORT_PICTURE_BYTES) return null
            body.byteStream().use { stream ->
                val bytes = stream.readNBytesCompat(MAX_REPORT_PICTURE_BYTES + 1)
                bytes.takeIf { it.isNotEmpty() && it.size <= MAX_REPORT_PICTURE_BYTES }
            }
        }
    } catch (_: IOException) {
        null
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER_BYTES)
    while (out.size() < limit) {
        val read = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private val REPORT_FILE_PATH = Regex("/files/[0-9a-f-]{36}/[1-9]\\.(?:jpg|png|webp)")
private val REPORT_PICTURE_CLIENT = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(10, TimeUnit.SECONDS)
    .callTimeout(20, TimeUnit.SECONDS)
    .followRedirects(false)
    .build()
private const val MAX_REPORT_PICTURES = 3
private const val MAX_REPORT_PICTURE_BYTES = 2 * 1024 * 1024
private const val BUFFER_BYTES = 16 * 1024
