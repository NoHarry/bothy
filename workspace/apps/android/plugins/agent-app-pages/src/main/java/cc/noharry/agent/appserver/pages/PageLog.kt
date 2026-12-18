package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGE
import cc.noharry.agent.session.ExtensionContribution
import cc.noharry.agent.session.ExtensionEventRecord
import cc.noharry.agent.session.SessionId
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Records drawn pages atomically into `.flog` via [PluginRuntimeBridge.contributeExtension]
 * and supports bounded in-memory/cache fallback reconstruction on cache misses.
 */
class PageLog internal constructor(
    private val app: Context,
    private val bridge: PluginRuntimeBridge?,
) {
    private val fallbackHtml = ConcurrentHashMap<String, String>()

    internal suspend fun record(sessionId: String, reference: String, title: String, html: String) {
        if (fallbackHtml.size >= MAX_FALLBACK_ENTRIES) fallbackHtml.clear()
        fallbackHtml[reference] = html
        val runtimeBridge = bridge ?: return
        if (sessionId.isBlank()) return
        val payload = buildJsonObject {
            put("reference", reference)
            put("title", title)
            put("html", html)
        }.toString()
        runCatching {
            runtimeBridge.contributeExtension(
                sessionId = SessionId(sessionId),
                contribution = ExtensionContribution(
                    operationId = "pages-${UUID.randomUUID()}",
                    streamId = sessionId,
                    events = listOf(ExtensionEventRecord(namespace = PagesPlugin.PLUGIN_ID, eventType = "page_drawn", payloadJson = payload)),
                ),
            )
        }
    }

    internal fun read(reference: String): String? {
        if (!DRAWN_PAGE.matches(reference)) return null
        val encoded = reference.split('/')[1]
        val id = runCatching { Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8) }.getOrNull() ?: return null
        if (id.isBlank() || encodeSessionId(id) != encoded) return null
        val token = pageCacheToken(app, id)
        val html = fallbackHtml[reference] ?: return null
        return html.takeIf { restoreDrawnPage(File(app.filesDir, reference), it, token) }
    }

    private companion object {
        const val MAX_FALLBACK_ENTRIES = 64
    }
}
