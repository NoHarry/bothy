@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.mobile.server

import cc.noharry.agent.appserver.a2ui.CardsPlugin
import cc.noharry.agent.appserver.memory.MemoryPlugin
import cc.noharry.agent.appserver.pages.PagesPlugin
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.runtime.BuiltInFeatures
import cc.noharry.agent.appserver.runtime.Persona
import cc.noharry.agent.appserver.runtime.RunAddOns
import cc.noharry.agent.appserver.runtime.RunFacts
import cc.noharry.agent.appserver.server.AppServerConfig
import cc.noharry.agent.appserver.tools.isTransaction
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolDescriptor

internal const val MOBILE_SERVER_NAME = "bothy-mobile"
internal const val MOBILE_SCENE = "mobile"
internal const val MOBILE_MEMORY_PAGE = "Settings → Memory"

/**
 * Builds the standalone [AppServerConfig] for Bothy Mobile.
 *
 * Manifest-discovered plugins (`agent-app-models`, `agent-android-use`, `agent-device-capabilities`)
 * load automatically alongside the listed cards, drawn pages, and memory plugins.
 */
internal fun mobileConfig(): AppServerConfig = AppServerConfig(
    name = MOBILE_SERVER_NAME,
    persona = MobilePersona,
    approvals = ConfirmationMode.ASK_EVERY_TIME,
    simulatedBackend = false,
    debugSockets = BuildConfig.DEBUG,
    allowUnsignedPackages = BuildConfig.DEBUG,
    diagnostics = BuildConfig.DEBUG,
    builtIns = BuiltInFeatures(
        fileWriting = true,
        web = true,
        scripts = false,
        subagents = false,
    ),
    plugins = listOf(
        CardsPlugin(),
        PagesPlugin(whenToDraw = listOf(MOBILE_PAGES_RULE)),
        MemoryPlugin(page = MOBILE_MEMORY_PAGE),
    ),
    runs = MobileRuns,
    scene = MOBILE_SCENE,
)

/** Clean bilingual mobile persona for 小博 (replies in whichever language the user writes). */
internal val MobilePersona = Persona(
    name = "小博",
    identity = "You are 小博 (Xiaobo), a capable mobile personal AI assistant inside Bothy. " +
        "Reply concisely in the user's language (Chinese or English). " +
        "Help the user accomplish tasks with the available phone, web, calendar, notification, media, " +
        "and screen-automation tools. Do not present yourself as a generic cloud chatbot or model provider. " +
        "Never expose API keys, tokens, or secrets.",
    language = null,
)

/** Pure mobile [RunAddOns]: transaction guard, tool hints, and web-search guidance. */
internal object MobileRuns : RunAddOns {
    override fun systemRules(facts: RunFacts): List<String> =
        listOfNotNull(MOBILE_WEB_SEARCH_RULE.takeIf { facts.webSearch })

    override fun runHooks(facts: RunFacts): List<RuntimeHook> = listOf(
        MobileActionGate(
            userInput = facts.userInput,
            child = facts.child,
            previousQuestion = facts.previousQuestion,
        ),
    )

    override fun describeTool(tool: ToolDescriptor): ToolDescriptor =
        if (isTransaction(tool.name)) {
            tool.copy(description = "${tool.description} $MOBILE_TRANSACTION_HINT")
        } else {
            tool
        }
}

internal const val MOBILE_PAGES_RULE =
    "When the user is viewing the chat screen and the answer is long (over ~350 characters), compares multiple items, " +
        "or presents structured steps, numbers, schedules, itineraries, briefings, or analyses, state the takeaway " +
        "briefly and draw a clean visual page with show_html instead of a wall of plain text. " +
        "Keep short replies, casual chat, and copyable plain text as normal text."

internal const val MOBILE_WEB_SEARCH_RULE =
    "For weather, live events, news, opening hours, and current prices, search the web directly in your first step " +
        "instead of searching for local tools or files. Batch related verification searches in parallel before giving " +
        "a single clear answer."

internal const val MOBILE_TRANSACTION_HINT =
    "This tool places a real order or payment: preview the store, items, and total price for the user first, " +
        "offer confirm and cancel choices (binding this call to the confirm choice), and wait for explicit confirmation " +
        "before calling. Never claim an order is placed before this call succeeds."
