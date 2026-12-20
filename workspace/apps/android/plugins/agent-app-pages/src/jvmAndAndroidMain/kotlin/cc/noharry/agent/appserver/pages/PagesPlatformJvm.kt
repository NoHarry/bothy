package cc.noharry.agent.appserver.pages

import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual class PagesReentrantLock actual constructor() {
    private val delegate = ReentrantLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

internal actual fun isChinesePageLocale(): Boolean =
    Locale.getDefault().language.equals("zh", ignoreCase = true)

internal actual val pagesIoDispatcher: CoroutineDispatcher = Dispatchers.IO
