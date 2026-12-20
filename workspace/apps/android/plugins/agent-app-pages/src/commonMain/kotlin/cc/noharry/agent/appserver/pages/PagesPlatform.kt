package cc.noharry.agent.appserver.pages

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher

internal expect class PagesReentrantLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> PagesReentrantLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}

internal expect fun isChinesePageLocale(): Boolean

internal expect val pagesIoDispatcher: CoroutineDispatcher

internal fun pageText(zh: String, en: String): String =
    if (isChinesePageLocale()) zh else en

@OptIn(ExperimentalUuidApi::class)
internal fun randomPageUuid(): String = Uuid.random().toString()

@OptIn(ExperimentalEncodingApi::class)
private val urlBase64NoPad = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

@OptIn(ExperimentalEncodingApi::class)
internal fun encodePageSessionId(sessionId: String): String =
    urlBase64NoPad.encode(sessionId.encodeToByteArray())

@OptIn(ExperimentalEncodingApi::class)
internal fun decodePageSessionId(encoded: String): String? =
    runCatching { urlBase64NoPad.decode(encoded).decodeToString() }.getOrNull()

internal fun kmpScreenFileName(prefix: String, nowMillis: Long = Clock.System.now().toEpochMilliseconds()): String =
    "$prefix-$nowMillis-${randomPageUuid().replace("-", "").take(8)}"
