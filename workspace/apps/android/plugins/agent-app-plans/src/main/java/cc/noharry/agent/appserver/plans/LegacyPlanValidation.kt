package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.PlanEnd
import cc.noharry.agent.appserver.protocol.WatchMode
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import kotlinx.serialization.json.*

/** Legacy decoding is permissive for display, but import must never commit a silently reduced book. */
internal fun validateLegacyPlanBook(plans: JsonArray, history: JsonArray) {
    plans.forEach { value ->
        val plan = value as? JsonObject ?: invalidLegacyPlan()
        listOf("id", "title", "message").forEach { plan.stringType(it) }
        listOf("instruction", "said", "end").forEach { plan.stringType(it, nullable = true) }
        plan["end"]?.takeUnless { it == JsonNull }?.let { require(PlanEnd.byId(it.jsonPrimitive.content) != null) { "Invalid legacy plan end." } }
        listOf("createdAt", "lastFiredAt", "lastDueAt", "firedCount").forEach { plan.longType(it) }
        plan.booleanType("enabled")
        plan["actions"]?.let { actions ->
            require(actions is JsonArray) { "Invalid legacy plan actions." }
            actions.forEach { action -> validateLegacyAction(action as? JsonObject ?: invalidLegacyPlan()) }
        }
        validateLegacyTrigger(plan["trigger"] as? JsonObject ?: invalidLegacyPlan())
    }
    history.forEach { value ->
        val firing = value as? JsonObject ?: invalidLegacyPlan()
        firing.stringType("planId"); firing.stringType("title"); firing.longType("at")
        firing["note"]?.let { note -> when (note) {
            is JsonObject -> ProtocolJson.decodeFromJsonElement(Finding.serializer(), note)
            is JsonPrimitive -> require(note.isString) { "Invalid legacy plan history note." }
            else -> invalidLegacyPlan()
        } }
    }
}

private fun validateLegacyAction(action: JsonObject) {
    require((action["server"] as? JsonPrimitive)?.isString == true) { "Invalid legacy action server." }
    require((action["tool"] as? JsonPrimitive)?.let { it.isString && it.content.isNotBlank() } == true) { "Invalid legacy action tool." }
    action.stringType("label")
    action["arguments"]?.let { require(it is JsonObject) { "Invalid legacy action arguments." } }
}

private fun validateLegacyTrigger(trigger: JsonObject) {
    trigger.stringType("type")
    listOf("server", "uri", "field", "op", "text", "tool", "mode").forEach { trigger.stringType(it) }
    listOf("at", "minute", "hold", "poll").forEach { trigger.longType(it) }
    trigger.booleanType("repeat")
    trigger["days"]?.let { days ->
        require(days is JsonArray && days.all { day -> (day as? JsonPrimitive)?.intOrNull?.let { it in 1..7 } == true }) { "Invalid legacy repeat days." }
    }
    trigger["where"]?.let { where -> require(where is JsonObject && where.values.all { it is JsonPrimitive }) { "Invalid legacy watch filter." } }
    trigger["arguments"]?.let { require(it is JsonObject) { "Invalid legacy watch arguments." } }
    trigger["value"]?.let { require(it is JsonPrimitive) { "Invalid legacy watch threshold." } }
    trigger["mode"]?.let { require(WatchMode.byId(it.jsonPrimitive.content) != null) { "Invalid legacy watch mode." } }
    trigger["margin"]?.let { require((it as? JsonPrimitive)?.doubleOrNull?.isFinite() == true) { "Invalid legacy watch margin." } }
}

private fun JsonObject.stringType(name: String, nullable: Boolean = false) {
    this[name]?.let { require(nullable && it == JsonNull || it is JsonPrimitive && it.isString) { "Invalid legacy plan $name." } }
}
private fun JsonObject.longType(name: String) {
    this[name]?.takeUnless { it == JsonNull }?.let { require((it as? JsonPrimitive)?.longOrNull != null) { "Invalid legacy plan $name." } }
}
private fun JsonObject.booleanType(name: String) {
    this[name]?.let { require((it as? JsonPrimitive)?.booleanOrNull != null) { "Invalid legacy plan $name." } }
}
private fun invalidLegacyPlan(): Nothing = throw IllegalArgumentException("Invalid nested legacy plan value.")
