package cc.noharry.agent.appserver.a2ui

import java.util.Locale
import java.util.concurrent.locks.ReentrantLock

internal actual class CardsReentrantLock actual constructor() {
    private val delegate = ReentrantLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChineseCardLocale(): Boolean =
    Locale.getDefault().language.equals("zh", ignoreCase = true)
