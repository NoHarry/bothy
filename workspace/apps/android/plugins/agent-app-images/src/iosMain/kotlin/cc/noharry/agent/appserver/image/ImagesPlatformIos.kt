package cc.noharry.agent.appserver.image

import platform.Foundation.NSLocale
import platform.Foundation.NSRecursiveLock
import platform.Foundation.preferredLanguages

internal actual class ImagesReentrantLock actual constructor() {
    private val delegate = NSRecursiveLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChineseImageLocale(): Boolean =
    NSLocale.preferredLanguages.firstOrNull()?.toString()?.lowercase()?.startsWith("zh") == true
