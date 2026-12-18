@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.tools

import android.content.Context
import cc.noharry.agent.appserver.plans.PLAN_TOOL
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.bothy.server.evidence.AnswerProblems
import cc.noharry.bothy.server.evidence.nameRouteProblems
import cc.noharry.bothy.server.evidence.requiresCarAction
import cc.noharry.bothy.server.mcp.DEBUG_MCP_PROVIDER_TOOLS_JSON
import cc.noharry.bothy.server.mcp.playgroundDeviceServers
import cc.noharry.bothy.server.voice.JevPrefetchProvider
import cc.noharry.bothy.server.voice.loadJevConfig
import cc.noharry.bothy.server.voice.loadJevKey

internal data class BothyRunFacts(
    val userInput: String,
    val child: Boolean = false,
    val previousQuestion: String? = null,
    val webSearch: Boolean = true,
    val subagentTypes: Set<String> = emptySet(),
)

/**
 * Bothy's run-level rules, gates, Jev tool prefetching, Playground device isolation, and subagent presets.
 */
internal object BothyRuns {
    fun contextLines(): List<String> = listOfNotNull(PlaygroundMode.line())

    fun systemRules(facts: BothyRunFacts): List<String> =
        listOfNotNull(WEB_SEARCH_RULE.takeIf { facts.webSearch }, WEB_VERIFY_RULE.takeIf { WEB_VERIFY_KIND in facts.subagentTypes })

    fun runHooks(facts: BothyRunFacts): List<RuntimeHook> = listOfNotNull(
        WebVerifyGate(facts.userInput).takeIf { WEB_VERIFY_KIND in facts.subagentTypes },
        ActionGate(facts.userInput, child = facts.child, previousQuestion = facts.previousQuestion),
    )

    fun describeTool(tool: ToolDescriptor): ToolDescriptor = when {
        isTransaction(tool.name) -> tool.copy(description = "${tool.description} $TRANSACTION_HINT")
        tool.name == PLAN_TOOL -> tool.copy(description = tool.description + PLAN_CLOSING)
        else -> tool
    }

    fun toolWrapper(context: Context, sessionContext: String, simulated: Boolean): (ToolProvider) -> ToolProvider {
        val jev = loadJevConfig(context).let { if (simulated) it.copy(enabled = false) else it }
        val key = if (jev.enabled) loadJevKey(context) else ""
        val prefetch = jev.enabled && jev.validationError() == null && key.isNotBlank()
        return { provider -> if (prefetch) JevPrefetchProvider(provider, jev, key, sessionContext) else provider }
    }

    fun mountsBundledTools(): Boolean = !PlaygroundMode.real

    fun subagentKinds(): List<SubagentKind> = BOTHY_SUBAGENT_KINDS

    fun queryOnlyInSubagents(context: Context): Set<String> =
        playgroundDeviceServers(context) + PLAYGROUND_TOOL_SERVER_ID + DEBUG_MCP_PROVIDER_TOOLS_JSON
}

/** Bothy's own tools: the Playground's 「回到车机」 while the Playground is installed. */
internal fun bothyTools(context: Context): List<ToolProvider> =
    if (playgroundInstalled(context)) listOf(PlaygroundToolProvider(context)) else emptyList()

/** Bench replay verification contract for Bothy car requests. */
internal object BothyReplayCheck {
    fun requiresAction(request: String): Boolean = requiresCarAction(request)
    fun answerProblems(request: String, answer: String): AnswerProblems = nameRouteProblems(request, answer)
}
