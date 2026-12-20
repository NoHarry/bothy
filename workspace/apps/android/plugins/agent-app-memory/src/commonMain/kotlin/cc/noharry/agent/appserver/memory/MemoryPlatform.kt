package cc.noharry.agent.appserver.memory

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal expect class MemoryReentrantLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> MemoryReentrantLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}

internal expect fun isChineseMemoryLocale(): Boolean

internal fun memoryText(zh: String, en: String): String =
    if (isChineseMemoryLocale()) zh else en

@OptIn(ExperimentalUuidApi::class)
internal fun randomMemoryHex(chars: Int): String =
    Uuid.random().toString().replace("-", "").take(chars)
