package cc.noharry.agent.appserver.memory

import platform.Foundation.NSLocale
import platform.Foundation.NSRecursiveLock
import platform.Foundation.preferredLanguages

internal actual class MemoryReentrantLock actual constructor() {
    private val delegate = NSRecursiveLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChineseMemoryLocale(): Boolean =
    NSLocale.preferredLanguages.firstOrNull()?.toString()?.lowercase()?.startsWith("zh") == true
