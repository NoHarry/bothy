package cc.noharry.bothy.mobile.server

import cc.noharry.agent.appserver.a2ui.isBoundPick
import cc.noharry.agent.appserver.a2ui.picksBoundCall
import cc.noharry.agent.appserver.tools.isTransaction
import cc.noharry.agent.spi.ExperimentalAgentRuntimeApi
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolUse

/**
 * Guards ordering and payment tools ([isTransaction]) so a run never submits a real transaction
 * until the user explicitly confirms in reply to an order question, taps a bound option card,
 * or states an outright confirmation. One confirmation permits at most one transaction call.
 */
@OptIn(ExperimentalAgentRuntimeApi::class)
internal class MobileActionGate(
    private val userInput: String,
    private val child: Boolean = false,
    private val previousQuestion: String? = null,
) : RuntimeHook {
    @Volatile
    private var ordered = false

    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
        val name = call.toolName
        if (child) {
            return if (isTransaction(name)) HookDecision.Deny(reason = MOBILE_CHILD_REFUSED) else HookDecision.Allow()
        }
        if (isTransaction(name)) {
            if (ordered || !confirmsMobileTransaction(userInput, name, previousQuestion)) {
                return HookDecision.Deny(reason = MOBILE_TRANSACTION_REFUSED)
            }
            ordered = true
        }
        return HookDecision.Allow()
    }
}

/**
 * Checks whether [input] explicitly confirms calling transaction tool [toolName].
 */
internal fun confirmsMobileTransaction(
    input: String,
    toolName: String,
    previousQuestion: String? = null,
): Boolean {
    if (previousQuestion != null && ('?' in previousQuestion || '？' in previousQuestion)) {
        val howOften = MOBILE_HOW_OFTEN.containsMatchIn(input) && !MOBILE_ORDER_WORD.containsMatchIn(input)
        if (MOBILE_ORDER_TOPIC.containsMatchIn(previousQuestion) && mobileSaysYes(input) && !howOften) {
            return true
        }
    }
    if (input.isBoundPick()) return input.picksBoundCall(toolName)
    return MOBILE_OUTRIGHT.containsMatchIn(input) && !MOBILE_HOLD_OFF.containsMatchIn(input)
}

/**
 * Returns true only for a plain confirmation reply without follow-up questions or item edits.
 */
internal fun mobileSaysYes(reply: String): Boolean {
    val words = reply.lowercase().filter(Char::isLetterOrDigit)
    return words.isNotEmpty() && MOBILE_YES_ONLY.matches(words)
}

private val MOBILE_ORDER_TOPIC = Regex(
    "下单|付款|支付|订单|买单|结账|order|pay|payment|checkout|purchase",
    RegexOption.IGNORE_CASE,
)
private val MOBILE_YES_ONLY = Regex(
    "(?:好的?|好吧|行|可以|确认|确定|下单|付款|支付|付|买|嗯+|是的?|对的?|要的?|没问题|" +
        "ok|okay|yes|yeah|yep|sure|confirm|proceed|order|pay|now|" +
        "就|这次|直接|现在|马上|帮我|吧|啊|呀|了|呗)+",
)
private val MOBILE_HOW_OFTEN = Regex("每次|一次|这次|以后")
private val MOBILE_ORDER_WORD = Regex("下单|付|买|order|pay", RegexOption.IGNORE_CASE)
private val MOBILE_HOLD_OFF = Regex(
    "不要|不用|不需要|别|先不|暂时不|不急|留着|等等|再说|don't|dont|do not|wait|hold off|cancel|not now",
    RegexOption.IGNORE_CASE,
)
private val MOBILE_OUTRIGHT = Regex(
    "确认下单|直接下单|下单吧|马上下单|现在下单|直接付|现在付|付款吧|帮我付|下单并(付|支付)|" +
        "confirm order|place order now|pay now|order now",
    RegexOption.IGNORE_CASE,
)

private const val MOBILE_TRANSACTION_REFUSED =
    "Transaction blocked: placing an order or paying requires showing the user the order summary " +
        "(store, items, total price) and receiving their explicit confirmation first. " +
        "Preview the order and ask the user to confirm before calling this tool."
private const val MOBILE_CHILD_REFUSED =
    "Subagents cannot place orders or pay: return the previewed order summary to the main agent so it can ask the user."
