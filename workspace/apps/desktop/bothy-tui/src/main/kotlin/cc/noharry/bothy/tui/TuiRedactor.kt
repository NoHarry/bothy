package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams

/** Thread-safe literal secret redactor for TUI display and split streaming deltas. */
class TuiRedactor(secrets: Set<String> = emptySet()) {
    private class Matcher(secrets: Set<String>) {
        val literals = secrets.filter(String::isNotBlank).sortedByDescending { it.length }
        val byFirst = literals.groupBy { it.first() }
        val lookahead = (literals.firstOrNull()?.length ?: 1) - 1

        fun consume(raw: String, finish: Boolean): Pair<String, String> {
            if (literals.isEmpty()) return raw to ""
            val limit = if (finish) raw.length else raw.length - lookahead
            val out = StringBuilder()
            var i = 0
            while (i < limit) {
                val secret = byFirst[raw[i]]?.firstOrNull { raw.startsWith(it, i) }
                when {
                    secret != null -> {
                        out.append("[redacted]")
                        i += secret.length
                    }
                    !finish && raw[i].isHighSurrogate() && i + 1 == limit -> break
                    else -> out.append(raw[i++])
                }
            }
            return out.toString() to raw.substring(i)
        }
    }

    @Volatile
    private var matcher = Matcher(secrets)

    fun updateSecrets(secrets: Set<String>) {
        matcher = Matcher(secrets)
    }

    fun clean(value: String): String {
        val current = matcher
        return if (current.literals.isEmpty()) value else current.consume(value, true).first
    }

    fun clean(request: ApprovalRequestParams): ApprovalRequestParams = request.copy(
        tool = clean(request.tool),
        argumentsJson = clean(request.argumentsJson),
        domain = clean(request.domain),
        reason = clean(request.reason),
    )

    fun cleanEvent(event: TuiTraceEvent): TuiTraceEvent = when (event) {
        is TuiTraceEvent.Delta -> event.withText(clean(event.text))
        is TuiTraceEvent.AssistantMessage -> event.copy(text = clean(event.text))
        is TuiTraceEvent.ToolStarted -> event.copy(tool = clean(event.tool), arguments = clean(event.arguments))
        is TuiTraceEvent.ToolCompleted -> event.copy(
            tool = clean(event.tool),
            arguments = clean(event.arguments),
            output = event.output?.let(::clean),
        )
        is TuiTraceEvent.FileChanged -> event.copy(path = clean(event.path))
        is TuiTraceEvent.Notice -> event.copy(noticeKind = clean(event.noticeKind), message = clean(event.message))
        is TuiTraceEvent.QuestionAsked -> event.copy(text = clean(event.text), choices = event.choices.map(::clean))
        is TuiTraceEvent.OutputInvalidated -> event.copy(reason = clean(event.reason))
        is TuiTraceEvent.TurnFailed -> event.copy(code = clean(event.code), message = clean(event.message))
        is TuiTraceEvent.TurnFinished -> event.copy(finalResponse = clean(event.finalResponse))
        else -> event
    }

    /** Per-item split-chunk redacting stream so secrets straddling deltas are never leaked. */
    inner class Stream(private val emit: (TuiTraceEvent) -> Unit) : TuiTurnListener {
        private val tails = linkedMapOf<TuiTraceEvent.Delta, String>()

        override fun onEvent(event: TuiTraceEvent) {
            val current = matcher
            if (current.literals.isEmpty()) return emit(event)
            when (event) {
                is TuiTraceEvent.Delta -> handleDelta(current, event)
                is TuiTraceEvent.OutputInvalidated -> {
                    tails.keys.removeAll { it.attemptId == event.attemptId || it.itemId in event.itemIds }
                    emit(cleanEvent(event))
                }
                is TuiTraceEvent.AssistantMessage -> { finish(event.itemId); emit(cleanEvent(event)) }
                is TuiTraceEvent.ReasoningCompleted -> { finish(event.itemId); emit(cleanEvent(event)) }
                is TuiTraceEvent.ToolCompleted -> { finish(event.itemId); emit(cleanEvent(event)) }
                is TuiTraceEvent.TurnStarted -> { tails.clear(); emit(cleanEvent(event)) }
                is TuiTraceEvent.TurnFailed, is TuiTraceEvent.TurnFinished -> { finish(); emit(cleanEvent(event)) }
                else -> emit(cleanEvent(event))
            }
        }

        fun finish(itemId: String? = null) {
            for (key in tails.keys.toList()) {
                if (itemId == null || itemId == key.itemId) {
                    emit(key.withText(clean(tails.remove(key).orEmpty())))
                }
            }
        }

        private fun handleDelta(current: Matcher, event: TuiTraceEvent.Delta) {
            val key = event.withText("")
            val (safe, tail) = current.consume(tails.remove(key).orEmpty() + event.text, false)
            if (tail.isNotEmpty()) tails[key] = tail
            if (safe.isNotEmpty()) emit(event.withText(safe))
        }
    }
}
