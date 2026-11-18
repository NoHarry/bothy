@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.a2a

import cc.noharry.agent.appserver.protocol.DelegationStage
import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionJson
import kotlinx.serialization.json.*

internal data class A2aEntry(
    val delegation: A2aDelegation,
    val view: DelegationView,
    val open: Boolean = true,
    val reportNumber: Int = 0,
    val question: A2aPendingQuestion? = null,
    val delegationBlob: String? = null,
    val viewBlob: String? = null,
)

internal data class A2aLoggedReport(
    val taskId: String,
    val number: Int,
    val kind: String,
    val report: A2aReport,
    val stage: DelegationStage,
    val pictures: List<String>,
    val payloadBlob: String? = null,
)

internal data class A2aLogState(
    val entries: Map<String, A2aEntry> = emptyMap(),
    val reports: Map<String, A2aLoggedReport> = emptyMap(),
) {
    fun questions(label: String, now: Long): List<A2aPendingQuestion> = entries.values.mapNotNull { it.question }
        .filter { it.agentLabel == label && it.askedAtEpochMillis >= now - A2A_QUESTION_TTL_MS }.sortedBy { it.askedAtEpochMillis }
}

/** Host facts own the open set and questions. P12 completion releases a report's large payload from the snapshot. */
internal object A2aProjection : LogProjection<A2aLogState> {
    override val id = "delegations"
    override val version = 2
    override fun initial() = A2aLogState()

    override fun apply(state: A2aLogState, event: SessionEvent): A2aLogState { return when (val p = event.payload) {
        is SessionEventPayload.Fact -> {
            if (p.ns != "a2a") return state
            val body = p.body.json().jsonObject
            when (p.kind) {
                "delegated" -> state.delegated(body, event.recordedAtEpochMillis)
                "state" -> state.changed(body)
                "report" -> state.reported(body, event.recordedAtEpochMillis)
                "answered" -> state.entries[body.text("taskId")]?.let { entry -> state.copy(entries = state.entries +
                    (entry.delegation.taskId to entry.copy(question = null))) } ?: state
                else -> state
            }
        }
        is SessionEventPayload.DeliveryDone -> state.delivered(p.key)
        else -> state
    } }

    private fun A2aLogState.delegated(body: JsonObject, at: Long): A2aLogState {
        val id = body.text("taskId")
        if (id in entries) return this
        val d = A2aDelegation(body.text("agentLabel"), id, body.text("request"), body.long("startedAt", at),
            body.text("profileId"), body.optional("threadId"), body.optional("contextId"))
        val view = DelegationView(d.profileId, d.agentLabel, d.taskId, d.instruction, d.startedAtEpochMillis, DelegationStage.DELIVERED)
        return copy(entries = entries + (id to A2aEntry(d, view, delegationBlob = body.optional("payloadSha"))))
    }

    private fun A2aLogState.changed(body: JsonObject): A2aLogState {
        val id = body.text("taskId")
        val entry = entries[id] ?: return this
        val view = body["view"]?.let { Json.decodeFromJsonElement(DelegationView.serializer(), it) }
            ?: entry.view.copy(stage = DelegationStage.valueOf(body.text("state")), updatedAtEpochMillis = body.long("at", entry.view.updatedAtEpochMillis))
        val open = body["open"]?.jsonPrimitive?.booleanOrNull ?: !view.stage.settled
        return copy(entries = entries + (id to entry.copy(view = view, open = open, viewBlob = body.optional("payloadSha"))))
    }

    private fun A2aLogState.reported(body: JsonObject, at: Long): A2aLogState {
        val id = body.text("taskId")
        val entry = entries[id] ?: return this
        val number = body.getValue("number").jsonPrimitive.int
        val key = body.text("deliveryKey")
        val report = A2aReport(body.text("display"), body.text("model"), id, key, entry.delegation.threadId)
        val kind = body.text("kind")
        val stage = body.optional("stage")?.let(DelegationStage::valueOf) ?: when (kind) {
            "DONE" -> DelegationStage.DONE
            "ASKING" -> DelegationStage.ASKING
            "LOST" -> DelegationStage.LOST
            else -> DelegationStage.FAILED
        }
        val pictures = body["pictures"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        val logged = A2aLoggedReport(id, number, kind, report, stage, pictures, body.optional("payloadSha"))
        val question = if (kind == "ASKING") A2aPendingQuestion(entry.delegation.agentLabel, id, body.text("question"), at) else null
        val view = body["view"]?.let { Json.decodeFromJsonElement(DelegationView.serializer(), it) }
            ?: entry.view.copy(stage = DelegationStage.REPORTING, outcome = report.display, updatedAtEpochMillis = at)
        return copy(entries = entries + (id to entry.copy(view = view, open = false, reportNumber = number, question = question,
            viewBlob = body.optional("payloadSha"))),
            reports = reports + (key to logged))
    }

    private fun A2aLogState.delivered(key: String): A2aLogState {
        val report = reports[key] ?: return this
        val entry = entries[report.taskId] ?: return copy(reports = reports - key)
        val current = if (entry.reportNumber == report.number && !entry.open) entry.copy(view = entry.view.copy(stage = report.stage)) else entry
        return copy(entries = entries + (report.taskId to current), reports = reports - key)
    }

    override fun encode(state: A2aLogState): String = buildJsonObject {
        putJsonArray("entries") { state.entries.toSortedMap().values.forEach { add(it.json()) } }
        putJsonArray("reports") { state.reports.toSortedMap().values.forEach { add(it.json()) } }
    }.toString()

    override fun decode(text: String): A2aLogState {
        val root = Json.parseToJsonElement(text).jsonObject
        val entries = root.getValue("entries").jsonArray.map { decodedEntry(it.jsonObject) }.associateBy { it.delegation.taskId }
        val reports = root.getValue("reports").jsonArray.map { decodedReport(it.jsonObject) }.associateBy { it.report.deliveryKey }
        return A2aLogState(entries, reports)
    }
}

internal fun A2aDelegation.json(): JsonObject = buildJsonObject {
    put("taskId", taskId); put("profileId", profileId); put("agentLabel", agentLabel); put("request", instruction)
    put("startedAt", startedAtEpochMillis); put("threadId", threadId); put("contextId", contextId)
    putJsonObject("about") { put("thread", threadId) }
}

private fun A2aEntry.json(): JsonObject = buildJsonObject {
    put("delegation", delegation.json()); put("view", Json.encodeToJsonElement(DelegationView.serializer(), view))
    put("open", open); put("reportNumber", reportNumber)
    put("delegationBlob", delegationBlob); put("viewBlob", viewBlob)
    question?.let { putJsonObject("question") { put("text", it.question); put("at", it.askedAtEpochMillis) } }
}

private fun decodedEntry(body: JsonObject): A2aEntry {
    val row = body.getValue("delegation").jsonObject
    val d = A2aDelegation(row.text("agentLabel"), row.text("taskId"), row.text("request"), row.long("startedAt"),
        row.text("profileId"), row.optional("threadId"), row.optional("contextId"))
    val question = body["question"]?.jsonObject?.let { A2aPendingQuestion(d.agentLabel, d.taskId, it.text("text"), it.long("at")) }
    return A2aEntry(d, Json.decodeFromJsonElement(DelegationView.serializer(), body.getValue("view")),
        body.getValue("open").jsonPrimitive.boolean, body.getValue("reportNumber").jsonPrimitive.int, question,
        body.optional("delegationBlob"), body.optional("viewBlob"))
}

private fun A2aLoggedReport.json(): JsonObject = buildJsonObject {
    put("taskId", taskId); put("number", number); put("kind", kind); put("display", report.display); put("model", report.model)
    put("deliveryKey", report.deliveryKey); put("threadId", report.threadId); put("stage", stage.name)
    put("payloadBlob", payloadBlob)
    putJsonArray("pictures") { pictures.forEach { add(it) } }
}

private fun decodedReport(body: JsonObject) = A2aLoggedReport(body.text("taskId"), body.getValue("number").jsonPrimitive.int,
    body.text("kind"), A2aReport(body.text("display"), body.text("model"), body.text("taskId"), body.text("deliveryKey"),
        body.optional("threadId")), DelegationStage.valueOf(body.text("stage")), body.getValue("pictures").jsonArray.map { it.jsonPrimitive.content },
    body.optional("payloadBlob"))

internal fun JsonObject.text(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
internal fun JsonObject.optional(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull
internal fun JsonObject.long(key: String, default: Long = 0): Long = this[key]?.jsonPrimitive?.longOrNull ?: default
private fun SessionJson.json(): JsonElement = when (this) {
    SessionJson.Null -> JsonNull
    is SessionJson.Text -> JsonPrimitive(value)
    is SessionJson.Bool -> JsonPrimitive(value)
    is SessionJson.Number -> Json.parseToJsonElement(literal)
    is SessionJson.Array -> JsonArray(values.map { it.json() })
    is SessionJson.Object -> JsonObject(values.mapValues { it.value.json() })
}

internal const val A2A_QUESTION_TTL_MS = 30 * 60_000L
