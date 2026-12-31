package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalRequestParams

/** Thread-safe literal secret redactor for TUI display and split streaming deltas. */
class TuiRedactor(secrets: Set<String> = emptySet()) {
    private class Matcher(secrets: Set<String>) {
        val literals = secrets.filter(String::isNotBlank).sortedByDescending { it.length }
        val byFirst = literals.groupBy { it.first() }

        fun consume(raw: String, finish: Boolean): Pair<String, String> {
            if (raw.isEmpty()) return "" to ""
            if (literals.isEmpty()) {
                return if (!finish && raw.last().isHighSurrogate()) raw.dropLast(1) to raw.takeLast(1) else raw to ""
            }
            val out = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val candidates = byFirst[raw[i]]
                if (candidates != null) {
                    if (!finish && hasPotentialPrefixMatch(raw, i, candidates)) break
                    val matched = candidates.firstOrNull { raw.startsWith(it, i) }
                    if (matched != null) {
                        out.append("[redacted]")
                        i += matched.length
                        continue
                    }
                }
                if (!finish && raw[i].isHighSurrogate() && i + 1 == raw.length) break
                out.append(raw[i++])
            }
            return out.toString() to raw.substring(i)
        }

        private fun hasPotentialPrefixMatch(raw: String, offset: Int, candidates: List<String>): Boolean {
            val rem = raw.length - offset
            return candidates.any { lit -> lit.length > rem && lit.regionMatches(0, raw, offset, rem) }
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
        is TuiTraceEvent.ReasoningCompleted -> event.copy(finalText = event.finalText?.let(::clean))
        is TuiTraceEvent.ToolStarted -> event.copy(tool = clean(event.tool), arguments = clean(event.arguments))
        is TuiTraceEvent.ToolCompleted -> event.copy(
            tool = clean(event.tool),
            arguments = clean(event.arguments),
            output = event.output?.let(::clean),
        )
        is TuiTraceEvent.FileChanged -> event.copy(path = clean(event.path))
        is TuiTraceEvent.SubagentEvent -> event.copy(label = event.label?.let(::clean))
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
            when (event) {
                is TuiTraceEvent.Delta -> handleDelta(current, event)
                is TuiTraceEvent.OutputInvalidated -> {
                    tails.keys.removeAll { it.attemptId == event.attemptId || it.itemId in event.itemIds }
                    emit(if (current.literals.isEmpty()) event else cleanEvent(event))
                }
                is TuiTraceEvent.AssistantMessage -> { finish(event.itemId); emit(if (current.literals.isEmpty()) event else cleanEvent(event)) }
                is TuiTraceEvent.ReasoningCompleted -> { finish(event.itemId); emit(if (current.literals.isEmpty()) event else cleanEvent(event)) }
                is TuiTraceEvent.ToolCompleted -> { finish(event.itemId); emit(if (current.literals.isEmpty()) event else cleanEvent(event)) }
                is TuiTraceEvent.TurnStarted -> { tails.clear(); emit(if (current.literals.isEmpty()) event else cleanEvent(event)) }
                is TuiTraceEvent.TurnFailed, is TuiTraceEvent.TurnFinished -> { finish(); emit(if (current.literals.isEmpty()) event else cleanEvent(event)) }
                else -> emit(if (current.literals.isEmpty()) event else cleanEvent(event))
            }
        }

        fun clear() {
            tails.clear()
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
