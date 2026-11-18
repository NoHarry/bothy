package cc.noharry.agent.appserver.a2a

import cc.noharry.agent.appserver.protocol.DelegationView
import cc.noharry.agent.appserver.server.PluginFacts
import kotlinx.serialization.json.*

/** Remote task ids are arbitrary strings; their full values remain in the body when a fact key needs a digest. */
internal fun a2aFactKey(kind: String, taskId: String, number: Int? = null): String {
    val suffix = number?.let { ":$it" }.orEmpty()
    val plain = "$kind:$taskId$suffix"
    if (plain.toByteArray(Charsets.UTF_8).size <= 128) return plain
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(taskId.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    return "$kind:$digest$suffix"
}

/** Full remote/user text stays in immutable host blobs; reducers and snapshots contain only small metadata. */
internal suspend fun appendA2aFact(facts: PluginFacts, kind: String, body: JsonObject, key: String? = null): Long {
    val bytes = body.toString().toByteArray(Charsets.UTF_8)
    if (bytes.size <= 48 * 1024) return facts.append(null, kind, body, key)
    val large = when (kind) {
        "delegated" -> setOf("request")
        "state" -> setOf("view")
        "report" -> setOf("view", "display", "model", "question")
        else -> emptySet()
    }
    val sha = facts.putBlob(null, bytes, "application/json")
    return facts.append(null, kind, JsonObject(body.filterKeys { it !in large } + ("payloadSha" to JsonPrimitive(sha))), key)
}

/** Blob reads are a disposable view operation, outside the pure projection fold. */
internal suspend fun materializeA2aState(facts: PluginFacts, state: A2aLogState): A2aLogState {
    val loaded = HashMap<String, JsonObject>()
    suspend fun payload(sha: String): JsonObject = loaded[sha] ?: run {
        val bytes = checkNotNull(facts.readBlob(null, sha)) { "An A2A payload blob is unavailable." }
        Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject.also { loaded[sha] = it }
    }
    val reports = state.reports.mapValues { (_, row) ->
        val body = row.payloadBlob?.let { payload(it) }
        if (body == null) row else row.copy(report = row.report.copy(display = body.text("display"), model = body.text("model")))
    }
    val cutoff = System.currentTimeMillis() - A2A_QUESTION_TTL_MS
    val shown = state.entries.values.filter { it.open || !it.view.stage.settled || it.view.updatedAtEpochMillis >= cutoff }
        .sortedBy { it.view.startedAtEpochMillis }.takeLast(12).mapTo(HashSet()) { it.delegation.taskId }
    val entries = state.entries.mapValues { (id, row) ->
        val question = row.question?.takeIf { it.askedAtEpochMillis >= cutoff }
        if (!row.open && id !in shown && question == null) row else {
            val original = row.delegationBlob?.let { payload(it) }
            val body = row.viewBlob?.let { payload(it) }
            val view = body?.get("view")?.let { Json.decodeFromJsonElement(DelegationView.serializer(), it) }
                ?.copy(stage = row.view.stage) ?: row.view
            row.copy(delegation = original?.let { row.delegation.copy(instruction = it.text("request")) } ?: row.delegation,
                view = original?.let { view.copy(request = it.text("request")) } ?: view,
                question = question?.let { it.copy(question = body?.text("question") ?: it.question) } ?: row.question)
        }
    }
    return state.copy(entries = entries, reports = reports)
}
