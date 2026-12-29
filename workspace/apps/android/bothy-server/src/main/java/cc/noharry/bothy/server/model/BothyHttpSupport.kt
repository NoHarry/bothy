package cc.noharry.bothy.server.model

import android.content.Context
import android.util.Log
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.server.R
import java.io.IOException
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer

/**
 * Shared OkHttp client & KMP 1.0 [HttpTransport] factory trusting both the Android system CA store and
 * Bothy's bundled head-unit extra root CAs (`R.raw.deepseek_cas`).
 */
internal object BothyHttpSupport {
    private const val TAG = "BothyHttpSupport"
    private const val DEFAULT_CONNECT_TIMEOUT_S = 15L
    private const val DEFAULT_WRITE_TIMEOUT_S = 60L
    private const val DEFAULT_READ_TIMEOUT_S = 300L
    private const val DEFAULT_PING_INTERVAL_S = 30L
    private const val STREAM_CHUNK_SIZE = 8192L

    @Volatile
    private var cachedTrustManager: X509TrustManager? = null

    @Volatile
    private var sharedTransport: HttpTransport? = null

    fun okHttpClientBuilder(
        context: Context,
        connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_S,
        readTimeoutSeconds: Long = DEFAULT_READ_TIMEOUT_S,
    ): OkHttpClient.Builder {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_WRITE_TIMEOUT_S, TimeUnit.SECONDS)
            .pingInterval(DEFAULT_PING_INTERVAL_S, TimeUnit.SECONDS)
        trustManagerFor(context)?.let { tm ->
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            builder.sslSocketFactory(ssl.socketFactory, tm)
        }
        return builder
    }

    fun okHttpClient(
        context: Context,
        connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_S,
        readTimeoutSeconds: Long = DEFAULT_READ_TIMEOUT_S,
    ): OkHttpClient = okHttpClientBuilder(context, connectTimeoutSeconds, readTimeoutSeconds).build()

    fun httpTransport(context: Context): HttpTransport {
        sharedTransport?.let { return it }
        return synchronized(this) {
            sharedTransport ?: BothyOkHttpTransport(
                okHttpClientBuilder(context.applicationContext ?: context)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build(),
            ).also { sharedTransport = it }
        }
    }

    private fun trustManagerFor(context: Context): X509TrustManager? {
        cachedTrustManager?.let { return it }
        return runCatching {
            val certs = loadExtraCerts(context)
            if (certs.isEmpty()) return null
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            defaultSystemTrustManager()?.acceptedIssuers.orEmpty().forEachIndexed { i, cert ->
                ks.setCertificateEntry("sys-$i", cert)
            }
            certs.forEachIndexed { i, cert -> ks.setCertificateEntry("extra-$i", cert) }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            if (tm != null) cachedTrustManager = tm
            tm
        }.onFailure { err ->
            Log.w(TAG, "extra trust roots unavailable: ${err.javaClass.simpleName}")
        }.getOrNull()
    }

    private fun loadExtraCerts(context: Context): List<X509Certificate> =
        context.resources.openRawResource(R.raw.deepseek_cas).use { stream ->
            CertificateFactory.getInstance("X.509").generateCertificates(stream).filterIsInstance<X509Certificate>()
        }

    private fun defaultSystemTrustManager(): X509TrustManager? {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
    }

    private class BothyOkHttpTransport(private val client: OkHttpClient) : HttpTransport {
        override val supportsStreaming: Boolean = true

        override suspend fun execute(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
            try {
                cancellable(client.newCall(request.toOkHttp())) { call ->
                    call.execute().use { resp ->
                        HttpResponse(resp.code, resp.headers.toMultimap(), resp.body?.bytes() ?: ByteArray(0))
                    }
                }
            } catch (err: Throwable) {
                if (err !is CancellationException) {
                    Log.w(TAG, "HTTP execute failed ${request.method} ${request.url}: ${err.javaClass.name}: ${err.message}")
                }
                throw err
            }
        }

        override fun stream(request: HttpRequest): Flow<HttpEvent> = flow {
            try {
                cancellable(client.newCall(request.toOkHttp())) { call ->
                    call.execute().use { resp ->
                        emit(HttpEvent.Response(resp.code, resp.headers.toMultimap()))
                        val source = resp.body?.source() ?: return@use
                        val buf = Buffer()
                        while (source.read(buf, STREAM_CHUNK_SIZE) != -1L) {
                            val bytes = buf.readByteArray()
                            if (bytes.isNotEmpty()) emit(HttpEvent.Data(bytes))
                        }
                    }
                }
                emit(HttpEvent.Done)
            } catch (err: Throwable) {
                if (err !is CancellationException) {
                    Log.w(TAG, "HTTP stream failed ${request.method} ${request.url}: ${err.javaClass.name}: ${err.message}")
                }
                throw err
            }
        }.flowOn(Dispatchers.IO)

        private suspend fun <T> cancellable(call: Call, block: suspend (Call) -> T): T = coroutineScope {
            val watch = launch { try { awaitCancellation() } finally { call.cancel() } }
            try {
                block(call)
            } catch (err: IOException) {
                currentCoroutineContext().ensureActive()
                throw err
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                watch.cancel()
            }
        }

        private fun HttpRequest.toOkHttp(): Request {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) -> builder.addHeader(k, v) }
            val verb = method.uppercase()
            val bodyOrNull = if (verb == "GET" || verb == "HEAD") null else (body ?: ByteArray(0)).toRequestBody()
            return builder.method(verb, bodyOrNull).build()
        }
    }
}
