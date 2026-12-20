package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.appserver.protocol.view.BoundCall
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.protocol.view.OfferOption
import cc.noharry.agent.appserver.protocol.view.ReplyWords
import cc.noharry.agent.appserver.protocol.view.callsAt
import cc.noharry.agent.appserver.protocol.view.controlPicks
import cc.noharry.agent.appserver.protocol.view.displayChoiceReply
import cc.noharry.agent.appserver.protocol.view.offerKey
import cc.noharry.agent.appserver.protocol.view.valueText
import kotlin.time.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class OfferPick(val ordinal: Int, val label: String, val calls: List<BoundCall>, val input: String)

internal data class PriorTurnSummary(val turnId: String, val assistantText: String)

internal object OfferStore {
    private val lock = CardsReentrantLock()
    private val offers = LinkedHashMap<String, Offer>()
    private val shown = MutableStateFlow<Map<String, Offer>>(emptyMap())

    val latestOffers: StateFlow<Map<String, Offer>> = shown.asStateFlow()

    fun update(sessionId: String, turnId: String, nowMillis: Long, change: (Offer) -> Offer): Offer = lock.withLock {
        val current = offers[sessionId]?.takeIf { it.turnId == turnId } ?: Offer(sessionId, turnId, emptyList(), nowMillis)
        val updated = change(current)
        offers.remove(sessionId)
        offers[sessionId] = updated
        while (offers.size > MAX_SESSIONS) {
            val eldest = offers.keys.firstOrNull() ?: break
            offers.remove(eldest)
        }
        shown.value = LinkedHashMap(offers)
        updated
    }

    fun latest(sessionId: String): Offer? = lock.withLock { offers[sessionId] }

    fun removeSession(sessionId: String) = lock.withLock {
        if (offers.remove(sessionId) != null) shown.value = LinkedHashMap(offers)
    }

    fun clear() = lock.withLock {
        offers.clear()
        shown.value = emptyMap()
    }

    private const val MAX_SESSIONS = 32
}

internal fun resolveOfferPick(
    text: String,
    previous: PriorTurnSummary?,
    offer: Offer?,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
): OfferPick? {
    if (previous == null || offer == null || offer.turnId != previous.turnId) return null
    if (nowMillis - offer.createdAtMillis > OFFER_TTL_MILLIS) return null
    val shown = previous.assistantText.displayChoiceReply(offer.options.map { it.label }).choices.map { it.label }
    pickedOption(text, shown, offer.options)?.let { (ordinal, option) ->
        val call = option.call ?: return null
        val said = cardText("选了第${ordinal}项「${option.label}」", "picked option $ordinal, \"${option.label}\"")
        return OfferPick(ordinal, option.label, listOf(call), formatBoundPickInput(said, text, listOf(call)))
    }
    val set = controlPicks(text, offer.controls) ?: return null
    val calls = set.flatMap { (control, value) -> control.callsAt(value) }.takeIf { it.isNotEmpty() } ?: return null
    val words = if (cardText("zh", "en") == "zh") ReplyWords.CHINESE else ReplyWords.ENGLISH
    val values = set.joinToString(words.list) { (control, value) -> control.valueText(value, words) }
    val said = cardText("控件设了$values", "set controls to $values")
    return OfferPick(0, set.joinToString(words.list) { it.first.label }, calls, formatBoundPickInput(said, text, calls))
}

private fun pickedOption(text: String, shown: List<String>, options: List<OfferOption>): Pair<Int, OfferOption>? {
    val spoken = text.offerKey()
    if (spoken.isEmpty()) return null
    pickOrdinal(spoken)?.let { ordinal ->
        val option = if (shown.isEmpty()) options.getOrNull(ordinal - 1)
        else shown.getOrNull(ordinal - 1)?.let { label -> options.firstOrNull { it.label.offerKey() == label.offerKey() } }
        return option?.let { ordinal to it }
    }
    val idx = options.indexOfFirst { spoken == it.label.offerKey() || spoken == it.label.substringBefore('（').substringBefore('(').offerKey() }
    return if (idx < 0) null else (idx + 1) to options[idx]
}

private fun pickOrdinal(spoken: String): Int? = when (spoken) {
    "1", "第1", "第1个", "第1项", "第一", "第一个", "第一项", "first", "the first", "the first one" -> 1
    "2", "第2", "第2个", "第2项", "第二", "第二个", "第二项", "second", "the second", "the second one" -> 2
    "3", "第3", "第3个", "第3项", "第三", "第三个", "第三项", "third", "the third", "the third one" -> 3
    "4", "第4", "第4个", "第4项", "第四", "第四个", "第四项", "fourth", "the fourth", "the fourth one" -> 4
    "5", "第5", "第5个", "第5项", "第五", "第五个", "第五项", "fifth", "the fifth", "the fifth one" -> 5
    "6", "第6", "第6个", "第6项", "第六", "第六个", "第六项", "sixth", "the sixth", "the sixth one" -> 6
    else -> null
}

private fun formatBoundPickInput(said: String, raw: String, calls: List<BoundCall>): String = buildString {
    append("User ").append(said).append(" (raw: \"").append(raw).append("\"). Execute bound calls:\n")
    calls.forEach { call -> append("- ").append(call.qualifiedName).append(' ').append(call.argumentsJson).append('\n') }
}.trimEnd()

private const val OFFER_TTL_MILLIS = 15 * 60 * 1000L
