package cc.noharry.agent.appserver.a2ui

import platform.Foundation.NSLocale
import platform.Foundation.NSRecursiveLock
import platform.Foundation.preferredLanguages

internal actual class CardsReentrantLock actual constructor() {
    private val delegate = NSRecursiveLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChineseCardLocale(): Boolean =
    NSLocale.preferredLanguages.firstOrNull()?.toString()?.lowercase()?.startsWith("zh") == true
