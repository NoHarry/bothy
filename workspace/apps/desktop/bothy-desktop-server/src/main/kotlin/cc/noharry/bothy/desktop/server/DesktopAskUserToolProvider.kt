@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * First-party interactive clarification tool (`ask_user`) routed over `AppServer`'s
 * `question/asked` notification and `question/answer` RPC channel.
 */
internal class DesktopAskUserToolProvider(
    private val askQuestion: suspend (
        sessionId: SessionId,
        turnId: TurnId,
        text: String,
        choices: List<String>,
        timeoutMillis: Long?,
    ) -> String?,
) : ToolProvider {
    override val providerId: String = PROVIDER_ID
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe(16)

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult(ToolProviderStatus.CONNECTED)

    override suspend fun listTools(): List<ToolDescriptor> = listOf(DESCRIPTOR)

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        if (toolName != TOOL_ASK_USER) {
            return fail("UNKNOWN_TOOL", "Unknown ask_user tool '$toolName'.")
        }
        val obj = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return fail("INVALID_ARGUMENTS", "Arguments must be a JSON object.")
        val question = (obj["question"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return fail("MISSING_QUESTION", "'question' must be a non-empty string.")
        val choices = parseChoices(obj["choices"])
        val timeoutMs = (obj["timeout_ms"] as? JsonPrimitive)?.longOrNull?.coerceIn(1_000L, MAX_TIMEOUT_MS)
        val turnId = context.turnId ?: TurnId(context.requestId.ifBlank { "turn-ask" })
        val answer = askQuestion(SessionId(context.sessionId), turnId, question, choices, timeoutMs)
            ?: return fail(
                "INTERACTION_UNAVAILABLE",
                "No interactive client answered the question (non-interactive mode or timed out).",
            )
        return ToolCallResult(
            success = true,
            resultJson = buildJsonObject {
                put("ok", true)
                put("question", question)
                put("answer", answer)
            }.toString(),
            outcomeKind = ToolOutcomeKind.COMPLETED,
        )
    }

    private fun parseChoices(raw: Any?): List<String> = (raw as? JsonArray)
        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
        ?.distinct()
        ?.take(MAX_CHOICES)
        .orEmpty()

    private fun fail(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject { put("ok", false); put("code", code); put("message", message) }.toString(),
        outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
    )

    companion object {
        const val PROVIDER_ID: String = "desktop_ask_user"
        const val TOOL_ASK_USER: String = "ask_user"
        private const val MAX_CHOICES = 12
        private const val MAX_TIMEOUT_MS = 300_000L

        private val DESCRIPTOR = ToolDescriptor(
            name = TOOL_ASK_USER,
            description = "Ask the interactive user a concise clarifying question with optional selectable choices and wait for their answer.",
            inputSchemaJson = """{"type":"object","properties":{"question":{"type":"string","minLength":1},"choices":{"type":"array","items":{"type":"string"}},"timeout_ms":{"type":"integer","minimum":1000,"maximum":300000}},"required":["question"],"additionalProperties":false}""",
            effectKind = "READ_ONLY",
        )
    }
}
