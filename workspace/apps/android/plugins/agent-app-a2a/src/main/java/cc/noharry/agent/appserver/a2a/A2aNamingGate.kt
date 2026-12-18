package cc.noharry.agent.appserver.a2a

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Enforces that the user explicitly named an enabled A2A agent (or answered its question) before delegating. */
internal class A2aNamingGate(
    private val userInput: String,
    private val agents: List<String>,
    private val nicknames: List<String> = A2aRuntime.host.nicknames,
    private val previousQuestion: String? = null,
) {
    /** Returns null when allowed, or a denial reason when the user did not name any enabled agent. */
    fun checkDenialReason(toolName: String, argumentsJson: String): String? {
        if (!toolName.endsWith(A2A_SEND_TOOL)) return null
        if (namesAgent(userInput, agents, nicknames) || confirmsNamedAgent() || argumentsJson.answersAgentQuestion()) return null
        val orSaid = nicknames.takeIf { it.isNotEmpty() }?.let { " (or say ${it.joinToString(" / ")})" }.orEmpty()
        return "Not sent: the user did not name ${agents.joinToString(" or ")}$orSaid. Do background or parallel " +
            "work yourself, or with spawn_agent when it is offered; for an errand that needs the user's own account, first " +
            "ask whether to hand it to that agent."
    }

    private fun confirmsNamedAgent(): Boolean {
        val question = previousQuestion ?: return false
        if ('?' !in question && '？' !in question) return false
        val reply = userInput.trim().lowercase().filter(Char::isLetterOrDigit)
        return reply in setOf("yes", "ok", "okay", "sure", "好的", "好", "可以", "确认", "是的") && namesAgent(question, agents, nicknames)
    }
}

internal fun namesAgent(text: String, agents: List<String>, nicknames: List<String> = A2aRuntime.host.nicknames): Boolean {
    val said = text.lowercase()
    if (agents.isNotEmpty() && nicknames.any { it.lowercase() in said }) return true
    return agents.any { label ->
        val name = label.trim().lowercase()
        val word = name.split(' ', '-', '_').firstOrNull { it.length >= MIN_NAME_CHARS && it !in GENERIC_WORDS }
        listOfNotNull(name.takeIf(String::isNotEmpty), word).any { it in said }
    }
}

private fun String.answersAgentQuestion(): Boolean = runCatching {
    Json.parseToJsonElement(this).jsonObject["taskId"]?.jsonPrimitive?.content?.isNotBlank() == true
}.getOrDefault(false)

private const val A2A_SEND_TOOL = "a2a_message_send"
private const val MIN_NAME_CHARS = 2
private val GENERIC_WORDS = setOf("my", "the", "ai", "bot", "agent", "assistant")
