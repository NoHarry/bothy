package cc.noharry.bothy.mobile.core

import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolUse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-KMP transaction confirmation gate shared across Android and iOS mobile hosts.
 *
 * Implements both [ToolPolicyEvaluator] (for Ring-1 `TurnExecutionBinding` enforcement) and [RuntimeHook]
 * (for direct two-pass confirmation verification):
 * - Child/subagent runs are always denied transaction calls.
 * - Malformed or non-object JSON arguments are denied fail-closed.
 * - First transaction call requires explicit interactive confirmation with `alwaysAsk = true`,
 *   which cannot be bypassed even under `ApprovalPolicy.APPROVE_ALL`.
 * - Any second or argument-mutated transaction call in the same turn is denied.
 */
class MobileTransactionPolicy(
    private val child: Boolean = false,
    private val planModeSupplier: () -> Boolean = { false },
) : RuntimeHook, ToolPolicyEvaluator {
    private val mutex = Mutex()
    private val pendingCalls = LinkedHashSet<TransactionCallKey>()
    private var authorizedCall: TransactionCallKey? = null
    private var askedCalls = 0

    override suspend fun evaluate(
        toolName: String,
        toolRisk: RuntimeEffectKind,
        sourceTrust: ToolExecutionTrustLevel,
        argumentsJson: String,
        providerId: String,
    ): ToolPolicyDecision {
        if (planModeSupplier() && !MobilePlanMode.isAllowedInPlanMode(toolName, argumentsJson, toolRisk)) {
            return ToolPolicyDecision.Deny(
                MobilePlanMode.rejectionMessage(toolName),
                MobilePlanMode.ERROR_CODE,
            )
        }
        if (!isTransactionTool(toolName)) return ToolPolicyDecision.Allow
        if (child) return ToolPolicyDecision.Deny(MOBILE_CHILD_REFUSED, CODE_CHILD_FORBIDDEN)
        val normalized = normalizeTransactionArguments(argumentsJson)
            ?: return ToolPolicyDecision.Deny(MOBILE_INVALID_TRANSACTION_ARGS, CODE_INVALID_ARGS)
        return mutex.withLock {
            if (askedCalls >= 1) {
                ToolPolicyDecision.Deny(MOBILE_SECOND_TRANSACTION_REFUSED, CODE_SECOND_TX_REFUSED)
            } else {
                askedCalls += 1
                ToolPolicyDecision.Ask(
                    reason = "$MOBILE_CONFIRMATION_REASON ($toolName: $normalized)",
                    alwaysAsk = true,
                    domain = "transaction:$toolName",
                )
            }
        }
    }

    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
        if (planModeSupplier() && !MobilePlanMode.isAllowedInPlanMode(call.toolName, call.argumentsJson)) {
            return HookDecision.Deny(
                reason = "${MobilePlanMode.ERROR_CODE}: ${MobilePlanMode.rejectionMessage(call.toolName)}",
            )
        }
        if (!isTransactionTool(call.toolName)) return HookDecision.Allow()
        if (child) return HookDecision.Deny(reason = MOBILE_CHILD_REFUSED)
        val normalized = normalizeTransactionArguments(call.argumentsJson)
            ?: return HookDecision.Deny(reason = MOBILE_INVALID_TRANSACTION_ARGS)
        val key = TransactionCallKey(call.toolCallId, call.toolName, normalized)
        return evaluateHookPass(key, context.approvedConfirmation)
    }

    private suspend fun evaluateHookPass(key: TransactionCallKey, approved: Boolean): HookDecision = mutex.withLock {
        val authorized = authorizedCall
        if (authorized != null) {
            return@withLock if (approved && authorized == key) {
                HookDecision.Allow()
            } else {
                HookDecision.Deny(reason = MOBILE_SECOND_TRANSACTION_REFUSED)
            }
        }
        if (approved) {
            if (pendingCalls.remove(key)) {
                pendingCalls.clear()
                authorizedCall = key
                return@withLock HookDecision.Allow()
            }
            return@withLock HookDecision.Deny(reason = MOBILE_UNREQUESTED_TRANSACTION_REFUSED)
        }
        pendingCalls.add(key)
        HookDecision.RequireConfirmation(
            reason = MOBILE_CONFIRMATION_REASON,
            prompt = "Confirm transaction ${key.toolName} with arguments ${key.normalizedArgumentsJson}?",
            alwaysAsk = true,
        )
    }

    private data class TransactionCallKey(
        val toolCallId: String,
        val toolName: String,
        val normalizedArgumentsJson: String,
    )

    companion object {
        const val CODE_CHILD_FORBIDDEN: String = "TRANSACTION_CHILD_DENIED"
        const val CODE_INVALID_ARGS: String = "TRANSACTION_INVALID_ARGS"
        const val CODE_SECOND_TX_REFUSED: String = "TRANSACTION_LIMIT_EXCEEDED"
    }
}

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
