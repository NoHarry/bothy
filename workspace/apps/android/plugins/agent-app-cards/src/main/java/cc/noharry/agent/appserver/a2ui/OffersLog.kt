@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.a2ui

import cc.noharry.agent.appserver.protocol.view.BoundCall
import cc.noharry.agent.appserver.protocol.view.Offer
import cc.noharry.agent.appserver.runtime.PreviousExchange
import cc.noharry.agent.appserver.server.PluginFacts
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

/** The thread log owns the enriched offer and checked pick; the singleton is only its synchronous UI cache. */
internal class OffersLog(private val facts: PluginFacts) {
    val view = facts.projection(OffersProjection)
    private val writes = Mutex()

    suspend fun update(id: String, turn: String, at: Long, change: (Offer) -> Offer): Offer = writes.withLock {
        val old = view.thread(id).offer?.takeIf { it.turnId == turn } ?: Offer(id, turn, emptyList(), at)
        val next = change(old)
        facts.append(id, "offer", Json.encodeToJsonElement(Offer.serializer(), next).jsonObject)
        val state = view.thread(id)
        OfferStore.restore(id, state.offered(), state.pick)
        next
    }

    suspend fun prepareInput(id: String, text: String, previous: PreviousExchange?): String? = writes.withLock {
        val state = view.thread(id)
        val pick = offerPick(text, previous, state.offered())
        if (pick != null) {
            facts.append(id, "pick", buildJsonObject {
                put("offer", state.offerSeq)
                if (pick.ordinal > 0) put("ordinal", pick.ordinal)
                put("label", pick.label)
                put("calls", Json.encodeToJsonElement(ListSerializer(BoundCall.serializer()), pick.calls))
                put("input", pick.input)
            })
        }
        OfferStore.restore(id, state.offered(), pick ?: state.pick)
        pick?.input
    }
}

internal data class OffersState(val offer: Offer? = null, val offerSeq: Long = -1, val turn: String? = null, val pick: OfferPick? = null) {
    fun offered(now: Long = System.currentTimeMillis()): Offer? = offer?.takeIf {
        it.turnId == turn && now - it.createdAtMillis <= OFFER_TTL_MILLIS
    }
}

internal object OffersProjection : LogProjection<OffersState> {
    override val id = "offers"
    override val version = 1
    override fun initial() = OffersState()
    override fun apply(state: OffersState, event: SessionEvent): OffersState = when (val value = event.payload) {
        is SessionEventPayload.RunStarted -> state.copy(turn = event.turnId ?: state.turn)
        is SessionEventPayload.Fact -> if (value.ns == "cards") foldFact(state, event.seq, value) else state
        else -> state
    }

    private fun foldFact(state: OffersState, seq: Long, fact: SessionEventPayload.Fact): OffersState {
        val body = fact.body.json() as? JsonObject ?: return state
        return when (fact.kind) {
            "offer" -> Json.decodeFromJsonElement(Offer.serializer(), body).let { state.copy(offer = it, offerSeq = seq, turn = it.turnId) }
            "pick" -> state.copy(pick = body.pick())
            else -> state
        }
    }

    override fun encode(state: OffersState): String = buildJsonObject {
        state.offer?.let { put("offer", Json.encodeToJsonElement(Offer.serializer(), it)) }
        put("seq", state.offerSeq)
        state.turn?.let { put("turn", it) }
        state.pick?.let { pick -> putJsonObject("pick") {
            put("ordinal", pick.ordinal); put("label", pick.label); put("input", pick.input)
            put("calls", Json.encodeToJsonElement(ListSerializer(BoundCall.serializer()), pick.calls))
        } }
    }.toString()

    override fun decode(text: String): OffersState = Json.parseToJsonElement(text).jsonObject.let { body ->
        OffersState(body["offer"]?.let { Json.decodeFromJsonElement(Offer.serializer(), it) }, body["seq"]!!.jsonPrimitive.long,
            body["turn"]?.jsonPrimitive?.content, (body["pick"] as? JsonObject)?.pick())
    }
}

private fun JsonObject.pick() = OfferPick(this["ordinal"]?.jsonPrimitive?.int ?: 0, this["label"]!!.jsonPrimitive.content,
    Json.decodeFromJsonElement(ListSerializer(BoundCall.serializer()), this["calls"]!!), this["input"]!!.jsonPrimitive.content)

private fun SessionJson.json(): JsonElement = when (this) {
    SessionJson.Null -> JsonNull
    is SessionJson.Text -> JsonPrimitive(value)
    is SessionJson.Bool -> JsonPrimitive(value)
    is SessionJson.Number -> Json.parseToJsonElement(literal)
    is SessionJson.Array -> JsonArray(values.map { it.json() })
    is SessionJson.Object -> JsonObject(values.mapValues { it.value.json() })
}
