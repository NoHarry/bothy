package cc.noharry.agent.appserver.memory

import java.util.Locale
import java.util.concurrent.locks.ReentrantLock

internal actual class MemoryReentrantLock actual constructor() {
    private val delegate = ReentrantLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChineseMemoryLocale(): Boolean =
    Locale.getDefault().language.equals("zh", ignoreCase = true)
