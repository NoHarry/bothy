@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.pages

import android.content.Context
import cc.noharry.agent.appserver.protocol.view.DRAWN_PAGE
import cc.noharry.agent.appserver.protocol.view.SHOW_HTML_TOOL
import cc.noharry.agent.appserver.runtime.encodeSessionId
import cc.noharry.agent.appserver.server.PluginFacts
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import java.io.File
import java.util.Base64
import kotlinx.serialization.json.*

/** Keeps only references to tool-call records; HTML is read from that record on a cache miss. */
internal class PageLog(private val app: Context, private val facts: PluginFacts) {
    private val pages = facts.projection(PageProjection)

    suspend fun read(reference: String): String? {
        if (!DRAWN_PAGE.matches(reference)) return null
        val encoded = reference.split('/')[1]
        val id = runCatching { Base64.getUrlDecoder().decode(encoded).toString(Charsets.UTF_8) }.getOrNull() ?: return null
        if (id.isBlank() || encodeSessionId(id) != encoded) return null
        val token = pageCacheToken(app, id)
        val seq = pages.thread(id).pages[reference] ?: return null
        val call = facts.event(id, seq)?.payload as? SessionEventPayload.ToolCall ?: return null
        val html = Json.parseToJsonElement(call.arguments).jsonObject["html"]?.jsonPrimitive?.contentOrNull ?: return null
        return html.takeIf { restoreDrawnPage(File(app.filesDir, reference), it, token) }
    }
}

internal data class PageIndex(val calls: Map<String, Long> = emptyMap(), val pages: Map<String, Long> = emptyMap())

internal object PageProjection : LogProjection<PageIndex> {
    override val id = "drawn-pages"
    override val version = 1
    override fun initial() = PageIndex()

    override fun apply(state: PageIndex, event: SessionEvent): PageIndex = when (val record = event.payload) {
        is SessionEventPayload.ToolCall -> if (record.name.substringAfterLast("__") == SHOW_HTML_TOOL)
            state.copy(calls = state.calls + (record.callId to event.seq)) else state
        is SessionEventPayload.ToolResult -> result(state, record)
        is SessionEventPayload.RunStarted -> state.copy(calls = emptyMap())
        else -> state
    }

    private fun result(state: PageIndex, record: SessionEventPayload.ToolResult): PageIndex {
        val seq = state.calls[record.callId] ?: return state
        val reference = if (record.ok) runCatching {
            Json.parseToJsonElement(record.content).jsonObject["page"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()?.takeIf { DRAWN_PAGE.matches(it) } else null
        return state.copy(calls = state.calls - record.callId,
            pages = if (reference == null) state.pages else state.pages + (reference to seq))
    }

    override fun encode(state: PageIndex): String = buildJsonObject {
        putJsonObject("calls") { state.calls.toSortedMap().forEach { (id, seq) -> put(id, seq) } }
        putJsonObject("pages") { state.pages.toSortedMap().forEach { (id, seq) -> put(id, seq) } }
    }.toString()

    override fun decode(text: String): PageIndex = Json.parseToJsonElement(text).jsonObject.let { body ->
        PageIndex(body["calls"]!!.jsonObject.mapValues { it.value.jsonPrimitive.long },
            body["pages"]!!.jsonObject.mapValues { it.value.jsonPrimitive.long })
    }
}
