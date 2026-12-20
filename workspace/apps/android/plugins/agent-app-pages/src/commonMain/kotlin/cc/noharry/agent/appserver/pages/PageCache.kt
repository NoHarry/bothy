package cc.noharry.agent.appserver.pages

import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGE
import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGES_DIR
import kotlin.time.Clock

internal interface PageCacheBackend {
    fun save(sessionId: String, html: String, nowMillis: Long = Clock.System.now().toEpochMilliseconds()): String
    fun put(reference: String, html: String)
    fun remove(reference: String)
    fun read(reference: String): String?
    fun delete(sessionId: String?): Boolean
}

internal class PageFrontFlag(initial: Boolean = true) {
    private val lock = PagesReentrantLock()
    private var value: Boolean = initial

    fun get(): Boolean = lock.withLock { value }
    fun set(on: Boolean) = lock.withLock { value = on }
}

/**
 * Pure-KMP bounded in-memory cache for drawn HTML pages (paired with `.flog` extension durability in [PageLog]).
 */
internal class InMemoryPageCache : PageCacheBackend {
    private val lock = PagesReentrantLock()
    private val bySession = LinkedHashMap<String, LinkedHashMap<String, String>>()

    override fun save(sessionId: String, html: String, nowMillis: Long): String = lock.withLock {
        val dirName = encodePageSessionId(sessionId.ifBlank { UNKNOWN_PAGE_SESSION })
        val fileName = "${kmpScreenFileName(PAGE_FILE_PREFIX, nowMillis)}.html"
        val reference = "$DRAWN_PAGES_DIR/$dirName/$fileName"
        putLocked(dirName, reference, html)
        reference
    }

    override fun put(reference: String, html: String) = lock.withLock {
        if (!DRAWN_PAGE.matches(reference)) return@withLock
        val dirName = reference.split('/').getOrNull(1) ?: return@withLock
        putLocked(dirName, reference, html)
    }

    override fun remove(reference: String) = lock.withLock {
        val dirName = reference.split('/').getOrNull(1) ?: return@withLock
        bySession[dirName]?.remove(reference)
        Unit
    }

    override fun read(reference: String): String? = lock.withLock {
        if (!DRAWN_PAGE.matches(reference)) return@withLock null
        val dirName = reference.split('/').getOrNull(1) ?: return@withLock null
        bySession[dirName]?.get(reference)
    }

    override fun delete(sessionId: String?): Boolean = lock.withLock {
        if (sessionId == null) {
            bySession.clear()
        } else {
            bySession.remove(encodePageSessionId(sessionId.ifBlank { UNKNOWN_PAGE_SESSION }))
        }
        true
    }

    private fun putLocked(dirName: String, reference: String, html: String) {
        val entries = bySession.getOrPut(dirName) { LinkedHashMap() }
        entries.remove(reference)
        entries[reference] = html
        while (entries.size > MAX_IN_MEMORY_PAGES_PER_SESSION) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    private companion object {
        const val PAGE_FILE_PREFIX = "page"
        const val UNKNOWN_PAGE_SESSION = "unknown-session"
        const val MAX_IN_MEMORY_PAGES_PER_SESSION = 30
    }
}
