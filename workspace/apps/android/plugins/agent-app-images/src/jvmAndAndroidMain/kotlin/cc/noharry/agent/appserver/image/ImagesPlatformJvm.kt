package cc.noharry.agent.appserver.image

import java.util.Locale
import java.util.concurrent.locks.ReentrantLock

internal actual class ImagesReentrantLock actual constructor() {
    private val delegate = ReentrantLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChineseImageLocale(): Boolean =
    Locale.getDefault().language.equals("zh", ignoreCase = true)
