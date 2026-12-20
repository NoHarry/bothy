package cc.noharry.bothy.mobile.server

import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.session.ToolPolicyEvaluator
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolUse
import cc.noharry.bothy.mobile.core.MobileTransactionPolicy
import cc.noharry.bothy.mobile.core.normalizeTransactionArguments as coreNormalizeTransactionArguments

/** Android wrapper delegating directly to pure-KMP [MobileTransactionPolicy] in `:bothy-mobile-core`. */
internal class MobileActionGate(
    @Suppress("UNUSED_PARAMETER") userInput: String = "",
    child: Boolean = false,
    @Suppress("UNUSED_PARAMETER") previousQuestion: String? = null,
    planModeSupplier: () -> Boolean = { false },
) : RuntimeHook, ToolPolicyEvaluator {
    private val delegate = MobileTransactionPolicy(child = child, planModeSupplier = planModeSupplier)

    override suspend fun evaluate(
        toolName: String,
        toolRisk: RuntimeEffectKind,
        sourceTrust: ToolExecutionTrustLevel,
        argumentsJson: String,
        providerId: String,
    ): ToolPolicyDecision = delegate.evaluate(toolName, toolRisk, sourceTrust, argumentsJson, providerId)

    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision =
        delegate.onPreToolUse(call, context)
}

internal fun normalizeTransactionArguments(argumentsJson: String): String? =
    coreNormalizeTransactionArguments(argumentsJson)
