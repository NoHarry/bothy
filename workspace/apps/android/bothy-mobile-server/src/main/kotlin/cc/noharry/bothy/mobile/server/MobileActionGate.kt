package cc.noharry.bothy.mobile.server

import cc.noharry.agent.appserver.tools.isTransaction
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolUse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Guards ordering and payment tools ([isTransaction]) with a structured, argument-bound, two-pass
 * confirmation gate.
 *
 * - Child/subagent runs are always denied transaction calls.
 * - Free-form text and unverified text markers in [userInput] (including plain-text card pick
 *   frames whose backing `OfferStore` is internal to `agent-app-cards`) never bypass confirmation.
 * - Pass 1 (`approvedConfirmation = false`) records the canonicalized
 *   `(toolCallId, toolName, normalizedArgumentsJson)` tuple and returns
 *   [HookDecision.RequireConfirmation] with `alwaysAsk = true`, so even `ALLOW_ALL_SESSION`
 *   cannot auto-approve a transaction.
 * - Pass 2 (`approvedConfirmation = true`) promotes ONLY a previously requested call with the
 *   exact same canonicalized key to the turn's single [authorizedCall] and returns
 *   [HookDecision.Allow]. Any unrequested, argument-mutated, or second transaction call in the
 *   same turn is denied.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class MobileActionGate(
    @Suppress("UNUSED_PARAMETER") userInput: String = "",
    private val child: Boolean = false,
    @Suppress("UNUSED_PARAMETER") previousQuestion: String? = null,
) : RuntimeHook {
    private val lock = Any()
    private val pendingCalls = LinkedHashSet<TransactionCallKey>()
    private var authorizedCall: TransactionCallKey? = null

    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
        if (!isTransaction(call.toolName)) return HookDecision.Allow()
        if (child) return HookDecision.Deny(reason = MOBILE_CHILD_REFUSED)
        val callKey = canonicalCallKey(call)
            ?: return HookDecision.Deny(reason = MOBILE_INVALID_TRANSACTION_ARGS)
        return evaluateTransactionCall(callKey, context.approvedConfirmation)
    }

    private fun evaluateTransactionCall(
        callKey: TransactionCallKey,
        approvedConfirmation: Boolean,
    ): HookDecision = synchronized(lock) {
        val authorized = authorizedCall
        if (authorized != null) {
            return if (approvedConfirmation && authorized == callKey) {
                HookDecision.Allow()
            } else {
                HookDecision.Deny(reason = MOBILE_SECOND_TRANSACTION_REFUSED)
            }
        }
        if (approvedConfirmation) {
            if (pendingCalls.remove(callKey)) {
                pendingCalls.clear()
                authorizedCall = callKey
                return HookDecision.Allow()
            }
            return HookDecision.Deny(reason = MOBILE_UNREQUESTED_TRANSACTION_REFUSED)
        }
        pendingCalls.add(callKey)
        return HookDecision.RequireConfirmation(
            reason = MOBILE_CONFIRMATION_REASON,
            prompt = "Confirm transaction ${callKey.toolName} with arguments ${callKey.normalizedArgumentsJson}?",
            alwaysAsk = true,
        )
    }
}

private data class TransactionCallKey(
    val toolCallId: String,
    val toolName: String,
    val normalizedArgumentsJson: String,
)

private fun canonicalCallKey(call: ToolUse): TransactionCallKey? {
    val normalizedArgs = normalizeTransactionArguments(call.argumentsJson) ?: return null
    return TransactionCallKey(
        toolCallId = call.toolCallId,
        toolName = call.toolName,
        normalizedArgumentsJson = normalizedArgs,
    )
}

/** Parses a JSON object string into a key-sorted canonical JSON representation, or null if invalid. */
internal fun normalizeTransactionArguments(argumentsJson: String): String? {
    val trimmed = argumentsJson.trim()
    if (trimmed.isEmpty()) return null
    val parsed = runCatching { CANONICAL_JSON.parseToJsonElement(trimmed) }.getOrNull() ?: return null
    if (parsed !is JsonObject) return null
    return canonicalizeJsonElement(parsed).toString()
}

private fun canonicalizeJsonElement(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.entries
            .sortedBy { it.key }
            .associate { (key, value) -> key to canonicalizeJsonElement(value) },
    )
    is JsonArray -> JsonArray(element.map(::canonicalizeJsonElement))
    is JsonPrimitive -> element
}

private val CANONICAL_JSON = Json

private const val MOBILE_CONFIRMATION_REASON =
    "Confirm this transaction before placing an order or making a payment."
private const val MOBILE_SECOND_TRANSACTION_REFUSED =
    "Transaction blocked: only one approved transaction call is permitted per turn."
private const val MOBILE_UNREQUESTED_TRANSACTION_REFUSED =
    "Transaction blocked: approved call does not match any pending transaction request or its arguments."
private const val MOBILE_INVALID_TRANSACTION_ARGS =
    "Transaction blocked: transaction tool arguments must be a valid JSON object."
private const val MOBILE_CHILD_REFUSED =
    "Subagents cannot place orders or pay: return the previewed order summary to the main agent so it can ask the user."
