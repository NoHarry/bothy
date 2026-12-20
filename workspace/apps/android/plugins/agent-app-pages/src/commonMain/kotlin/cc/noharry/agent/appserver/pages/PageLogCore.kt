package cc.noharry.agent.appserver.pages

import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGE
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionDurability
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.store.CommitResult
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

internal class PageCommitException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/**
 * Records drawn pages atomically into `.flog` via [PluginRuntimeBridge.contributeExtension]
 * and supports both bounded in-memory fallback and lock-free `.flog` [SessionStore] read-through
 * across cold process restarts.
 */
class PageLog internal constructor(
    private val bridge: PluginRuntimeBridge?,
    private val storeProvider: () -> SessionStore? = { null },
    private val onRestore: ((reference: String, sessionId: String, html: String) -> Boolean)? = null,
) {
    private val lock = PagesReentrantLock()
    private val fallbackHtml = LinkedHashMap<String, String>()

    internal suspend fun record(sessionId: String, reference: String, title: String, html: String) {
        val runtimeBridge = bridge
        if (runtimeBridge != null) {
            if (sessionId.isBlank()) throw PageCommitException("Cannot commit drawn page without a sessionId.")
            val payload = buildJsonObject {
                put("reference", reference)
                put("title", title)
                put("html", html)
            }.toString()
            val commit = runtimeBridge.contributeExtension(
                sessionId = SessionId(sessionId),
                contribution = ExtensionContribution(
                    operationId = "pages-${randomPageUuid()}",
                    streamId = sessionId,
                    durability = ExtensionDurability.BARRIER,
                    events = listOf(ExtensionEventRecord(namespace = PAGES_PLUGIN_ID, eventType = PAGE_DRAWN_EVENT, payloadJson = payload)),
                ),
            )
            if (commit !is CommitResult.Committed && commit !is CommitResult.Duplicate) {
                throw PageCommitException("Failed to commit drawn page to session log: $commit")
            }
        }
        cacheFallback(reference, html)
    }

    internal fun read(reference: String): String? {
        val id = extractSessionId(reference) ?: return null
        val html = lock.withLock { fallbackHtml[reference] } ?: return null
        val restore = onRestore ?: return html
        return html.takeIf { restore(reference, id, it) }
    }

    internal suspend fun readDurable(reference: String): String? {
        read(reference)?.let { return it }
        val id = extractSessionId(reference) ?: return null
        val store = storeProvider() ?: return null
        val summary = store.getSummary(SessionId(id), includeDeleted = false) ?: return null
        val events = store.loadEvents(summary.treeId, StreamId.forSession(SessionId(id)))
        val html = findPageHtmlInEvents(events, reference) ?: return null
        val restore = onRestore
        if (restore != null && !restore(reference, id, html)) return null
        cacheFallback(reference, html)
        return html
    }

    internal fun removeSession(sessionId: String?) {
        lock.withLock {
            if (sessionId == null) {
                fallbackHtml.clear()
            } else {
                val encoded = encodePageSessionId(sessionId.ifBlank { "unknown-session" })
                fallbackHtml.keys.removeAll { it.startsWith("drawn-pages/$encoded/") }
            }
        }
    }

    private fun extractSessionId(reference: String): String? {
        if (!DRAWN_PAGE.matches(reference)) return null
        val encoded = reference.split('/').getOrNull(1) ?: return null
        val id = decodePageSessionId(encoded) ?: return null
        return id.takeIf { it.isNotBlank() && encodePageSessionId(it) == encoded }
    }

    private fun findPageHtmlInEvents(events: List<cc.noharry.agent.store.StoredEvent>, reference: String): String? {
        for (i in events.lastIndex downTo 0) {
            val event = events[i]
            if (event.type != PAGE_DRAWN_STORED_TYPE) continue
            val obj = runCatching { Json.parseToJsonElement(event.payloadJson) as? JsonObject }.getOrNull() ?: continue
            val ref = (obj["reference"] as? JsonPrimitive)?.contentOrNull
            if (ref == reference) {
                return (obj["html"] as? JsonPrimitive)?.contentOrNull
            }
        }
        return null
    }

    private fun cacheFallback(reference: String, html: String) = lock.withLock {
        if (fallbackHtml.size >= MAX_FALLBACK_ENTRIES) fallbackHtml.clear()
        fallbackHtml[reference] = html
    }

    private companion object {
        const val MAX_FALLBACK_ENTRIES = 64
    }
}

private const val PAGE_DRAWN_EVENT = "page_drawn"
private const val PAGE_DRAWN_STORED_TYPE = "ext.$PAGES_PLUGIN_ID.$PAGE_DRAWN_EVENT"
