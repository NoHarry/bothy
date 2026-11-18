package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGE
import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGES_DIR
import cc.noharry.agent.appserver.runtime.encodeSessionId
import cc.noharry.agent.appserver.runtime.screenFileName
import java.io.File

/**
 * Rebuildable page caches (`show_html`) in `filesDir/drawn-pages/<session>/`, so deleting a
 * session (or clearing runtime data) while the plugin runs deletes its pages. A cache for the screen: a session keeps
 * its newest [MAX_KEPT_PAGES].
 */
internal fun saveDrawnPage(context: Context, sessionId: String, html: String, nowMillis: Long = System.currentTimeMillis()): String = synchronized(pageFilesLock) {
    val directory = sessionPagesDir(context, sessionId).apply { mkdirs() }
    val file = File(directory, "${screenFileName(PAGE_NAME_PREFIX, nowMillis)}.html")
    cacheDrawnPage(file, html)
    "$DRAWN_PAGES_DIR/${directory.name}/${file.name}"
}

/** A complete cache file appears at once; a reader never observes a partially written page. */
private fun cacheDrawnPage(file: File, html: String) = synchronized(pageFilesLock) {
    file.parentFile?.mkdirs()
    val temporary = File(file.parentFile, ".${file.name}.${screenFileName("tmp")}")
    try {
        java.io.FileOutputStream(temporary).use { output ->
            output.write(html.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        if (!temporary.renameTo(file)) throw java.io.IOException("Could not replace the page cache.")
        file.parentFile?.listFiles()?.filter { it.extension == "html" && it != file }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_KEPT_PAGES - 1)?.forEach { it.delete() }
    } finally { temporary.delete() }
}

/** The page behind [reference], or null when it is gone or the reference points anywhere but a session's pages. */
internal fun readDrawnPage(context: Context, reference: String): String? = synchronized(pageFilesLock) {
    if (!DRAWN_PAGE.matches(reference)) return@synchronized null
    val root = File(context.filesDir, DRAWN_PAGES_DIR).canonicalFile
    val file = File(context.filesDir, reference).canonicalFile
    file.takeIf { it.parentFile?.parentFile == root && it.isFile }?.readText()
}

/** Deletes the pages of one session, or of every session when [sessionId] is null; true when nothing of it is left. */
internal fun deleteDrawnPages(context: Context, sessionId: String?): Boolean = synchronized(pageFilesLock) {
    val root = File(context.filesDir, DRAWN_PAGES_DIR).canonicalPath
    val directory = sessionId?.let { sessionPagesDir(context, it) } ?: File(root)
    val key = directory.canonicalPath
    if (sessionId == null) {
        rootVersions[root] = rootVersions.getOrDefault(root, 0) + 1
        sessionVersions.keys.removeAll { it.startsWith("$root/") }
    } else sessionVersions[key] = sessionVersions.getOrDefault(key, 0) + 1
    !directory.exists() || runCatching { directory.deleteRecursively() }.getOrDefault(false)
}

/** A source read started before deletion may return, but cannot recreate its deleted cache. */
internal data class PageCacheToken(val root: String, val session: String, val rootVersion: Long, val sessionVersion: Long)

internal fun pageCacheToken(context: Context, sessionId: String): PageCacheToken = synchronized(pageFilesLock) {
    val root = File(context.filesDir, DRAWN_PAGES_DIR).canonicalPath
    val session = sessionPagesDir(context, sessionId).canonicalPath
    PageCacheToken(root, session, rootVersions.getOrDefault(root, 0), sessionVersions.getOrDefault(session, 0))
}

internal fun restoreDrawnPage(file: File, html: String, token: PageCacheToken): Boolean = synchronized(pageFilesLock) {
    if (file.parentFile?.canonicalPath != token.session) return@synchronized false
    if (rootVersions.getOrDefault(token.root, 0) != token.rootVersion ||
        sessionVersions.getOrDefault(token.session, 0) != token.sessionVersion) return@synchronized false
    cacheDrawnPage(file, html)
    true
}

private val pageFilesLock = Any()
private val rootVersions = HashMap<String, Long>()
private val sessionVersions = HashMap<String, Long>()

private fun sessionPagesDir(context: Context, sessionId: String): File =
    File(File(context.filesDir, DRAWN_PAGES_DIR), encodeSessionId(sessionId.ifBlank { UNKNOWN_SESSION }))

private const val PAGE_NAME_PREFIX = "page"
private const val UNKNOWN_SESSION = "unknown-session"
internal const val MAX_KEPT_PAGES = 30
