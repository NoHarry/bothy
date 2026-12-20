package cc.noharry.agent.appserver.pages

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSLocale
import platform.Foundation.NSRecursiveLock
import platform.Foundation.preferredLanguages

internal actual class PagesReentrantLock actual constructor() {
    private val delegate = NSRecursiveLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChinesePageLocale(): Boolean =
    NSLocale.preferredLanguages.firstOrNull()?.toString()?.lowercase()?.startsWith("zh") == true

internal actual val pagesIoDispatcher: CoroutineDispatcher = Dispatchers.Default
