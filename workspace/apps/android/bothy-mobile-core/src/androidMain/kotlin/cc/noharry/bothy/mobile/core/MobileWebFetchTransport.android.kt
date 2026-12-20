package cc.noharry.bothy.mobile.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual fun createDefaultMobileWebFetchTransport(): MobileWebFetchTransport =
    MobileWebFetchTransport { request -> executeAndroidWebFetch(request) }

private suspend fun executeAndroidWebFetch(request: MobileWebFetchRequest): MobileWebFetchResponse =
    withContext(Dispatchers.IO) {
        verifyAndroidHostAddressesAllowed(request.host)
        val connection = (URI(request.url).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = ANDROID_CONNECT_TIMEOUT_MILLIS
            readTimeout = ANDROID_READ_TIMEOUT_MILLIS
            request.headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        try {
            val statusCode = connection.responseCode
            val stream = if (statusCode in 200..399) connection.inputStream else connection.errorStream
            val (body, truncated) = readAndroidBoundedBytes(stream, request.maxTransferBytes)
            val headers = connection.headerFields.entries
                .filter { it.key != null }
                .associate { (k, v) -> k to v.orEmpty() }
            MobileWebFetchResponse(
                statusCode = statusCode,
                headers = headers,
                body = body,
                transferTruncated = truncated,
            )
        } finally {
            connection.disconnect()
        }
    }

private fun verifyAndroidHostAddressesAllowed(host: String) {
    val resolved = InetAddress.getAllByName(host)
    if (resolved.isEmpty() || resolved.any { isDeniedIpAddressBytes(it.address) }) {
        throw MobileNetworkAddressDeniedException(host)
    }
}

private fun readAndroidBoundedBytes(stream: InputStream?, maxBytes: Int): Pair<ByteArray, Boolean> {
    if (stream == null) return ByteArray(0) to false
    stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        var truncated = false
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            val remaining = maxBytes - total
            if (read > remaining) {
                if (remaining > 0) out.write(buf, 0, remaining)
                truncated = true
                break
            }
            out.write(buf, 0, read)
            total += read
        }
        return out.toByteArray() to truncated
    }
}

private const val ANDROID_CONNECT_TIMEOUT_MILLIS: Int = 10_000
private const val ANDROID_READ_TIMEOUT_MILLIS: Int = 15_000
