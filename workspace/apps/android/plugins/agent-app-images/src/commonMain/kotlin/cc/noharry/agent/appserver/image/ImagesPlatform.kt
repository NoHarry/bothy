package cc.noharry.agent.appserver.image

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal expect class ImagesReentrantLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> ImagesReentrantLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}

internal expect fun isChineseImageLocale(): Boolean

internal fun imageText(zh: String, en: String): String =
    if (isChineseImageLocale()) zh else en

@OptIn(ExperimentalUuidApi::class)
internal fun randomImageUuid(): String = Uuid.random().toString()
