@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package cc.noharry.bothy.mobile.core

import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSLock
import platform.Foundation.NSMutableData
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseCancel
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.addValue
import platform.Foundation.appendData
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPMethod
import platform.darwin.NSObject
import platform.posix.AF_INET
import platform.posix.AF_INET6
import platform.posix.SOCK_STREAM
import platform.posix.addrinfo
import platform.posix.freeaddrinfo
import platform.posix.getaddrinfo
import platform.posix.memcpy
import platform.posix.sockaddr_in
import platform.posix.sockaddr_in6

internal actual fun createDefaultMobileWebFetchTransport(): MobileWebFetchTransport =
    MobileWebFetchTransport { request -> executeIosWebFetch(request) }

private suspend fun executeIosWebFetch(request: MobileWebFetchRequest): MobileWebFetchResponse {
    withContext(Dispatchers.Default) { verifyIosHostAddressesAllowed(request.host) }
    val nsUrl = NSURL.URLWithString(request.url) ?: throw IllegalArgumentException("Invalid URL: ${request.url}")
    val urlRequest = NSMutableURLRequest(uRL = nsUrl).apply {
        setHTTPMethod("GET")
        setTimeoutInterval(IOS_REQUEST_TIMEOUT_SECONDS)
        request.headers.forEach { (key, value) -> addValue(value, forHTTPHeaderField = key) }
    }
    val result = CompletableDeferred<MobileWebFetchResponse>()
    val delegate = IosWebFetchDelegate(request.maxTransferBytes, result)
    val queue = NSOperationQueue().apply {
        maxConcurrentOperationCount = 1
        name = "cc.noharry.bothy.mobile.core.IosWebFetch"
    }
    val session = createIosEphemeralSession(delegate, queue)
    val task = session.dataTaskWithRequest(urlRequest)
    result.invokeOnCompletion {
        task.cancel()
        session.invalidateAndCancel()
        queue.cancelAllOperations()
    }
    task.resume()
    return result.await()
}

private fun createIosEphemeralSession(
    delegate: NSURLSessionDataDelegateProtocol,
    queue: NSOperationQueue,
): NSURLSession {
    val config = NSURLSessionConfiguration.ephemeralSessionConfiguration
    config.timeoutIntervalForRequest = IOS_REQUEST_TIMEOUT_SECONDS
    config.requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
    config.URLCache = null
    return NSURLSession.sessionWithConfiguration(config, delegate = delegate, delegateQueue = queue)
}

private fun verifyIosHostAddressesAllowed(host: String) = memScoped {
    val hints = alloc<addrinfo>()
    hints.ai_socktype = SOCK_STREAM
    val resPtr = alloc<CPointerVar<addrinfo>>()
    val rc = getaddrinfo(host, null, hints.ptr, resPtr.ptr)
    if (rc != 0) return@memScoped
    val head = resPtr.value ?: return@memScoped
    try {
        var cur: kotlinx.cinterop.CPointer<addrinfo>? = head
        while (cur != null) {
            val info = cur.pointed
            val addrBytes = extractSocketAddressBytes(info)
            if (addrBytes != null && isDeniedIpAddressBytes(addrBytes)) {
                throw MobileNetworkAddressDeniedException(host)
            }
            cur = info.ai_next
        }
    } finally {
        freeaddrinfo(head)
    }
}

private fun extractSocketAddressBytes(info: addrinfo): ByteArray? {
    val rawAddr = info.ai_addr ?: return null
    return when (info.ai_family) {
        AF_INET -> {
            val sin = rawAddr.reinterpret<sockaddr_in>().pointed
            val out = ByteArray(4)
            out.usePinned { pinned -> memcpy(pinned.addressOf(0), sin.sin_addr.ptr, 4u.convert()) }
            out
        }
        AF_INET6 -> {
            val sin6 = rawAddr.reinterpret<sockaddr_in6>().pointed
            val out = ByteArray(16)
            out.usePinned { pinned -> memcpy(pinned.addressOf(0), sin6.sin6_addr.ptr, 16u.convert()) }
            out
        }
        else -> null
    }
}

private class IosWebFetchDelegate(
    private val maxTransferBytes: Int,
    private val result: CompletableDeferred<MobileWebFetchResponse>,
) : NSObject(), NSURLSessionDataDelegateProtocol {
    private val lock = NSLock()
    private var statusCode: Int = -1
    private var headers: Map<String, List<String>> = emptyMap()
    private val buffer = NSMutableData()
    private var truncated: Boolean = false
    private var responseSeen: Boolean = false

    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        completionHandler(null)
    }

    override fun URLSession(
        session: NSURLSession,
        dataTask: NSURLSessionDataTask,
        didReceiveResponse: NSURLResponse,
        completionHandler: (NSURLSessionResponseDisposition) -> Unit,
    ) {
        val http = didReceiveResponse as? NSHTTPURLResponse
        if (http == null) {
            completionHandler(NSURLSessionResponseCancel)
            result.completeExceptionally(IllegalStateException("Expected NSHTTPURLResponse."))
            return
        }
        lock.withIosLock {
            responseSeen = true
            statusCode = http.statusCode.toInt()
            headers = http.allHeaderFields.entries.associate { (k, v) -> k.toString() to listOf(v.toString()) }
        }
        completionHandler(NSURLSessionResponseAllow)
    }

    override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
        val shouldCancel = lock.withIosLock {
            val remaining = maxTransferBytes - buffer.length.toInt()
            val incoming = didReceiveData.length.toInt()
            if (remaining <= 0) {
                truncated = true
                return@withIosLock true
            }
            if (incoming > remaining) {
                val slice = didReceiveData.toPrefixBytes(remaining)
                slice.appendInto(buffer)
                truncated = true
                return@withIosLock true
            }
            buffer.appendData(didReceiveData)
            false
        }
        if (shouldCancel) dataTask.cancel()
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        session.finishTasksAndInvalidate()
        val snapshot = lock.withIosLock {
            if (responseSeen && (didCompleteWithError == null || truncated)) {
                MobileWebFetchResponse(
                    statusCode = statusCode,
                    headers = headers,
                    body = buffer.toPrefixBytes(buffer.length.toInt()),
                    transferTruncated = truncated,
                )
            } else {
                null
            }
        }
        if (snapshot != null) {
            result.complete(snapshot)
        } else {
            val msg = didCompleteWithError?.localizedDescription ?: "HTTP fetch completed without response."
            result.completeExceptionally(IllegalStateException(msg))
        }
    }
}

private fun NSData.toPrefixBytes(count: Int): ByteArray {
    val size = minOf(count, length.toInt())
    if (size <= 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned -> memcpy(pinned.addressOf(0), bytes, size.convert()) }
    return out
}

private fun ByteArray.appendInto(target: NSMutableData) {
    if (isEmpty()) return
    val data = usePinned { pinned -> NSData.dataWithBytes(pinned.addressOf(0), size.convert()) }
    target.appendData(data)
}

private inline fun <T> NSLock.withIosLock(block: () -> T): T {
    lock()
    return try { block() } finally { unlock() }
}

private const val IOS_REQUEST_TIMEOUT_SECONDS: Double = 15.0
