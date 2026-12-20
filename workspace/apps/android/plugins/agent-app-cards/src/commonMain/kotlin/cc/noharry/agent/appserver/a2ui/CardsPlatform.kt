package cc.noharry.agent.appserver.a2ui

import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal expect class CardsReentrantLock() {
    fun lock()
    fun unlock()
}

internal inline fun <T> CardsReentrantLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}

internal expect fun isChineseCardLocale(): Boolean

internal fun cardText(chinese: String, english: String): String =
    if (isChineseCardLocale()) chinese else english

@OptIn(ExperimentalUuidApi::class)
internal fun randomCardOpId(): String = Uuid.random().toString()
